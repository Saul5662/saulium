// Copyright 2026 The Ultimatum Authors
// Use of this source code is governed by a BSD-style license that can be
// found in the LICENSE file.

package org.chromium.chrome.browser.settings;

import android.app.Activity;
import android.app.AlertDialog;
import android.content.Intent;
import android.net.Uri;
import android.os.Bundle;
import android.provider.Settings;
import android.text.InputType;

import androidx.preference.EditTextPreference;
import androidx.preference.ListPreference;
import androidx.preference.Preference;
import androidx.preference.PreferenceCategory;
import androidx.preference.TwoStatePreference;

import org.chromium.base.Log;
import org.chromium.base.supplier.MonotonicObservableSupplier;
import org.chromium.base.supplier.NonNullObservableSupplier;
import org.chromium.base.supplier.ObservableSuppliers;
import org.chromium.base.task.PostTask;
import org.chromium.base.task.TaskTraits;
import org.chromium.build.annotations.NullMarked;
import org.chromium.build.annotations.Nullable;
import org.chromium.chrome.R;
import org.chromium.chrome.browser.backup.BackupKeyVault;
import org.chromium.chrome.browser.backup.BackupPrefs;
import org.chromium.chrome.browser.backup.BackupScheduler;
import org.chromium.chrome.browser.backup.BackupTarget;
import org.chromium.chrome.browser.backup.BackupTargets;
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

    private static final String PREF_TYPE = BackupPrefs.TARGET_TYPE;
    private static final String PREF_URL = BackupPrefs.URL;
    private static final String PREF_USERNAME = BackupPrefs.USERNAME;
    private static final String PREF_PASSWORD = BackupPrefs.PASSWORD;
    private static final String PREF_BUCKET = BackupPrefs.BUCKET;
    private static final String PREF_REGION = BackupPrefs.REGION;

    private static final String TYPE_NONE = BackupPrefs.TYPE_NONE;
    private static final String TYPE_S3 = BackupPrefs.TYPE_S3;
    private static final String TYPE_SFTP = BackupPrefs.TYPE_SFTP;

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

        wireOnClose();
        wireAllowMetered();
        wireUnrestricted();
        applyVisibility(currentType());
    }

    @Override
    public void onResume() {
        super.onResume();
        // The exemption is granted in the system's own dialog, so the answer only arrives when we
        // come back. Re-read it rather than trusting what the row said when it was built.
        wireUnrestricted();
    }

    // -------------------------------------------------------- automatic backups

    /**
     * Wires the on-close switch, which cannot simply be flipped.
     *
     * <p>Turning it on means storing key material that a manual export never stores, so the switch
     * asks for consent and for the password before it will stay on. If either is declined it snaps
     * back, rather than sitting on while doing nothing.
     */
    private void wireOnClose() {
        TwoStatePreference toggle = findPreference(BackupPrefs.ON_CLOSE);
        if (toggle == null) return;

        // Read through to what actually governs behaviour. The preference framework's own value
        // would say "on" after a failed enrolment, and the switch would then be a lie.
        toggle.setChecked(BackupPrefs.bool(BackupPrefs.ON_CLOSE) && BackupKeyVault.isEnrolled());

        toggle.setOnPreferenceChangeListener(
                (pref, value) -> {
                    if (!((Boolean) value)) {
                        disableOnClose();
                        return true;
                    }
                    // Do not accept the change yet: it is only real once a password is enrolled.
                    confirmEnrolment(toggle);
                    return false;
                });
    }

    private void wireAllowMetered() {
        TwoStatePreference toggle = findPreference(BackupPrefs.ALLOW_METERED);
        if (toggle == null) return;
        toggle.setChecked(BackupPrefs.bool(BackupPrefs.ALLOW_METERED));
        toggle.setOnPreferenceChangeListener(
                (pref, value) -> {
                    BackupPrefs.get()
                            .edit()
                            .putBoolean(BackupPrefs.ALLOW_METERED, (Boolean) value)
                            .apply();
                    // The constraint is baked into the pending job, so a queued upload would keep
                    // the old rule. Drop it; the next session end schedules one with the new one.
                    BackupScheduler.cancel();
                    return true;
                });
    }

    /**
     * Offers to lift the system's background restrictions.
     *
     * <p>By default a scheduled backup waits for a charger, which needs no permission and is sound
     * anyway for a several-hundred-megabyte upload. The reason it is not merely a preference is
     * that battery saver blocks a background app's network at the firewall, so without either a
     * charger or this exemption the upload cannot connect at all — the job sits unrunnable.
     *
     * <p>Only offered when it would change something. Once granted, the row says so and stops
     * inviting a second trip to a settings screen that has nothing left to do.
     */
    private void wireUnrestricted() {
        Preference pref = findPreference("backup_unrestricted");
        if (pref == null) return;

        Activity activity = getActivity();
        boolean granted =
                activity != null && BackupScheduler.hasUnrestrictedBackgroundAccess(activity);

        if (granted) {
            pref.setSummary("Allowed. Backups can run on battery as well as while charging.");
            pref.setOnPreferenceClickListener(null);
            pref.setSelectable(false);
            return;
        }

        pref.setSummary(
                "Backups currently wait until the phone is charging, because battery saver blocks"
                    + " background uploads. Tap to allow them any time.");
        pref.setSelectable(true);
        pref.setOnPreferenceClickListener(
                preference -> {
                    requestUnrestricted();
                    return true;
                });
    }

    @SuppressWarnings("BatteryLife") // Deliberate: see wireUnrestricted() for why waiting for a
    // charger is otherwise the only option.
    private void requestUnrestricted() {
        Activity activity = getActivity();
        if (activity == null) return;
        try {
            Intent intent =
                    new Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS)
                            .setData(Uri.parse("package:" + activity.getPackageName()));
            startActivity(intent);
            // A pending job keeps the constraints it was scheduled with, and updateCurrent is off
            // so scheduling again would not replace it. Drop it; the next session end schedules a
            // fresh one that reflects whatever the user just chose.
            BackupScheduler.cancel();
        } catch (android.content.ActivityNotFoundException e) {
            // Some builds hide the direct request. Fall back to the list and let the user find us.
            Log.w(TAG, "No direct battery optimisation dialog; opening the list", e);
            try {
                startActivity(new Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS));
            } catch (android.content.ActivityNotFoundException ignored) {
                Toast.makeText(
                                activity,
                                "This device has no battery optimisation settings screen",
                                Toast.LENGTH_LONG)
                        .show();
            }
        }
    }

    /**
     * States the trade before enrolling, in the words that matter.
     *
     * <p>Automatic backups are the case where the phone is gone, so they have to be restorable
     * without it — which means key material sits on the device where a manual export would have
     * left none. That is a genuine reduction in security and the user is the one who gets to accept
     * it.
     */
    private void confirmEnrolment(TwoStatePreference toggle) {
        Activity activity = getActivity();
        if (activity == null) return;

        if (BackupTargets.fromPreferences() == null) {
            Toast.makeText(activity, "Set a destination first", Toast.LENGTH_SHORT).show();
            return;
        }

        new AlertDialog.Builder(activity)
                .setTitle("Back up automatically?")
                .setMessage(
                        "A backup made after you close the browser has nobody to ask for a"
                            + " password, so one has to be kept on this phone — stretched and"
                            + " sealed in hardware, never the password itself.\n\nThat is what"
                            + " makes an automatic backup restorable if this phone is lost or"
                            + " destroyed. It also means anything able to run as this browser on"
                            + " an unlocked phone could decrypt those backups. Manual exports are"
                            + " unaffected: they keep nothing behind.")
                .setNegativeButton("Cancel", (dialog, which) -> dialog.dismiss())
                .setPositiveButton(
                        "Continue",
                        (dialog, which) -> {
                            dialog.dismiss();
                            BackupPasswordDialog.show(
                                    activity,
                                    /* confirm= */ true,
                                    "Set the backup password",
                                    "Automatic backups will be encrypted with this password. It is"
                                        + " the only way to restore them on another device, and it"
                                        + " cannot be recovered if you forget it.",
                                    password -> enroll(toggle, password));
                        })
                .show();
    }

    private void enroll(TwoStatePreference toggle, char[] password) {
        Activity activity = getActivity();
        if (activity == null) return;
        Toast.makeText(activity, "Preparing…", Toast.LENGTH_SHORT).show();

        // PBKDF2 at 210,000 iterations takes a noticeable moment; off the UI thread it goes.
        PostTask.postTask(
                TaskTraits.BEST_EFFORT_MAY_BLOCK,
                () -> {
                    String message;
                    boolean enrolled;
                    try {
                        BackupKeyVault.enroll(password);
                        enrolled = true;
                        message = "Backups will run after you close the browser";
                    } catch (Exception e) {
                        Log.w(TAG, "Could not enrol automatic backups", e);
                        enrolled = false;
                        message = "Could not set this up: " + e.getMessage();
                    } finally {
                        java.util.Arrays.fill(password, ' ');
                    }

                    final boolean succeeded = enrolled;
                    final String toast = message;
                    PostTask.postTask(
                            TaskTraits.UI_DEFAULT,
                            () -> {
                                if (succeeded) {
                                    BackupPrefs.get()
                                            .edit()
                                            .putBoolean(BackupPrefs.ON_CLOSE, true)
                                            .apply();
                                    toggle.setChecked(true);
                                }
                                if (getActivity() == null) return;
                                Toast.makeText(getActivity(), toast, Toast.LENGTH_LONG).show();
                            });
                });
    }

    /** Turns the feature off and forgets the key material that made it possible. */
    private void disableOnClose() {
        BackupPrefs.get().edit().putBoolean(BackupPrefs.ON_CLOSE, false).apply();
        BackupScheduler.cancel();
        PostTask.postTask(TaskTraits.BEST_EFFORT_MAY_BLOCK, BackupKeyVault::clear);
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
     * Checks the destination now, so a wrong address or credential fails here rather than during an
     * unattended upload when nobody is watching.
     */
    private void testConnection() {
        BackupTarget target = BackupTargets.fromPreferences();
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
