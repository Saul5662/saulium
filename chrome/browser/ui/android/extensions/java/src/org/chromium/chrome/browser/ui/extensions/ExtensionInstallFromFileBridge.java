// Copyright 2026 The Ultimatum Authors
// Use of this source code is governed by a BSD-style license that can be
// found in the LICENSE file.

package org.chromium.chrome.browser.ui.extensions;

import org.jni_zero.JNINamespace;
import org.jni_zero.JniType;
import org.jni_zero.NativeMethods;

import org.chromium.build.annotations.NullMarked;
import org.chromium.chrome.browser.profiles.Profile;

/** A JNI bridge for installing an extension from a .crx file the user picked. */
@NullMarked
@JNINamespace("extensions")
public class ExtensionInstallFromFileBridge {
    private ExtensionInstallFromFileBridge() {
        assert false;
    }

    /**
     * Installs the extension in the given .crx file, asking the user to confirm first.
     *
     * <p>The confirmation is shown over the active tab, so a tab has to be open. Nothing happens if
     * the file cannot be read or holds no valid extension; CrxInstaller reports those itself.
     *
     * @param profile the profile to install into.
     * @param contentUri a content:// URI for a .crx file, as returned by the storage picker.
     */
    public static void installFromContentUri(Profile profile, String contentUri) {
        ExtensionInstallFromFileBridgeJni.get().installFromContentUri(profile, contentUri);
    }

    @NativeMethods
    interface Natives {
        void installFromContentUri(
                @JniType("Profile*") Profile profile, @JniType("std::string") String contentUri);
    }
}
