// Copyright 2026 The Chromium Authors
// Use of this source code is governed by a BSD-style license that can be
// found in the LICENSE file.

package org.chromium.chrome.browser.tabbed_mode;

import android.app.Activity;
import android.widget.Toast;

import org.chromium.base.supplier.MonotonicObservableSupplier;
import org.chromium.base.supplier.ObservableSuppliers;
import org.chromium.base.supplier.SettableMonotonicObservableSupplier;
import org.chromium.build.annotations.NullMarked;
import org.chromium.build.annotations.Nullable;
import org.chromium.chrome.R;
import org.chromium.chrome.browser.device_reauth.BiometricStatus;
import org.chromium.chrome.browser.device_reauth.DeviceAuthSource;
import org.chromium.chrome.browser.device_reauth.ReauthenticatorBridge;
import org.chromium.chrome.browser.profiles.LockedProfile;
import org.chromium.chrome.browser.profiles.Profile;
import org.chromium.chrome.browser.tab.TabLaunchType;
import org.chromium.chrome.browser.tabmodel.ChromeTabCreator;
import org.chromium.chrome.browser.tabmodel.TabModel;
import org.chromium.chrome.browser.tabmodel.TabModelSelectorImpl;
import org.chromium.chrome.browser.tasks.tab_management.LockedTabsDelegate;

import java.util.function.Supplier;

/**
 * Saulium: unlocks the locked tabs of one window. Unlocking asks for the fingerprint or screen
 * lock once per app launch, loads the locked profile, and adds the locked model to the window's
 * selector.
 */
@NullMarked
public class LockedTabsController implements LockedTabsDelegate {
    // Once per app launch: set on the first successful authentication in this process.
    private static boolean sAuthenticatedThisLaunch;

    private final Activity mActivity;
    private final Supplier<@Nullable TabModelSelectorImpl> mTabModelSelectorSupplier;
    private final Supplier<ChromeTabCreator> mTabCreatorFactory;
    private final Supplier<@Nullable Profile> mRegularProfileSupplier;
    private final SettableMonotonicObservableSupplier<TabModel> mLockedModelSupplier =
            ObservableSuppliers.createMonotonic();

    private @Nullable ChromeTabCreator mLockedTabCreator;
    private @Nullable LockedTabStore mStore;
    private @Nullable Runnable mAfterUnlock;
    private boolean mUnlocking;
    private boolean mDestroyed;

    /**
     * @param activity The window's activity, for the authentication prompt.
     * @param tabModelSelectorSupplier The window's selector.
     * @param tabCreatorFactory Creates a new regular {@link ChromeTabCreator} for this window.
     * @param regularProfileSupplier The window's regular profile, which owns the authenticator.
     */
    public LockedTabsController(
            Activity activity,
            Supplier<@Nullable TabModelSelectorImpl> tabModelSelectorSupplier,
            Supplier<ChromeTabCreator> tabCreatorFactory,
            Supplier<@Nullable Profile> regularProfileSupplier) {
        mActivity = activity;
        mTabModelSelectorSupplier = tabModelSelectorSupplier;
        mTabCreatorFactory = tabCreatorFactory;
        mRegularProfileSupplier = regularProfileSupplier;
    }

    public void destroy() {
        if (mStore != null) mStore.destroy();
        mDestroyed = true;
        mAfterUnlock = null;
    }

    @Override
    public MonotonicObservableSupplier<TabModel> getLockedModelSupplier() {
        return mLockedModelSupplier;
    }

    @Override
    public void unlock() {
        // Called from the lock screen, so the Locked section is showing. It was focused before
        // the locked model existed, so the model was not selected then; select it now.
        unlockThen(
                () -> {
                    TabModelSelectorImpl selector = mTabModelSelectorSupplier.get();
                    if (selector != null) selector.selectLockedModel();
                });
    }

    @Override
    public void openNewLockedTab() {
        unlockThen(
                () -> {
                    TabModelSelectorImpl selector = mTabModelSelectorSupplier.get();
                    if (selector == null || mLockedTabCreator == null) return;
                    selector.selectLockedModel();
                    mLockedTabCreator.launchNtp(TabLaunchType.FROM_CHROME_UI);
                });
    }

    private void unlockThen(@Nullable Runnable afterUnlock) {
        if (mLockedModelSupplier.get() != null) {
            if (afterUnlock != null) afterUnlock.run();
            return;
        }
        if (afterUnlock != null) mAfterUnlock = afterUnlock;
        if (mUnlocking) return;
        mUnlocking = true;

        if (sAuthenticatedThisLaunch) {
            loadLockedModel();
            return;
        }
        Profile regularProfile = mRegularProfileSupplier.get();
        if (regularProfile == null) {
            onUnlockFailed();
            return;
        }
        ReauthenticatorBridge reauthenticator =
                ReauthenticatorBridge.create(mActivity, regularProfile, DeviceAuthSource.INCOGNITO);
        if (reauthenticator.getBiometricAvailabilityStatus() == BiometricStatus.UNAVAILABLE) {
            // Without a screen lock the tabs could not be protected; do not pretend they are.
            reauthenticator.destroy();
            Toast.makeText(mActivity, R.string.locked_tabs_need_screen_lock, Toast.LENGTH_LONG)
                    .show();
            onUnlockFailed();
            return;
        }
        reauthenticator.reauthenticate(
                success -> {
                    reauthenticator.destroy();
                    if (mDestroyed || !success) {
                        onUnlockFailed();
                        return;
                    }
                    sAuthenticatedThisLaunch = true;
                    loadLockedModel();
                });
    }

    private void loadLockedModel() {
        LockedProfile.load(
                lockedProfile -> {
                    TabModelSelectorImpl selector = mTabModelSelectorSupplier.get();
                    if (mDestroyed || lockedProfile == null || selector == null) {
                        onUnlockFailed();
                        return;
                    }
                    ChromeTabCreator lockedTabCreator = mTabCreatorFactory.get();
                    mLockedTabCreator = lockedTabCreator;
                    TabModel lockedModel = selector.addLockedModel(lockedProfile, lockedTabCreator);
                    LockedTabStore store = new LockedTabStore(mActivity, lockedModel);
                    mStore = store;
                    store.restoreAndStartSaving(
                            lockedTabCreator,
                            () -> {
                                mUnlocking = false;
                                // Before publishing the model: the Locked section draws its tab
                                // grid when the model appears, and only if it is selected then.
                                Runnable afterUnlock = mAfterUnlock;
                                mAfterUnlock = null;
                                if (afterUnlock != null) afterUnlock.run();
                                mLockedModelSupplier.set(lockedModel);
                            });
                });
    }

    private void onUnlockFailed() {
        mUnlocking = false;
        mAfterUnlock = null;
    }
}
