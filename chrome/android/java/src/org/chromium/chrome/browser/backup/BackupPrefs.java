// Copyright 2026 The Ultimatum Authors
// Use of this source code is governed by a BSD-style license that can be
// found in the LICENSE file.

package org.chromium.chrome.browser.backup;

import android.content.SharedPreferences;

import org.chromium.base.ContextUtils;
import org.chromium.build.annotations.NullMarked;
import org.chromium.build.annotations.Nullable;

import java.util.Collections;
import java.util.HashSet;
import java.util.Set;

/**
 * Every shared preference the backup feature reads or writes, in one place.
 *
 * <p>The settings screens and the unattended upload job all consult these, and the two disagreeing
 * would mean a switch that silently does nothing. Keys are spelled once here rather than repeated
 * as literals at each site.
 *
 * <p>The destination keys are the ones the preference framework itself writes, so their names are
 * fixed by the XML and must not be renamed without migrating existing installs.
 */
@NullMarked
public final class BackupPrefs {
    // Destination, written directly by backup_destination_preferences.xml.
    public static final String TARGET_TYPE = "backup_target_type";
    public static final String URL = "backup_url";
    public static final String USERNAME = "backup_username";
    public static final String PASSWORD = "backup_password";
    public static final String BUCKET = "backup_bucket";
    public static final String REGION = "backup_region";

    /** Host key pinned on the first SFTP connection, checked on every later one. */
    public static final String SFTP_HOST_KEY = "backup_sftp_host_key";

    // When to upload, written by backup_destination_preferences.xml.
    public static final String ON_CLOSE = "backup_on_close";
    public static final String ALLOW_METERED = "backup_allow_metered";

    /** IndexedDB origins the user chose to leave out. Empty means everything is included. */
    public static final String EXCLUDED_ORIGINS = "saulium_backup_excluded_origins";

    /** When set, restoring on this device needs the password as well as a fingerprint. */
    public static final String REQUIRE_BOTH = "saulium_backup_require_both";

    // Destination type values, matching @array/backup_target_values.
    public static final String TYPE_NONE = "none";
    public static final String TYPE_WEBDAV = "webdav";
    public static final String TYPE_S3 = "s3";
    public static final String TYPE_SFTP = "sftp";

    private BackupPrefs() {}

    public static SharedPreferences get() {
        return ContextUtils.getAppSharedPreferences();
    }

    /** Returns the stored string, or {@code fallback} when unset or blank. */
    public static String string(String key, String fallback) {
        String value = get().getString(key, null);
        return value == null || value.isEmpty() ? fallback : value;
    }

    public static @Nullable String stringOrNull(String key) {
        String value = get().getString(key, null);
        return value == null || value.isEmpty() ? null : value;
    }

    public static boolean bool(String key) {
        return get().getBoolean(key, false);
    }

    /** IndexedDB origins to leave out of an archive. */
    public static Set<String> excludedOrigins() {
        return new HashSet<>(get().getStringSet(EXCLUDED_ORIGINS, Collections.emptySet()));
    }
}
