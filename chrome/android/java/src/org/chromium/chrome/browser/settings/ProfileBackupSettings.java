// Copyright 2026 The Ultimatum Authors
// Use of this source code is governed by a BSD-style license that can be
// found in the LICENSE file.

package org.chromium.chrome.browser.settings;

import android.app.Activity;
import android.app.AlertDialog;
import android.content.Intent;
import android.net.Uri;
import android.os.Bundle;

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
import org.chromium.chrome.browser.lifetime.ApplicationLifetime;
import org.chromium.components.browser_ui.settings.EmbeddableSettingsPage;
import org.chromium.components.browser_ui.settings.SettingsUtils;
import org.chromium.ui.widget.Toast;

import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.util.ArrayDeque;
import java.util.Deque;
import java.util.Locale;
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
        Intent intent = new Intent(Intent.ACTION_CREATE_DOCUMENT);
        intent.addCategory(Intent.CATEGORY_OPENABLE);
        intent.setType("application/zip");
        intent.putExtra(Intent.EXTRA_TITLE, suggestedFileName());
        startActivityForResult(intent, REQUEST_EXPORT);
    }

    private static String suggestedFileName() {
        // No date formatting dependency: the wall clock is only used to keep
        // successive exports from colliding in the file picker.
        return String.format(
                Locale.US, "saulium-profile-%d.zip", System.currentTimeMillis() / 1000);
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
        File root = dataDirRoot();
        int files = 0;
        long bytes = 0;
        try (OutputStream raw = getActivity().getContentResolver().openOutputStream(target);
                ZipOutputStream zip = new ZipOutputStream(raw)) {
            for (String dir : PROFILE_DIRS) {
                File start = new File(root, dir);
                if (!start.isDirectory()) continue;
                Deque<File> stack = new ArrayDeque<>();
                stack.push(start);
                while (!stack.isEmpty()) {
                    File current = stack.pop();
                    File[] children = current.listFiles();
                    if (children == null) continue;
                    for (File child : children) {
                        if (child.isDirectory()) {
                            if (!shouldSkip(child.getName())) stack.push(child);
                            continue;
                        }
                        String rel = relativePath(root, child);
                        if (rel == null) continue;
                        zip.putNextEntry(new ZipEntry(rel));
                        bytes += copy(new FileInputStream(child), zip);
                        zip.closeEntry();
                        files++;
                    }
                }
            }
        } catch (IOException | SecurityException e) {
            Log.e(TAG, "export failed", e);
            postToast("Export failed: " + e.getMessage());
            return;
        }
        postToast(String.format(Locale.US, "Exported %d files (%d MB)", files, bytes / (1024 * 1024)));
    }

    private void runImport(Uri source) {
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
