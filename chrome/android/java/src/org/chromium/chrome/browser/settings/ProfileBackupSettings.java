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
import android.text.InputType;
import android.widget.Button;
import android.widget.EditText;
import android.widget.LinearLayout;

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
import org.chromium.chrome.browser.backup.BackupPipeline;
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

    /**
     * Directory names skipped anywhere in the tree. These are pure caches: they
     * dominate the profile on disk (hundreds of MB) while carrying nothing the
     * user would miss, and some contain absolute paths that would not survive
     * being restored onto another device anyway.
     */
    private static final String[] SKIP_DIRS = {
        "Cache", "Code Cache", "GPUCache", "DawnCache", "DawnGraphiteCache", "DawnWebGPUCache",
        "GPUPersistentCache", "Crashpad", "Crash Reports", "component_crx_cache",
        "extensions_crx_cache", "OnDeviceHeadSuggestModel", "Subresource Filter",
        "Shared Dictionary", "blob_storage", "Service Worker",
    };

    private final NonNullObservableSupplier<String> mPageTitle =
            ObservableSuppliers.createNonNull(MSG_TITLE);

    /** Preference storing IndexedDB origins the user chose to leave out. */
    private static final String PREF_EXCLUDED_ORIGINS = "saulium_backup_excluded_origins";

    /** When set, restoring on this device needs the password as well as a fingerprint. */
    private static final String PREF_REQUIRE_BOTH = "saulium_backup_require_both";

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
                        org.chromium.base.ContextUtils.getAppSharedPreferences()
                                .edit()
                                .putBoolean(PREF_REQUIRE_BOTH, (Boolean) value)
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

    /** Callback carrying the password the user typed. */
    private interface PasswordCallback {
        void onPassword(char[] password);
    }

    /**
     * Asks for the backup password.
     *
     * <p>Enforces a length floor rather than a character-class rule: length is what actually
     * resists the offline attack this password has to survive, since an uploaded archive can be
     * ground against indefinitely.
     */
    private void promptForPassword(boolean confirm, PasswordCallback callback) {
        Activity activity = getActivity();
        if (activity == null) return;

        LinearLayout layout = new LinearLayout(activity);
        layout.setOrientation(LinearLayout.VERTICAL);
        int pad = Math.round(24 * activity.getResources().getDisplayMetrics().density);
        layout.setPadding(pad, pad / 2, pad, 0);

        EditText first = new EditText(activity);
        first.setHint("Backup password");
        first.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_PASSWORD);
        layout.addView(first);

        EditText second = null;
        if (confirm) {
            second = new EditText(activity);
            second.setHint("Repeat password");
            second.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_PASSWORD);
            layout.addView(second);
        }
        final EditText repeat = second;

        AlertDialog dialog =
                new AlertDialog.Builder(activity)
                        .setTitle(confirm ? "Set a backup password" : "Enter the backup password")
                        .setMessage(
                                confirm
                                        ? "This password is the only way to restore the backup on"
                                                + " another device. It cannot be recovered if you"
                                                + " forget it."
                                        : "The password this backup was created with.")
                        .setView(layout)
                        .setNegativeButton("Cancel", (d, which) -> d.dismiss())
                        .setPositiveButton("Continue", (d, which) -> {})
                        .create();

        // The positive button's listener is replaced after show(), because the stock one dismisses
        // the dialog whatever the listener does — which would throw away what the user typed the
        // moment validation rejected it.
        dialog.setOnShowListener(
                shown -> {
                    Button positive = dialog.getButton(AlertDialog.BUTTON_POSITIVE);
                    positive.setOnClickListener(
                            view -> {
                                String value = first.getText().toString();
                                if (value.length() < 10) {
                                    toast("Use at least 10 characters.");
                                    return;
                                }
                                if (repeat != null
                                        && !value.equals(repeat.getText().toString())) {
                                    toast("The passwords do not match.");
                                    return;
                                }
                                dialog.dismiss();
                                callback.onPassword(value.toCharArray());
                            });
                });
        dialog.show();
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

        if (requestCode == REQUEST_EXPORT) {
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
                                excludedOrigins(),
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
        return org.chromium.base.ContextUtils.getAppSharedPreferences()
                .getBoolean(PREF_REQUIRE_BOTH, false);
    }

    /** IndexedDB origins the user chose to leave out. Empty by default: everything is included. */
    private Set<String> excludedOrigins() {
        return new HashSet<>(
                org.chromium.base.ContextUtils.getAppSharedPreferences()
                        .getStringSet(PREF_EXCLUDED_ORIGINS, java.util.Collections.emptySet()));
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
        Set<String> excluded = excludedOrigins();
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
                            org.chromium.base.ContextUtils.getAppSharedPreferences()
                                    .edit()
                                    .putStringSet(PREF_EXCLUDED_ORIGINS, nowExcluded)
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
        PostTask.postTask(TaskTraits.UI_DEFAULT, () -> promptForRestore(source));
    }

    /**
     * Chooses how to unlock a restore: fingerprint if this device holds the key, otherwise the
     * password. The password is always offered, because a device key is lost with the device.
     */
    private void promptForRestore(Uri source) {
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
                    password ->
                            PostTask.postTask(
                                    TaskTraits.BEST_EFFORT_MAY_BLOCK,
                                    () -> runEncryptedImport(source, password, null)));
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
                    password ->
                            PostTask.postTask(
                                    TaskTraits.BEST_EFFORT_MAY_BLOCK,
                                    () -> runEncryptedImport(source, password, null)));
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
                                password ->
                                        PostTask.postTask(
                                                TaskTraits.BEST_EFFORT_MAY_BLOCK,
                                                () -> runEncryptedImport(source, password, null))));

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
                                    PostTask.postTask(
                                            TaskTraits.BEST_EFFORT_MAY_BLOCK,
                                            () ->
                                                    runEncryptedImport(
                                                            source, new char[0], authorised));
                                    return;
                                }
                                // Two factors: the fingerprint has been proven, now prove the
                                // password. Decrypting through the password wrap is what actually
                                // checks it - accepting a typed string and then ignoring it would
                                // be theatre.
                                promptForPassword(
                                        /* confirm= */ false,
                                        typed ->
                                                PostTask.postTask(
                                                        TaskTraits.BEST_EFFORT_MAY_BLOCK,
                                                        () ->
                                                                runEncryptedImport(
                                                                        source, typed, null)));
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

    private static boolean shouldSkip(String dirName) {
        for (String skip : SKIP_DIRS) {
            if (skip.equals(dirName)) return true;
        }
        return false;
    }

    private static @Nullable String relativePath(File root, File file) {
        String rootPath = root.getAbsolutePath() + File.separator;
        String filePath = file.getAbsolutePath();
        if (!filePath.startsWith(rootPath)) return null;
        return filePath.substring(rootPath.length());
    }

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
