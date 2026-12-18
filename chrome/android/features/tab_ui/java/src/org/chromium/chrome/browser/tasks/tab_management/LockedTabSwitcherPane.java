// Copyright 2026 The Chromium Authors
// Use of this source code is governed by a BSD-style license that can be
// found in the LICENSE file.

package org.chromium.chrome.browser.tasks.tab_management;

import android.content.Context;
import android.view.LayoutInflater;
import android.view.View;
import android.view.View.OnClickListener;

import org.chromium.base.Callback;
import org.chromium.base.supplier.MonotonicObservableSupplier;
import org.chromium.base.supplier.NonNullObservableSupplier;
import org.chromium.build.annotations.NullMarked;
import org.chromium.build.annotations.Nullable;
import org.chromium.chrome.browser.compositor.CompositorViewHolder;
import org.chromium.chrome.browser.hub.PaneId;
import org.chromium.chrome.browser.tab.Tab;
import org.chromium.chrome.browser.tabmodel.TabModel;
import org.chromium.chrome.browser.tabmodel.TabModelUtils;
import org.chromium.chrome.browser.ui.actions.button.DelegateButtonData;
import org.chromium.chrome.browser.ui.actions.button.ResourceButtonData;
import org.chromium.chrome.browser.ui.edge_to_edge.EdgeToEdgeController;
import org.chromium.chrome.browser.user_education.UserEducationHelper;
import org.chromium.chrome.tab_ui.R;

import java.util.List;
import java.util.function.DoubleConsumer;

/**
 * Saulium: the Locked tabs section of the tab switcher. Before the user unlocks it in this window
 * it shows a lock screen; after that, the tab grid of the locked model.
 */
@NullMarked
public class LockedTabSwitcherPane extends TabSwitcherPaneBase {
    private final LockedTabsDelegate mDelegate;
    private final Callback<TabModel> mOnUnlocked = unused -> onUnlocked();
    private @Nullable View mLockScreen;

    LockedTabSwitcherPane(
            Context context,
            TabSwitcherPaneCoordinatorFactory factory,
            LockedTabsDelegate delegate,
            OnClickListener newTabButtonClickListener,
            DoubleConsumer onToolbarAlphaChange,
            UserEducationHelper userEducationHelper,
            MonotonicObservableSupplier<EdgeToEdgeController> edgeToEdgeSupplier,
            MonotonicObservableSupplier<CompositorViewHolder> compositorViewHolderSupplier,
            TabGroupCreationUiDelegate tabGroupCreationUiDelegate,
            NonNullObservableSupplier<Boolean> xrSpaceModeObservableSupplier) {
        super(
                PaneId.LOCKED_TAB_SWITCHER,
                context,
                factory,
                /* isIncognito= */ false,
                onToolbarAlphaChange,
                userEducationHelper,
                edgeToEdgeSupplier,
                compositorViewHolderSupplier,
                tabGroupCreationUiDelegate,
                xrSpaceModeObservableSupplier,
                newTabButtonClickListener);
        mDelegate = delegate;

        mReferenceButtonDataSupplier.set(
                new ResourceButtonData(
                        R.string.locked_tabs_pane_title,
                        R.string.locked_tabs_pane_title,
                        R.drawable.ic_lock_24dp));
        mNewTabButtonDataSupplier.set(
                new DelegateButtonData.Builder(
                                new ResourceButtonData(
                                        R.string.button_new_tab,
                                        R.string.locked_tabs_new_tab,
                                        R.drawable.new_tab_icon))
                        .setOnPress(this::onNewTabButtonClicked)
                        .build());

        updateLockScreen();
        mDelegate.getLockedModelSupplier().addSyncObserverAndPostIfNonNull(mOnUnlocked);
    }

    @Override
    public void destroy() {
        mDelegate.getLockedModelSupplier().removeObserver(mOnUnlocked);
        super.destroy();
    }

    @Override
    protected @Nullable MonotonicObservableSupplier<TabModel> getTabModelSupplierOverride() {
        return mDelegate.getLockedModelSupplier();
    }

    @Override
    void createTabSwitcherPaneCoordinator() {
        // The tab grid needs a model; before unlock there is none and the lock screen shows.
        if (mDelegate.getLockedModelSupplier().get() == null) return;
        super.createTabSwitcherPaneCoordinator();
    }

    @Override
    protected void onNewTabButtonClicked(@Nullable View view) {
        TabSwitcherPaneCoordinator coordinator = getTabSwitcherPaneCoordinator();
        if (coordinator != null) coordinator.prepareHiding();
        mDelegate.openNewLockedTab();
    }

    @Override
    public void showAllTabs() {
        TabModel model = mDelegate.getLockedModelSupplier().get();
        resetWithListOfTabs(model == null ? null : model.getRepresentativeTabList());
    }

    @Override
    public @Nullable Tab getCurrentTab() {
        TabModel model = mDelegate.getLockedModelSupplier().get();
        return model == null ? null : TabModelUtils.getCurrentTab(model);
    }

    @Override
    public boolean shouldEagerlyCreateCoordinator() {
        return mDelegate.getLockedModelSupplier().get() != null;
    }

    @Override
    public void resetWithListOfTabs(@Nullable List<Tab> tabs) {
        updateLockScreen();
        TabSwitcherPaneCoordinator coordinator = getTabSwitcherPaneCoordinator();
        if (coordinator == null) return;

        TabModel model = mDelegate.getLockedModelSupplier().get();
        if (model == null || !shouldShowTabs(model)) {
            resetCoordinatorTabs(coordinator, null);
            return;
        }
        resetCoordinatorTabs(coordinator, tabs);
    }

    @Override
    protected @Nullable Runnable getOnTabGroupCreationRunnable() {
        return null;
    }

    @Override
    protected void tryToTriggerOnShownIphs() {}

    private void onUnlocked() {
        updateLockScreen();
        createTabSwitcherPaneCoordinator();
        showAllTabs();
    }

    /** Shows the lock screen on top of the pane while locked, and removes it once unlocked. */
    private void updateLockScreen() {
        boolean locked = mDelegate.getLockedModelSupplier().get() == null;
        if (!locked) {
            if (mLockScreen != null) {
                mRootView.removeView(mLockScreen);
                mLockScreen = null;
            }
            return;
        }
        if (mLockScreen == null) {
            mLockScreen =
                    LayoutInflater.from(mRootView.getContext())
                            .inflate(R.layout.locked_tabs_lock_screen, mRootView, false);
            mLockScreen
                    .findViewById(R.id.locked_tabs_unlock_button)
                    .setOnClickListener(v -> mDelegate.unlock());
        }
        // The coordinator removes all of the root view's children when it is destroyed.
        if (mLockScreen.getParent() == null) mRootView.addView(mLockScreen);
    }
}
