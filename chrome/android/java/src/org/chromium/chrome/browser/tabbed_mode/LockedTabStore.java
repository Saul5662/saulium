// Copyright 2026 The Chromium Authors
// Use of this source code is governed by a BSD-style license that can be
// found in the LICENSE file.

package org.chromium.chrome.browser.tabbed_mode;

import android.app.Activity;

import org.chromium.base.ActivityState;
import org.chromium.base.ApplicationStatus;
import org.chromium.base.Log;
import org.chromium.base.TriState;
import org.chromium.base.task.PostTask;
import org.chromium.base.task.SequencedTaskRunner;
import org.chromium.base.task.TaskTraits;
import org.chromium.build.annotations.NullMarked;
import org.chromium.build.annotations.Nullable;
import org.chromium.chrome.browser.tab.Tab;
import org.chromium.chrome.browser.tab.TabCreationState;
import org.chromium.chrome.browser.tab.TabLaunchType;
import org.chromium.chrome.browser.tab.TabSelectionType;
import org.chromium.chrome.browser.tab.TabState;
import org.chromium.chrome.browser.tab.TabStateExtractor;
import org.chromium.chrome.browser.tabmodel.TabClosingSource;
import org.chromium.chrome.browser.tabmodel.TabCreator;
import org.chromium.chrome.browser.tabmodel.TabModel;
import org.chromium.chrome.browser.tabmodel.TabModelObserver;
import org.chromium.chrome.browser.tabmodel.TabModelUtils;
import org.chromium.chrome.browser.tabpersistence.TabStateDirectory;
import org.chromium.chrome.browser.tabpersistence.TabStateFileManager;
import org.chromium.chrome.browser.crypto.CipherFactory;

import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

/**
 * Saulium: saves and restores the tabs of the locked model, in their own directory next to the
 * regular tab state, so the regular store never lists or cleans them up.
 *
 * <p>Layout of {@code <tab state base dir>/locked}: a {@code tab_list} file (format version,
 * active index, tab count, tab IDs) and one regular tab state file per tab.
 */
@NullMarked
public class LockedTabStore implements TabModelObserver {
    private static final String TAG = "LockedTabStore";
    private static final String DIRECTORY = "locked";
    private static final String TAB_LIST_FILE = "tab_list";
    private static final int FORMAT_VERSION = 1;

    private final Activity mActivity;
    private final TabModel mModel;
    private final SequencedTaskRunner mTaskRunner =
            PostTask.createSequencedTaskRunner(TaskTraits.USER_BLOCKING_MAY_BLOCK);
    // Unused for decryption: locked tab state is not encrypted with Incognito's per-session key,
    // or it could not be restored after a restart. TabStateFileManager requires an instance.
    // shortcut: tab state (URLs, navigation history) relies on Android file-based encryption
    // until the Keystore-backed key (docs/locked-profile.md step 8) covers it too.
    private final CipherFactory mCipherFactory = new CipherFactory();
    private final ApplicationStatus.ActivityStateListener mActivityStateListener =
            (activity, newState) -> {
                if (newState == ActivityState.PAUSED || newState == ActivityState.STOPPED) {
                    saveAll();
                }
            };
    private boolean mRestoring;
    private boolean mDestroyed;

    LockedTabStore(Activity activity, TabModel model) {
        mActivity = activity;
        mModel = model;
    }

    static File getDirectory() {
        return new File(TabStateDirectory.getOrCreateBaseStateDirectory(), DIRECTORY);
    }

    /**
     * Restores the saved locked tabs into the (empty) locked model, then starts saving changes.
     *
     * @param creator The locked model's tab creator.
     * @param onDone Run on the UI thread when restoring has finished.
     */
    void restoreAndStartSaving(TabCreator creator, Runnable onDone) {
        mTaskRunner.execute(
                () -> {
                    List<Integer> savedIds = new ArrayList<>();
                    int activeIndex = readTabList(savedIds);
                    // Parallel lists of the tabs whose state loaded.
                    List<Integer> ids = new ArrayList<>();
                    List<TabState> states = new ArrayList<>();
                    File dir = getDirectory();
                    for (int id : savedIds) {
                        TabState state =
                                TabStateFileManager.restoreTabState(
                                        dir, id, mCipherFactory, TriState.FALSE);
                        if (state == null) {
                            Log.w(TAG, "Missing state for locked tab %d", id);
                            continue;
                        }
                        ids.add(id);
                        states.add(state);
                    }
                    PostTask.postTask(
                            TaskTraits.UI_DEFAULT,
                            () -> finishRestore(creator, ids, states, activeIndex, onDone));
                });
    }

    private void finishRestore(
            TabCreator creator,
            List<Integer> ids,
            List<TabState> states,
            int activeIndex,
            Runnable onDone) {
        if (mDestroyed) return;
        mRestoring = true;
        for (int i = 0; i < ids.size(); i++) {
            Tab tab = creator.createFrozenTab(states.get(i), ids.get(i), mModel.getCount());
            if (tab == null) Log.w(TAG, "Could not restore locked tab %d", ids.get(i));
        }
        if (mModel.getCount() > 0) {
            TabModelUtils.setIndex(mModel, Math.max(0, Math.min(activeIndex, mModel.getCount() - 1)));
        }
        mRestoring = false;

        mModel.addObserver(this);
        ApplicationStatus.registerStateListenerForActivity(mActivityStateListener, mActivity);
        onDone.run();
    }

    void destroy() {
        if (mDestroyed) return;
        saveAll();
        mDestroyed = true;
        mModel.removeObserver(this);
        ApplicationStatus.unregisterActivityStateListener(mActivityStateListener);
    }

    /** Saves the tab list and the state of every locked tab. */
    void saveAll() {
        if (mDestroyed || mRestoring) return;
        List<Integer> ids = new ArrayList<>();
        List<TabState> states = new ArrayList<>();
        for (int i = 0; i < mModel.getCount(); i++) {
            Tab tab = mModel.getTabAtChecked(i);
            ids.add(tab.getId());
            states.add(TabStateExtractor.from(tab));
        }
        int activeIndex = mModel.index();
        mTaskRunner.execute(
                () -> {
                    File dir = getDirectory();
                    if (!dir.exists() && !dir.mkdirs()) {
                        Log.e(TAG, "Failed to create %s", dir);
                        return;
                    }
                    for (int i = 0; i < ids.size(); i++) {
                        TabState state = states.get(i);
                        if (state == null) continue;
                        TabStateFileManager.saveState(
                                dir, state, ids.get(i), /* isEncrypted= */ false, mCipherFactory);
                    }
                    writeTabList(ids, activeIndex);
                    deleteOrphans(dir, new HashSet<>(ids));
                });
    }

    private static int readTabList(List<Integer> ids) {
        File file = new File(getDirectory(), TAB_LIST_FILE);
        if (!file.exists()) return 0;
        try (DataInputStream in = new DataInputStream(new FileInputStream(file))) {
            if (in.readInt() != FORMAT_VERSION) return 0;
            int activeIndex = in.readInt();
            int count = in.readInt();
            for (int i = 0; i < count; i++) ids.add(in.readInt());
            return activeIndex;
        } catch (IOException e) {
            Log.e(TAG, "Failed to read locked tab list", e);
            ids.clear();
            return 0;
        }
    }

    private static void writeTabList(List<Integer> ids, int activeIndex) {
        File dir = getDirectory();
        File tmp = new File(dir, TAB_LIST_FILE + ".tmp");
        try (DataOutputStream out = new DataOutputStream(new FileOutputStream(tmp))) {
            out.writeInt(FORMAT_VERSION);
            out.writeInt(activeIndex);
            out.writeInt(ids.size());
            for (int id : ids) out.writeInt(id);
        } catch (IOException e) {
            Log.e(TAG, "Failed to write locked tab list", e);
            return;
        }
        if (!tmp.renameTo(new File(dir, TAB_LIST_FILE))) {
            Log.e(TAG, "Failed to replace locked tab list");
        }
    }

    /** Deletes state files of tabs that are no longer in the locked model. */
    private static void deleteOrphans(File dir, Set<Integer> liveIds) {
        File[] files = dir.listFiles();
        if (files == null) return;
        for (File file : files) {
            var info = TabStateFileManager.parseInfoFromFilename(file.getName());
            if (info == null || liveIds.contains(info.first)) continue;
            if (!file.delete()) Log.e(TAG, "Failed to delete %s", file);
        }
    }

    // TabModelObserver: save the list whenever it changes.

    @Override
    public void didAddTab(
            Tab tab,
            @TabLaunchType int type,
            @TabCreationState int creationState,
            boolean markedForSelection) {
        saveAll();
    }

    @Override
    public void didSelectTab(Tab tab, @TabSelectionType int type, int lastId) {
        saveAll();
    }

    @Override
    public void didMoveTab(Tab tab, int newIndex, int curIndex) {
        saveAll();
    }

    @Override
    public void onFinishingTabClosure(Tab tab, @TabClosingSource int closingSource) {
        saveAll();
    }

    @Override
    public void tabRemoved(Tab tab) {
        saveAll();
    }
}
