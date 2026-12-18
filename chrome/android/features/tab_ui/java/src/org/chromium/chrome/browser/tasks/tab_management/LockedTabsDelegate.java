// Copyright 2026 The Chromium Authors
// Use of this source code is governed by a BSD-style license that can be
// found in the LICENSE file.

package org.chromium.chrome.browser.tasks.tab_management;

import org.chromium.base.supplier.MonotonicObservableSupplier;
import org.chromium.build.annotations.NullMarked;
import org.chromium.chrome.browser.tabmodel.TabModel;

/** Saulium: what the Locked tabs section of the tab switcher needs from the activity. */
@NullMarked
public interface LockedTabsDelegate {
    /**
     * Supplies the locked tab model. It has no value until the user unlocks the locked tabs in
     * this window.
     */
    MonotonicObservableSupplier<TabModel> getLockedModelSupplier();

    /**
     * Asks for the fingerprint or screen lock, then loads the locked profile and its tabs. Does
     * nothing if already unlocked or if an unlock is in progress.
     */
    void unlock();

    /** Opens a new tab page in the locked model and shows it, unlocking first if needed. */
    void openNewLockedTab();
}
