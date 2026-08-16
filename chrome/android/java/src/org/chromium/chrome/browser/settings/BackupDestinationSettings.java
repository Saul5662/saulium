// Copyright 2026 The Ultimatum Authors
// Use of this source code is governed by a BSD-style license that can be
// found in the LICENSE file.

package org.chromium.chrome.browser.settings;

import android.content.SharedPreferences;
import android.os.Bundle;
import android.text.InputType;

import androidx.preference.EditTextPreference;
import androidx.preference.ListPreference;
import androidx.preference.Preference;
import androidx.preference.PreferenceCategory;
import androidx.preference.TwoStatePreference;

import org.chromium.base.ContextUtils;
import org.chromium.base.Log;
import org.chromium.base.supplier.MonotonicObservableSupplier;
import org.chromium.base.supplier.NonNullObservableSupplier;
import org.chromium.base.supplier.ObservableSuppliers;
import org.chromium.base.task.PostTask;
import org.chromium.base.task.TaskTraits;
import org.chromium.build.annotations.NullMarked;
import org.chromium.build.annotations.Nullable;
import org.chromium.chrome.R;
import org.chromium.chrome.browser.backup.BackupTarget;
import org.chromium.chrome.browser.backup.S3Target;
import org.chromium.chrome.browser.backup.SftpTarget;
import org.chromium.chrome.browser.backup.WebDavTarget;
import org.chromium.components.browser_ui.settings.EmbeddableSettingsPage;
import org.chromium.components.browser_ui.settings.SettingsUtils;
import org.chromium.ui.widget.Toast;

/**
 * Chooses where backups are uploaded and proves the settings work.
 *
 * <p>Fields that do not apply to the chosen destination are hidden rather than disabled, so the
 * screen only ever shows what actually needs filling in. WebDAV wants an address and a login; S3
 * additionally wants a bucket and region.
 *
 * <p>Credentials live in this device's shared preferences and are deliberately never placed in a
 * backup: a restore on another device should not silently hand that device the keys to the backup
 * store.
 */
@NullMarked
public class BackupDestinationSettings extends ChromeBaseSettingsFragment
        implements EmbeddableSettingsPage {
    private static final String TAG = "BackupDestination";

    static final String PREF_TYPE = "backup_target_type";
    static final String PREF_URL = "backup_url";
    static final String PREF_USERNAME = "backup_username";
    static final String PREF_PASSWORD = "backup_password";
    static final String PREF_BUCKET = "backup_bucket";
    static final String PREF_REGION = "backup_region";

    static final String TYPE_NONE = "none";
    static final String TYPE_WEBDAV = "webdav";
    static final String TYPE_S3 = "s3";
    static final String TYPE_SFTP = "sftp";

    /** Host key pinned on first connection, checked on every later one. */
    static final String PREF_HOST_KEY = "backup_sftp_host_key";

    private final NonNullObservableSupplier<String> mPageTitle =
            ObservableSuppliers.createNonNull("Backup destination");

    @Override
    public void onCreatePreferences(@Nullable Bundle savedInstanceState, @Nullable String rootKey) {
        SettingsUtils.addPreferencesFromResource(this, R.xml.backup_destination_preferences);

        ListPreference type = findPreference(PREF_TYPE);
        if (type != null) {
            type.setOnPreferenceChangeListener(
                    (pref, value) -> {
                        // Apply on the next frame: the preference has not stored the new value yet
                        // when this fires, so reading it here would show the previous destination.
                        PostTask.postTask(
                                TaskTraits.UI_DEFAULT, () -> applyVisibility((String) value));
                        return true;
                    });
        }

        // A password field that shows what you type is a small betrayal; mask it.
        EditTextPreference password = findPreference(PREF_PASSWORD);
        if (password != null) {
            password.setOnBindEditTextListener(
                    editText ->
                            editText.setInputType(
                                    InputType.TYPE_CLASS_TEXT
                                            | InputType.TYPE_TEXT_VARIATION_PASSWORD));
            password.setSummaryProvider(
                    pref -> {
                        String value = ((EditTextPreference) pref).getText();
                        return value == null || value.isEmpty()
                                ? "Not set"
                                : "Set • stored on this device only";
                    });
        }

        Preference test = findPreference("backup_test_connection");
        if (test != null) {
            test.setOnPreferenceClickListener(
                    pref -> {
                        testConnection();
                        return true;
                    });
        }

        applyVisibility(currentType());
    }

    @Override
    public MonotonicObservableSupplier<String> getPageTitle() {
        return mPageTitle;
    }

    @Override
    public @AnimationType int getAnimationType() {
        return AnimationType.PROPERTY;
    }

    private String currentType() {
        ListPreference type = findPreference(PREF_TYPE);
        String value = type == null ? null : type.getValue();
        return value == null ? TYPE_NONE : value;
    }

    /** Shows only the fields the chosen destination actually uses. */
    private void applyVisibility(String type) {
        PreferenceCategory server = findPreference("backup_server_category");
        if (server != null) server.setVisible(!TYPE_NONE.equals(type));

        boolean s3 = TYPE_S3.equals(type);
        boolean sftp = TYPE_SFTP.equals(type);
        setVisible(PREF_BUCKET, s3);
        setVisible(PREF_REGION, s3);

        EditTextPreference username = findPreference(PREF_USERNAME);
        if (username != null) {
            username.setTitle(s3 ? "Access key" : "Username");
            // Summaries are set here too, not just titles: a static summary in XML kept telling
            // WebDAV users about S3 access keys.
            username.setSummary(
                    s3 ? "S3 access key" : (sftp ? "SSH account name" : "WebDAV account name"));
        }
        EditTextPreference password = findPreference(PREF_PASSWORD);
        if (password != null) {
            password.setTitle(s3 ? "Secret key" : "Password");
        }
        EditTextPreference url = findPreference(PREF_URL);
        if (url != null) {
            if (s3) {
                url.setSummary("Endpoint, e.g. https://s3.eu-west-2.amazonaws.com");
            } else if (sftp) {
                url.setSummary("sftp://host:port/path, e.g. sftp://nas.local:22/backups");
            } else {
                url.setSummary(
                        "Collection that holds your backups, e.g."
                                + " https://cloud.example.com/remote.php/dav/files/me/backups");
            }
        }

        Preference test = findPreference("backup_test_connection");
        if (test != null) test.setVisible(!TYPE_NONE.equals(type));
    }

    private void setVisible(String key, boolean visible) {
        Preference preference = findPreference(key);
        if (preference != null) preference.setVisible(visible);
    }

    /**
     * Builds the configured target, or null when the settings are incomplete.
     *
     * <p>Shared with the upload path, so a destination that tests clean is the same one that runs
     * unattended.
     */
    static @Nullable BackupTarget buildTarget() {
        SharedPreferences prefs = ContextUtils.getAppSharedPreferences();
        String type = prefs.getString(PREF_TYPE, TYPE_NONE);
        String url = prefs.getString(PREF_URL, "");
        String user = prefs.getString(PREF_USERNAME, "");
        String password = prefs.getString(PREF_PASSWORD, "");
        if (url == null || url.isEmpty()) return null;

        if (TYPE_WEBDAV.equals(type)) {
            return new WebDavTarget(url, user == null ? "" : user, password == null ? "" : password);
        }
        if (TYPE_SFTP.equals(type)) {
            // sftp://host[:port]/remote/dir
            String rest = url.replaceFirst("^sftp://", "");
            int slash = rest.indexOf('/');
            String hostPart = slash == -1 ? rest : rest.substring(0, slash);
            String remoteDir = slash == -1 ? "." : rest.substring(slash);
            int port = 22;
            int colon = hostPart.indexOf(':');
            String host = hostPart;
            if (colon > 0) {
                host = hostPart.substring(0, colon);
                try {
                    port = Integer.parseInt(hostPart.substring(colon + 1));
                } catch (NumberFormatException e) {
                    port = 22;
                }
            }
            String pinned = prefs.getString(PREF_HOST_KEY, null);
            final String pinHost = host;
            return new SftpTarget(
                    host,
                    port,
                    user == null ? "" : user,
                    remoteDir,
                    password,
                    /* privateKeyPath= */ null,
                    pinned,
                    (keyType, base64Key, fingerprint) ->
                            // Trust on first use: remember what answered, so an impostor on a
                            // later connection is refused rather than silently accepted.
                            ContextUtils.getAppSharedPreferences()
                                    .edit()
                                    .putString(PREF_HOST_KEY, base64Key)
                                    .apply());
        }
        if (TYPE_S3.equals(type)) {
            String bucket = prefs.getString(PREF_BUCKET, "");
            String region = prefs.getString(PREF_REGION, "us-east-1");
            if (bucket == null || bucket.isEmpty()) return null;
            return new S3Target(
                    url,
                    region == null || region.isEmpty() ? "us-east-1" : region,
                    bucket,
                    user == null ? "" : user,
                    password == null ? "" : password,
                    /* pathStyle= */ true);
        }
        return null;
    }

    /**
     * Checks the destination now, so a wrong address or credential fails here rather than during an
     * unattended upload when nobody is watching.
     */
    private void testConnection() {
        BackupTarget target = buildTarget();
        if (target == null) {
            Toast.makeText(getActivity(), "Fill in the address first", Toast.LENGTH_SHORT).show();
            return;
        }
        Toast.makeText(getActivity(), "Checking " + target.displayName() + "…",
                        Toast.LENGTH_SHORT)
                .show();
        PostTask.postTask(
                TaskTraits.BEST_EFFORT_MAY_BLOCK,
                () -> {
                    String result;
                    try {
                        target.checkAccess();
                        result = "Connected to " + target.displayName();
                    } catch (Exception e) {
                        Log.w(TAG, "Destination check failed", e);
                        result = "Could not connect: " + e.getMessage();
                    }
                    final String message = result;
                    PostTask.postTask(
                            TaskTraits.UI_DEFAULT,
                            () -> {
                                if (getActivity() == null) return;
                                Toast.makeText(getActivity(), message, Toast.LENGTH_LONG).show();
                            });
                });
    }
}
