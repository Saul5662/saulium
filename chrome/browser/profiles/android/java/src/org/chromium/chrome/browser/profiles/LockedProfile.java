// Copyright 2026 The Chromium Authors
// Use of this source code is governed by a BSD-style license that can be
// found in the LICENSE file.

package org.chromium.chrome.browser.profiles;

import org.jni_zero.JniType;
import org.jni_zero.NativeMethods;

import org.chromium.base.Callback;
import org.chromium.build.annotations.NullMarked;
import org.chromium.build.annotations.Nullable;

/**
 * Saulium's locked profile: a second regular (persistent, not off-the-record) profile with its
 * own cookies, history and storage, kept in its own directory next to the default profile.
 */
@NullMarked
public final class LockedProfile {
    private LockedProfile() {}

    /**
     * Loads the locked profile, creating its directory on first use. The callback receives null
     * if loading fails. It may run synchronously when the profile is already loaded.
     */
    public static void load(Callback<@Nullable Profile> callback) {
        LockedProfileJni.get().load(callback);
    }

    /** Whether {@code profile} (or the profile it is off the record from) is the locked profile. */
    public static boolean isLockedProfile(@Nullable Profile profile) {
        return profile != null && LockedProfileJni.get().isLockedProfile(profile);
    }

    @NativeMethods
    interface Natives {
        void load(
                @JniType("base::OnceCallback<void(Profile*)>")
                        Callback<@Nullable Profile> callback);

        boolean isLockedProfile(@JniType("Profile*") Profile profile);
    }
}
