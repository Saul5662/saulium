// Copyright 2026 The Ultimatum Authors
// Use of this source code is governed by a BSD-style license that can be
// found in the LICENSE file.

package org.chromium.chrome.browser.settings;

import android.app.Activity;
import android.app.AlertDialog;
import android.content.Intent;
import android.net.Uri;
import android.os.Bundle;

import android.hardware.biometrics.BiometricPrompt;
import android.os.Build;
import android.os.CancellationSignal;

import androidx.preference.Preference;

import org.chromium.base.Log;
import org.chromium.base.PathUtils;
import org.chromium.base.supplier.MonotonicObservableSupplier;
import org.chromium.base.supplier.NonNullObservableSupplier;
import org.chromium.base.supplier.ObservableSuppliers;
import org.chromium.base.task.PostTask;
import org.chromium.base.task.TaskTraits;
import org.chromium.build.annotations.NullMarked;
import org.chromium.build.annotations.Nullable;
import org.chromium.chrome.R;
import org.chromium.chrome.browser.backup.BackupCrypto;
import org.chromium.chrome.browser.backup.BackupProgress;
import org.chromium.chrome.browser.backup.BackupPipeline;
import org.chromium.chrome.browser.backup.BackupPrefs;
import org.chromium.chrome.browser.backup.BackupTarget;
import org.chromium.chrome.browser.backup.BackupTargets;
import org.chromium.chrome.browser.backup.CrashReports;
import org.chromium.chrome.browser.backup.IncrementalBackup;
import org.chromium.chrome.browser.backup.ProfileArchive;
import org.chromium.chrome.browser.lifetime.ApplicationLifetime;
import org.chromium.components.browser_ui.settings.EmbeddableSettingsPage;
import org.chromium.components.browser_ui.settings.SettingsUtils;
import org.chromium.ui.widget.Toast;

import java.io.File;
import java.io.FileInputStream;
import java.io.BufferedInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.util.ArrayDeque;
import java.util.Deque;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;

import javax.crypto.Cipher;
import java.util.zip.ZipEntry;
import java.util.zip.ZipInputStream;
import java.util.zip.ZipOutputStream;

/**
 * Exports and imports the whole browser profile as a single .zip file.
 *
 * Google sync is unavailable to third-party Chromium builds, so this is how a
 * profile moves between devices or gets backed up. The archive holds the tab
 * state, the Chrome profile directory (bookmarks, history, cookies, preferences
 * and installed extensions with their storage) and shared preferences.
 */
@NullMarked
public class ProfileBackupSettings extends ChromeBaseSettingsFragment
        implements EmbeddableSettingsPage {
    private static final String TAG = "ProfileBackup";

    private static final String PREF_EXPORT = "export_profile";
    private static final String PREF_IMPORT = "import_profile";

    private static final int REQUEST_EXPORT = 3001;
    private static final int REQUEST_IMPORT = 3002;
    private static final int REQUEST_CRASH_EXPORT = 3003;

    // Non-translated strings, matching the convention DeveloperSettings uses for
    // pages that are not part of upstream Chrome.
    private static final String MSG_TITLE = "Back up profile";

    /**
     * Directories under the app's data dir that make up a profile. Everything
     * else (caches, code caches, crash dumps) is regenerated on demand.
     */
    private static final String[] PROFILE_DIRS = {
        "app_chrome", "app_tabs", "app_active_tabs", "shared_prefs", "databases",
    };

    private final NonNullObservableSupplier<String> mPageTitle =
            ObservableSuppliers.createNonNull(MSG_TITLE);

    /** Held between the password prompt and the file picker returning. */
    private char[] mPendingPassword = new char[0];

    @Override
    public void onCreatePreferences(@Nullable Bundle savedInstanceState, @Nullable String rootKey) {
        SettingsUtils.addPreferencesFromResource(this, R.xml.profile_backup_preferences);

        Preference export = findPreference(PREF_EXPORT);
        if (export != null) {
            export.setOnPreferenceClickListener(
                    pref -> {
                        startExport();
                        return true;
                    });
        }

        // Wire the switch by hand rather than trusting the preference framework's own store:
        // everything else here reads from app shared preferences, and two stores that disagree
        // would silently mean the setting does nothing.
        Preference requireBoth = findPreference("backup_require_both");
        if (requireBoth instanceof androidx.preference.TwoStatePreference) {
            androidx.preference.TwoStatePreference toggle =
                    (androidx.preference.TwoStatePreference) requireBoth;
            toggle.setChecked(requireBoth());
            toggle.setOnPreferenceChangeListener(
                    (pref, value) -> {
                        BackupPrefs.get()
                                .edit()
                                .putBoolean(BackupPrefs.REQUIRE_BOTH, (Boolean) value)
                                .apply();
                        return true;
                    });
        }

        Preference siteData = findPreference("backup_site_data");
        if (siteData != null) {
            siteData.setOnPreferenceClickListener(
                    pref -> {
                        chooseExcludedOrigins();
                        return true;
                    });
        }

        Preference crash = findPreference("export_crash_report");
        if (crash != null) {
            crash.setOnPreferenceClickListener(
                    pref -> {
                        startCrashExport();
                        return true;
                    });
        }

        Preference restore = findPreference("restore_from_destination");
        if (restore != null) {
            restore.setOnPreferenceClickListener(
                    pref -> {
                        restoreFromDestination();
                        return true;
                    });
        }

        Preference importPref = findPreference(PREF_IMPORT);
        if (importPref != null) {
            importPref.setOnPreferenceClickListener(
                    pref -> {
                        confirmImport();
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

    // ------------------------------------------------------------------ export

    private void startExport() {
        // Ask before opening the picker: the password is what makes the archive readable
        // anywhere other than this handset, so there is no such thing as an export without one.
        promptForPassword(
                /* confirm= */ true,
                password -> {
                    mPendingPassword = password;
                    Intent intent = new Intent(Intent.ACTION_CREATE_DOCUMENT);
                    intent.addCategory(Intent.CATEGORY_OPENABLE);
                    intent.setType("application/octet-stream");
                    intent.putExtra(Intent.EXTRA_TITLE, suggestedFileName());
                    startActivityForResult(intent, REQUEST_EXPORT);
                });
    }

    /** Asks for the backup password; see {@link BackupPasswordDialog}. */
    private void promptForPassword(
            boolean confirm, BackupPasswordDialog.PasswordCallback callback) {
        BackupPasswordDialog.show(
                getActivity(),
                confirm,
                confirm ? "Set a backup password" : "Enter the backup password",
                confirm
                        ? "This password is the only way to restore the backup on another device."
                                + " It cannot be recovered if you forget it."
                        : "The password this backup was created with.",
                callback);
    }

    private static String suggestedFileName() {
        // No date formatting dependency: the wall clock is only used to keep
        // successive exports from colliding in the file picker.
        // .szb, not .zip: the contents are an encrypted Saulium backup, and naming it .zip
        // invites someone to try opening it with an archiver and conclude it is corrupt.
        return String.format(
                Locale.US, "saulium-profile-%d.szb", System.currentTimeMillis() / 1000);
    }

    // ------------------------------------------------------------------ import

    private void confirmImport() {
        Activity activity = getActivity();
        if (activity == null) return;
        new AlertDialog.Builder(activity)
                .setTitle("Replace this profile?")
                .setMessage(
                        "Importing discards the tabs, bookmarks, history, cookies, settings and "
                                + "extensions currently in this browser and replaces them with the "
                                + "contents of the file you pick. This cannot be undone. The "
                                + "browser restarts when the import finishes.")
                .setNegativeButton("Cancel", (dialog, which) -> dialog.dismiss())
                .setPositiveButton(
                        "Choose file",
                        (dialog, which) -> {
                            dialog.dismiss();
                            Intent intent = new Intent(Intent.ACTION_OPEN_DOCUMENT);
                            intent.addCategory(Intent.CATEGORY_OPENABLE);
                            intent.setType("*/*");
                            startActivityForResult(intent, REQUEST_IMPORT);
                        })
                .show();
    }

    @Override
    public void onActivityResult(int requestCode, int resultCode, @Nullable Intent data) {
        super.onActivityResult(requestCode, resultCode, data);
        if (resultCode != Activity.RESULT_OK || data == null || data.getData() == null) return;
        Uri uri = data.getData();

        if (requestCode == REQUEST_CRASH_EXPORT) {
            toast("Saving crash report…");
            PostTask.postTask(TaskTraits.BEST_EFFORT_MAY_BLOCK, () -> runCrashExport(uri));
        } else if (requestCode == REQUEST_EXPORT) {
            toast("Exporting profile…");
            PostTask.postTask(TaskTraits.BEST_EFFORT_MAY_BLOCK, () -> runExport(uri));
        } else if (requestCode == REQUEST_IMPORT) {
            toast("Importing profile…");
            PostTask.postTask(TaskTraits.BEST_EFFORT_MAY_BLOCK, () -> runImport(uri));
        }
    }

    // ------------------------------------------------------------------- work

    private File dataDirRoot() {
        // getDataDirectory() is .../app_chrome; the profile spans several
        // siblings of it, so operate on the parent.
        return new File(PathUtils.getDataDirectory()).getParentFile();
    }

    private void runExport(Uri target) {
        char[] password = mPendingPassword;
        mPendingPassword = new char[0];
        if (password.length == 0) {
            postToast("Export cancelled: no password was set.");
            return;
        }

        File root = dataDirRoot();
        File scratch = new File(getActivity().getCacheDir(), "backup_scratch");
        scratch.mkdirs();

        try {
            // Best effort: without a device key the backup is still fully restorable with the
            // password, it just cannot be unlocked here by fingerprint.
            java.security.PublicKey publicKey = null;
            try {
                BackupCrypto.ensureKeyPair();
                publicKey = BackupCrypto.getPublicKey();
            } catch (Exception e) {
                Log.w(TAG, "No device key; password-only backup", e);
            }

            BackupPipeline.Result result;
            try (OutputStream out = getActivity().getContentResolver().openOutputStream(target)) {
                if (out == null) throw new IOException("could not open the chosen file");
                result =
                        BackupPipeline.exportTo(
                                root,
                                scratch,
                                out,
                                BackupPrefs.excludedOrigins(),
                                password,
                                publicKey,
                                /* smallest= */ false);
            }
            postToast(
                    String.format(
                            Locale.US,
                            "Backed up %d files (%d MB encrypted)",
                            result.files,
                            result.bytes / (1024 * 1024)));
        } catch (Exception e) {
            Log.e(TAG, "export failed", e);
            postToast("Export failed: " + e.getMessage());
        } finally {
            java.util.Arrays.fill(password, '\u0000');
            deleteRecursively(scratch);
        }
    }

    private boolean requireBoth() {
        return BackupPrefs.bool(BackupPrefs.REQUIRE_BOTH);
    }

    /**
     * Lets the user drop individual sites' stored data from backups.
     *
     * <p>Included by default, but site data dominates the archive - measured at 73% of one real
     * profile, with a single origin accounting for 385 MB - so the sizes are shown against each
     * entry. A whole origin goes in or out together; excluding only half of one would leave that
     * site's database corrupt on restore.
     */
    private void chooseExcludedOrigins() {
        Activity activity = getActivity();
        if (activity == null) return;
        postToast("Measuring site data\u2026");
        PostTask.postTask(
                TaskTraits.BEST_EFFORT_MAY_BLOCK,
                () -> {
                    List<ProfileArchive.OriginUsage> origins =
                            ProfileArchive.listIndexedDbOrigins(dataDirRoot());
                    PostTask.postTask(
                            TaskTraits.UI_DEFAULT, () -> showOriginDialog(activity, origins));
                });
    }

    private void showOriginDialog(Activity activity, List<ProfileArchive.OriginUsage> origins) {
        if (origins.isEmpty()) {
            toast("No site data stored yet.");
            return;
        }
        Set<String> excluded = BackupPrefs.excludedOrigins();
        String[] labels = new String[origins.size()];
        boolean[] included = new boolean[origins.size()];
        for (int i = 0; i < origins.size(); i++) {
            ProfileArchive.OriginUsage usage = origins.get(i);
            labels[i] =
                    usage.displayName() + "  (" + ProfileArchive.formatSize(usage.bytes) + ")";
            included[i] = !excluded.contains(usage.origin);
        }

        new AlertDialog.Builder(activity)
                .setTitle("Site data to include")
                .setMultiChoiceItems(
                        labels,
                        included,
                        (dialog, which, isChecked) -> included[which] = isChecked)
                .setNegativeButton("Cancel", (dialog, which) -> dialog.dismiss())
                .setPositiveButton(
                        "Save",
                        (dialog, which) -> {
                            Set<String> nowExcluded = new HashSet<>();
                            for (int i = 0; i < origins.size(); i++) {
                                if (!included[i]) nowExcluded.add(origins.get(i).origin);
                            }
                            BackupPrefs.get()
                                    .edit()
                                    .putStringSet(BackupPrefs.EXCLUDED_ORIGINS, nowExcluded)
                                    .apply();
                            toast(
                                    nowExcluded.isEmpty()
                                            ? "Backing up all site data"
                                            : "Excluding " + nowExcluded.size() + " site(s)");
                        })
                .show();
    }

    private void runImport(Uri source) {
        boolean encrypted;
        try (InputStream probe = getActivity().getContentResolver().openInputStream(source)) {
            if (probe == null) throw new IOException("could not open the chosen file");
            encrypted = BackupPipeline.isEncryptedBackup(new BufferedInputStream(probe));
        } catch (IOException e) {
            postToast("Import failed: " + e.getMessage());
            return;
        }

        if (!encrypted) {
            // Exports written before encryption existed are plain zips; keep reading them.
            runLegacyZipImport(source);
            return;
        }
        PostTask.postTask(
                TaskTraits.UI_DEFAULT,
                () ->
                        promptForUnlock(
                                (password, cipher) ->
                                        PostTask.postTask(
                                                TaskTraits.BEST_EFFORT_MAY_BLOCK,
                                                () ->
                                                        runEncryptedImport(
                                                                source, password, cipher))));
    }

    /**
     * Chooses how to unlock a restore: fingerprint if this device holds the key, otherwise the
     * password. The password is always offered, because a device key is lost with the device.
     */
    /**
     * Receives whichever credential the user proved.
     *
     * <p>Always invoked on the UI thread. It is the continuation of a dialog flow, and callers
     * build UI from it — a progress dialog cannot be constructed off the UI thread. Each caller
     * posts its own blocking work, so delivering on a background thread here would be both wrong
     * and redundant.
     */
    private interface UnlockCallback {
        void onUnlocked(char[] password, @Nullable Cipher cipher);
    }

    private void promptForUnlock(UnlockCallback callback) {
        Activity activity = getActivity();
        if (activity == null) return;

        java.security.PrivateKey privateKey = null;
        try {
            privateKey = BackupCrypto.getPrivateKey();
        } catch (Exception e) {
            Log.w(TAG, "No device key available", e);
        }
        if (privateKey == null || Build.VERSION.SDK_INT < Build.VERSION_CODES.P) {
            promptForPassword(
                    /* confirm= */ false,
                    password -> callback.onUnlocked(password, null));
            return;
        }

        final Cipher cipher;
        try {
            cipher = BackupCrypto.unwrapCipher(privateKey);
        } catch (Exception e) {
            // A new fingerprint enrolment invalidates the key by design; the password still works.
            Log.w(TAG, "Device key unusable, falling back to password", e);
            promptForPassword(
                    /* confirm= */ false,
                    password -> callback.onUnlocked(password, null));
            return;
        }

        BiometricPrompt.Builder builder =
                new BiometricPrompt.Builder(activity)
                        .setTitle("Unlock backup")
                        .setSubtitle("Confirm your fingerprint to restore this profile");
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            // Strong biometrics only. DEVICE_CREDENTIAL is deliberately absent, so a PIN or
            // pattern cannot stand in; on lockout the password is the way through.
            builder.setAllowedAuthenticators(BiometricManagerStrong());
        }
        builder.setNegativeButton(
                "Use password",
                activity.getMainExecutor(),
                (dialog, which) ->
                        promptForPassword(
                                /* confirm= */ false,
                                password -> callback.onUnlocked(password, null)));

        builder.build()
                .authenticate(
                        new BiometricPrompt.CryptoObject(cipher),
                        new CancellationSignal(),
                        activity.getMainExecutor(),
                        new BiometricPrompt.AuthenticationCallback() {
                            @Override
                            public void onAuthenticationSucceeded(
                                    BiometricPrompt.AuthenticationResult result) {
                                Cipher authorised = result.getCryptoObject().getCipher();
                                if (!requireBoth()) {
                                    callback.onUnlocked(new char[0], authorised);
                                    return;
                                }
                                // Two factors: the fingerprint has been proven, now prove the
                                // password. Decrypting through the password wrap is what actually
                                // checks it - accepting a typed string and then ignoring it would
                                // be theatre.
                                promptForPassword(
                                        /* confirm= */ false,
                                        typed -> callback.onUnlocked(typed, null));
                            }

                            @Override
                            public void onAuthenticationError(int code, CharSequence message) {
                                postToast("Unlock cancelled: " + message);
                            }
                        });
    }

    /** BIOMETRIC_STRONG, spelled out to avoid depending on androidx.biometric. */
    private static int BiometricManagerStrong() {
        return android.hardware.biometrics.BiometricManager.Authenticators.BIOMETRIC_STRONG;
    }

    // ------------------------------------------------------------ crash export

    /**
     * Offers to save whatever crash evidence exists.
     *
     * <p>Checked before the picker opens: sending someone to choose a filename and then telling
     * them there was nothing to save is a worse experience than saying so up front.
     */
    private void startCrashExport() {
        PostTask.postTask(
                TaskTraits.BEST_EFFORT_MAY_BLOCK,
                () -> {
                    int count = CrashReports.list().size();
                    PostTask.postTask(
                            TaskTraits.UI_DEFAULT,
                            () -> {
                                if (count == 0) {
                                    toast("No crash reports on this device");
                                    return;
                                }
                                Intent intent = new Intent(Intent.ACTION_CREATE_DOCUMENT);
                                intent.addCategory(Intent.CATEGORY_OPENABLE);
                                intent.setType("application/zip");
                                intent.putExtra(
                                        Intent.EXTRA_TITLE,
                                        String.format(
                                                Locale.US,
                                                "saulium-crash-%d.zip",
                                                System.currentTimeMillis() / 1000));
                                startActivityForResult(intent, REQUEST_CRASH_EXPORT);
                            });
                });
    }

    private void runCrashExport(Uri target) {
        try (OutputStream out = getActivity().getContentResolver().openOutputStream(target)) {
            if (out == null) throw new IOException("could not open the chosen file");
            int written = CrashReports.exportTo(out, null);
            postToast(
                    written == 0
                            ? "No crash reports to save"
                            : String.format(Locale.US, "Saved %d crash report(s)", written));
        } catch (Exception e) {
            Log.e(TAG, "crash export failed", e);
            postToast("Could not save the crash report: " + e.getMessage());
        }
    }

    // --------------------------------------------------- restore from a server

    /** Lists what the configured destination holds and offers to restore one of them. */
    private void restoreFromDestination() {
        BackupTarget target = BackupTargets.fromPreferences();
        if (target == null) {
            toast("Set a backup destination first");
            return;
        }
        toast("Looking for backups…");
        PostTask.postTask(
                TaskTraits.BEST_EFFORT_MAY_BLOCK,
                () -> {
                    List<String> snapshots;
                    try {
                        snapshots = IncrementalBackup.listSnapshots(target);
                    } catch (IOException e) {
                        Log.w(TAG, "Could not list snapshots", e);
                        postToast("Could not reach the destination: " + e.getMessage());
                        return;
                    }
                    PostTask.postTask(
                            TaskTraits.UI_DEFAULT, () -> showSnapshotPicker(target, snapshots));
                });
    }

    private void showSnapshotPicker(BackupTarget target, List<String> snapshots) {
        Activity activity = getActivity();
        if (activity == null) return;
        if (snapshots.isEmpty()) {
            toast("No backups found at that destination");
            return;
        }

        java.text.SimpleDateFormat format =
                new java.text.SimpleDateFormat("d MMM yyyy, HH:mm", Locale.getDefault());
        String[] labels = new String[snapshots.size()];
        for (int i = 0; i < snapshots.size(); i++) {
            long stamp = IncrementalBackup.timestampOf(snapshots.get(i));
            labels[i] = stamp < 0 ? snapshots.get(i) : format.format(new java.util.Date(stamp));
        }

        new AlertDialog.Builder(activity)
                .setTitle("Restore which backup?")
                .setItems(
                        labels,
                        (dialog, which) -> confirmSnapshotRestore(target, snapshots.get(which)))
                .setNegativeButton("Cancel", (dialog, which) -> dialog.dismiss())
                .show();
    }

    private void confirmSnapshotRestore(BackupTarget target, String snapshot) {
        Activity activity = getActivity();
        if (activity == null) return;
        new AlertDialog.Builder(activity)
                .setTitle("Replace this profile?")
                .setMessage(
                        "Everything currently in this browser is discarded and replaced with the"
                            + " contents of the backup. This cannot be undone. The browser restarts"
                            + " when the restore finishes.")
                .setNegativeButton("Cancel", (dialog, which) -> dialog.dismiss())
                .setPositiveButton(
                        "Restore",
                        (dialog, which) -> {
                            dialog.dismiss();
                            promptForUnlock(
                                    (password, cipher) -> {
                                        DialogProgress progress =
                                                new DialogProgress(activity, "Restoring backup");
                                        PostTask.postTask(
                                                TaskTraits.BEST_EFFORT_MAY_BLOCK,
                                                () ->
                                                        runSnapshotRestore(
                                                                target,
                                                                snapshot,
                                                                password,
                                                                cipher,
                                                                progress));
                                    });
                        })
                .show();
    }

    private void runSnapshotRestore(
            BackupTarget target,
            String snapshot,
            char[] password,
            @Nullable Cipher cipher,
            DialogProgress progress) {
        File root = dataDirRoot();
        File staging = new File(root, "profile_import_staging");
        File scratch = new File(getActivity().getCacheDir(), "restore_scratch");
        deleteRecursively(staging);
        staging.mkdirs();
        scratch.mkdirs();

        int files;
        try {
            files =
                    IncrementalBackup.restore(
                            target, snapshot, scratch, staging, password, cipher, progress);
        } catch (Exception e) {
            Log.e(TAG, "snapshot restore failed", e);
            deleteRecursively(staging);
            deleteRecursively(scratch);
            progress.dismiss();
            postToast("Restore failed: " + e.getMessage());
            return;
        } finally {
            java.util.Arrays.fill(password, ' ');
            deleteRecursively(scratch);
        }

        progress.dismiss();
        if (files == 0) {
            deleteRecursively(staging);
            postToast("Restore failed: that backup contained no files");
            return;
        }
        swapStagedProfile(staging, root, files);
    }

    /**
     * A determinate progress dialog driven by {@link BackupProgress}.
     *
     * <p>In-app rather than a notification because a restore is something the user is sitting and
     * waiting for, and because it ends by restarting the browser.
     */
    private class DialogProgress implements BackupProgress {
        private final AlertDialog mDialog;
        private final android.widget.TextView mLabel;
        private final android.widget.TextView mPercent;
        private final android.widget.ProgressBar mBar;
        private final android.widget.ProgressBar mSpinner;

        DialogProgress(Activity activity, String title) {
            float density = activity.getResources().getDisplayMetrics().density;
            int pad = Math.round(24 * density);
            int gap = Math.round(12 * density);
            int spinnerSize = Math.round(22 * density);

            android.widget.LinearLayout layout = new android.widget.LinearLayout(activity);
            layout.setOrientation(android.widget.LinearLayout.VERTICAL);
            layout.setPadding(pad, gap, pad, gap);

            // Spinner beside the stage name. The bar answers "how far through this stage", the
            // spinner answers "is anything still happening" — a determinate bar that stops moving
            // during a slow file looks identical to one that has hung.
            android.widget.LinearLayout row = new android.widget.LinearLayout(activity);
            row.setOrientation(android.widget.LinearLayout.HORIZONTAL);
            row.setGravity(android.view.Gravity.CENTER_VERTICAL);

            mSpinner = new android.widget.ProgressBar(activity);
            mSpinner.setIndeterminate(true);
            android.widget.LinearLayout.LayoutParams spinnerParams =
                    new android.widget.LinearLayout.LayoutParams(spinnerSize, spinnerSize);
            spinnerParams.setMarginEnd(gap);
            row.addView(mSpinner, spinnerParams);

            mLabel = new android.widget.TextView(activity);
            row.addView(
                    mLabel,
                    new android.widget.LinearLayout.LayoutParams(
                            0, android.view.ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
            layout.addView(row);

            android.widget.LinearLayout barRow = new android.widget.LinearLayout(activity);
            barRow.setOrientation(android.widget.LinearLayout.HORIZONTAL);
            barRow.setGravity(android.view.Gravity.CENTER_VERTICAL);
            android.widget.LinearLayout.LayoutParams barRowParams =
                    new android.widget.LinearLayout.LayoutParams(
                            android.view.ViewGroup.LayoutParams.MATCH_PARENT,
                            android.view.ViewGroup.LayoutParams.WRAP_CONTENT);
            barRowParams.topMargin = gap;
            layout.addView(barRow, barRowParams);

            mBar =
                    new android.widget.ProgressBar(
                            activity, null, android.R.attr.progressBarStyleHorizontal);
            mBar.setMax(100);
            barRow.addView(
                    mBar,
                    new android.widget.LinearLayout.LayoutParams(
                            0, android.view.ViewGroup.LayoutParams.WRAP_CONTENT, 1f));

            mPercent = new android.widget.TextView(activity);
            mPercent.setMinEms(3);
            mPercent.setGravity(android.view.Gravity.END);
            android.widget.LinearLayout.LayoutParams percentParams =
                    new android.widget.LinearLayout.LayoutParams(
                            android.view.ViewGroup.LayoutParams.WRAP_CONTENT,
                            android.view.ViewGroup.LayoutParams.WRAP_CONTENT);
            percentParams.setMarginStart(gap);
            barRow.addView(mPercent, percentParams);

            mDialog =
                    new AlertDialog.Builder(activity)
                            .setTitle(title)
                            .setView(layout)
                            .setCancelable(false)
                            .create();
            mDialog.show();
        }

        @Override
        public void stage(String label, int index, int count) {
            PostTask.postTask(
                    TaskTraits.UI_DEFAULT,
                    () -> {
                        mLabel.setText(
                                String.format(
                                        Locale.US, "%s (%d of %d)", label, index + 1, count));
                        mBar.setProgress(0);
                        mPercent.setText("");
                    });
        }

        @Override
        public void progress(long done, long total) {
            int percent = total > 0 ? (int) Math.min(100, (done * 100) / total) : 0;
            PostTask.postTask(
                    TaskTraits.UI_DEFAULT,
                    () -> {
                        boolean known = total > 0;
                        mBar.setIndeterminate(!known);
                        if (known) {
                            mBar.setProgress(percent);
                            mPercent.setText(String.format(Locale.US, "%d%%", percent));
                        } else {
                            // No denominator, so no number. Showing "0%" for an unknown total
                            // reads as stalled.
                            mPercent.setText("");
                        }
                    });
        }

        void dismiss() {
            PostTask.postTask(
                    TaskTraits.UI_DEFAULT,
                    () -> {
                        if (mDialog.isShowing()) mDialog.dismiss();
                    });
        }
    }

    private void runEncryptedImport(
            Uri source, char[] password, @Nullable Cipher cipher) {
        File root = dataDirRoot();
        File staging = new File(root, "profile_import_staging");
        File scratch = new File(getActivity().getCacheDir(), "restore_scratch");
        deleteRecursively(staging);
        staging.mkdirs();
        scratch.mkdirs();

        int files;
        try (InputStream in = getActivity().getContentResolver().openInputStream(source)) {
            if (in == null) throw new IOException("could not open the chosen file");
            files = BackupPipeline.importFrom(in, scratch, staging, password, cipher);
        } catch (Exception e) {
            Log.e(TAG, "encrypted import failed", e);
            deleteRecursively(staging);
            deleteRecursively(scratch);
            if (cipher != null) {
                // The device key could not open this archive: it may predate the current key, or
                // a new fingerprint enrolment may have invalidated it. Neither is a dead end,
                // because every archive also carries a password wrap - so offer that rather than
                // leaving the user with a failure they cannot act on.
                PostTask.postTask(
                        TaskTraits.UI_DEFAULT,
                        () -> {
                            toast("Fingerprint could not open this backup; use the password.");
                            promptForPassword(
                                    /* confirm= */ false,
                                    typed ->
                                            PostTask.postTask(
                                                    TaskTraits.BEST_EFFORT_MAY_BLOCK,
                                                    () -> runEncryptedImport(source, typed, null)));
                        });
                return;
            }
            postToast("Import failed: " + e.getMessage());
            return;
        } finally {
            java.util.Arrays.fill(password, '\u0000');
        }
        deleteRecursively(scratch);

        if (files == 0) {
            deleteRecursively(staging);
            postToast("Import failed: the archive contained no files");
            return;
        }
        swapStagedProfile(staging, root, files);
    }

    /** Moves a staged profile into place and restarts. Shared by both import formats. */
    private void swapStagedProfile(File staging, File root, int files) {
        for (String dir : PROFILE_DIRS) {
            File staged = new File(staging, dir);
            if (!staged.isDirectory()) continue;
            File live = new File(root, dir);
            deleteRecursively(live);
            if (!staged.renameTo(live)) {
                Log.e(TAG, "could not move %s into place", dir);
            }
        }
        deleteRecursively(staging);
        postToast(String.format(Locale.US, "Imported %d files. Restarting\u2026", files));
        PostTask.postTask(TaskTraits.UI_DEFAULT, () -> ApplicationLifetime.terminate(true));
    }

    private void runLegacyZipImport(Uri source) {
        File root = dataDirRoot();
        // Stage first: a half-extracted archive over a live profile would leave
        // the browser in a state no restart could recover from.
        File staging = new File(root, "profile_import_staging");
        deleteRecursively(staging);
        if (!staging.mkdirs()) {
            postToast("Import failed: could not create staging directory");
            return;
        }

        int files = 0;
        try (InputStream raw = getActivity().getContentResolver().openInputStream(source);
                ZipInputStream zip = new ZipInputStream(raw)) {
            ZipEntry entry;
            while ((entry = zip.getNextEntry()) != null) {
                if (entry.isDirectory()) continue;
                File out = new File(staging, entry.getName());
                // Zip-slip guard: an entry named ../../something would otherwise
                // escape the staging directory and write anywhere the app can.
                if (!out.getCanonicalPath().startsWith(staging.getCanonicalPath() + File.separator)) {
                    throw new IOException("refusing entry outside the archive root: "
                            + entry.getName());
                }
                File parent = out.getParentFile();
                if (parent != null && !parent.isDirectory() && !parent.mkdirs()) {
                    throw new IOException("could not create " + parent);
                }
                try (OutputStream os = new FileOutputStream(out)) {
                    copy(zip, os);
                }
                files++;
            }
        } catch (IOException | SecurityException e) {
            Log.e(TAG, "import failed", e);
            deleteRecursively(staging);
            postToast("Import failed: " + e.getMessage());
            return;
        }

        if (files == 0) {
            deleteRecursively(staging);
            postToast("Import failed: the archive contained no files");
            return;
        }

        // Swap the staged copy in. Anything still holding these files keeps its
        // open descriptors, which is why the browser restarts immediately after.
        for (String dir : PROFILE_DIRS) {
            File staged = new File(staging, dir);
            if (!staged.isDirectory()) continue;
            File live = new File(root, dir);
            deleteRecursively(live);
            if (!staged.renameTo(live)) {
                Log.e(TAG, "could not move %s into place", dir);
            }
        }
        deleteRecursively(staging);

        postToast(String.format(Locale.US, "Imported %d files. Restarting…", files));
        PostTask.postTask(TaskTraits.UI_DEFAULT, () -> ApplicationLifetime.terminate(true));
    }

    // ------------------------------------------------------------------ utils

    private static long copy(InputStream in, OutputStream out) throws IOException {
        byte[] buffer = new byte[16 * 1024];
        long total = 0;
        int read;
        while ((read = in.read(buffer)) != -1) {
            out.write(buffer, 0, read);
            total += read;
        }
        return total;
    }

    private static void deleteRecursively(File target) {
        if (!target.exists()) return;
        File[] children = target.listFiles();
        if (children != null) {
            for (File child : children) deleteRecursively(child);
        }
        if (!target.delete()) Log.w(TAG, "could not delete %s", target);
    }

    private void toast(String message) {
        Activity activity = getActivity();
        if (activity != null) Toast.makeText(activity, message, Toast.LENGTH_SHORT).show();
    }

    private void postToast(String message) {
        PostTask.postTask(TaskTraits.UI_DEFAULT, () -> toast(message));
    }
}
