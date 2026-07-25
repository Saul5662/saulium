// Copyright 2026 The Ultimatum Authors
// Use of this source code is governed by a BSD-style license that can be
// found in the LICENSE file.

package org.chromium.chrome.browser.settings;

import android.app.Activity;
import android.content.Intent;
import android.net.Uri;
import android.os.Bundle;

import androidx.preference.Preference;

import org.chromium.base.supplier.MonotonicObservableSupplier;
import org.chromium.base.supplier.NonNullObservableSupplier;
import org.chromium.base.supplier.ObservableSuppliers;
import org.chromium.build.annotations.NullMarked;
import org.chromium.build.annotations.Nullable;
import org.chromium.chrome.R;
import org.chromium.chrome.browser.ui.extensions.ExtensionInstallFromFileBridge;
import org.chromium.components.browser_ui.settings.EmbeddableSettingsPage;
import org.chromium.components.browser_ui.settings.SettingsUtils;
import org.chromium.ui.widget.Toast;

/**
 * Installs an extension from a .crx file the user picks.
 *
 * The web store is not available to this build, and chrome://extensions only offers a .crx button
 * after developer mode is turned on, which is not something to ask a normal user to do. This is the
 * same install path, reachable from settings.
 */
@NullMarked
public class InstallExtensionSettings extends ChromeBaseSettingsFragment
        implements EmbeddableSettingsPage {
    private static final String PREF_INSTALL = "install_extension_from_file";

    private static final int REQUEST_PICK_CRX = 3003;

    // Non-translated strings, matching the convention the other pages this fork
    // adds already use.
    private static final String MSG_TITLE = "Install extension";

    private final NonNullObservableSupplier<String> mPageTitle =
            ObservableSuppliers.createNonNull(MSG_TITLE);

    @Override
    public void onCreatePreferences(@Nullable Bundle savedInstanceState, @Nullable String rootKey) {
        SettingsUtils.addPreferencesFromResource(this, R.xml.install_extension_preferences);

        Preference install = findPreference(PREF_INSTALL);
        if (install != null) {
            install.setOnPreferenceClickListener(
                    pref -> {
                        startPick();
                        return true;
                    });
        }
    }

    @Override
    public MonotonicObservableSupplier<String> getPageTitle() {
        return mPageTitle;
    }

    @Override
    public @AnimationType int getAnimationType() {
        return AnimationType.PROPERTY;
    }

    private void startPick() {
        Intent intent = new Intent(Intent.ACTION_OPEN_DOCUMENT);
        intent.addCategory(Intent.CATEGORY_OPENABLE);
        // Deliberately unfiltered: Android resolves .crx to a generic type, so
        // asking for a specific one hides the very files we want to offer.
        intent.setType("*/*");
        startActivityForResult(intent, REQUEST_PICK_CRX);
    }

    @Override
    public void onActivityResult(int requestCode, int resultCode, @Nullable Intent data) {
        super.onActivityResult(requestCode, resultCode, data);
        if (requestCode != REQUEST_PICK_CRX) return;
        if (resultCode != Activity.RESULT_OK || data == null || data.getData() == null) return;

        Uri uri = data.getData();
        ExtensionInstallFromFileBridge.installFromContentUri(getProfile(), uri.toString());

        // The confirmation is shown over the active tab, which is behind
        // settings, so say where it went rather than looking like nothing
        // happened.
        Toast.makeText(
                        getActivity(),
                        "Confirm the install in the browser window",
                        Toast.LENGTH_LONG)
                .show();
    }
}
