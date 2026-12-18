// Copyright 2026 The Ultimatum Authors
// Use of this source code is governed by a BSD-style license that can be
// found in the LICENSE file.

package org.chromium.chrome.browser.backup;

import org.chromium.build.annotations.NullMarked;
import org.chromium.build.annotations.Nullable;

/**
 * Builds the configured {@link BackupTarget} from stored settings.
 *
 * <p>Lives here rather than in the settings screen so the unattended upload job can reach it
 * without settings code being loaded, and so that the destination which tests clean from the
 * settings screen is byte-for-byte the one that runs when nobody is watching.
 */
@NullMarked
public final class BackupTargets {
    private BackupTargets() {}

    /** Returns the configured target, or null when the settings are absent or incomplete. */
    public static @Nullable BackupTarget fromPreferences() {
        String type = BackupPrefs.string(BackupPrefs.TARGET_TYPE, BackupPrefs.TYPE_NONE);
        String url = BackupPrefs.string(BackupPrefs.URL, "");
        String user = BackupPrefs.string(BackupPrefs.USERNAME, "");
        String password = BackupPrefs.secret(BackupPrefs.PASSWORD, "");
        if (url.isEmpty()) return null;

        // Everything lands under a folder of its own. The address names the root of the user's
        // storage, so writing chunks directly into it would litter their home directory.
        String folder = folderName();

        if (BackupPrefs.TYPE_WEBDAV.equals(type)) {
            return new WebDavTarget(join(url, folder), user, password);
        }
        if (BackupPrefs.TYPE_SFTP.equals(type)) {
            return sftpFrom(url, user, password, folder);
        }
        if (BackupPrefs.TYPE_S3.equals(type)) {
            String bucket = BackupPrefs.string(BackupPrefs.BUCKET, "");
            if (bucket.isEmpty()) return null;
            return new S3Target(
                    url,
                    BackupPrefs.string(BackupPrefs.REGION, "us-east-1"),
                    bucket,
                    user,
                    password,
                    folder,
                    /* pathStyle= */ true);
        }
        return null;
    }

    /** The configured folder name, sanitised, never empty. */
    public static String folderName() {
        String folder = BackupPrefs.string(BackupPrefs.FOLDER, BackupPrefs.DEFAULT_FOLDER);
        // Strip slashes rather than rejecting them: a user typing "/backups/" means the same thing
        // as "backups", and a leading slash would otherwise escape to the storage root.
        folder = folder.replaceAll("^/+|/+$", "").trim();
        return folder.isEmpty() ? BackupPrefs.DEFAULT_FOLDER : folder;
    }

    private static String join(String base, String folder) {
        String trimmed = base.endsWith("/") ? base.substring(0, base.length() - 1) : base;
        return trimmed + "/" + folder;
    }

    /** Parses {@code sftp://host[:port]/remote/dir} and pins the host key on first use. */
    private static BackupTarget sftpFrom(
            String url, String user, String password, String folder) {
        String rest = url.replaceFirst("^sftp://", "");
        int slash = rest.indexOf('/');
        String hostPart = slash == -1 ? rest : rest.substring(0, slash);
        String remoteDir = slash == -1 ? "." : rest.substring(slash);

        int port = 22;
        String host = hostPart;
        int colon = hostPart.indexOf(':');
        if (colon > 0) {
            host = hostPart.substring(0, colon);
            try {
                port = Integer.parseInt(hostPart.substring(colon + 1));
            } catch (NumberFormatException e) {
                port = 22;
            }
        }

        return new SftpTarget(
                host,
                port,
                user,
                join(remoteDir, folder),
                password,
                /* privateKeyPath= */ null,
                BackupPrefs.stringOrNull(BackupPrefs.SFTP_HOST_KEY),
                (keyType, base64Key, fingerprint) ->
                        // Trust on first use: remember what answered, so an impostor on a later
                        // connection is refused rather than silently accepted.
                        BackupPrefs.get()
                                .edit()
                                .putString(BackupPrefs.SFTP_HOST_KEY, base64Key)
                                .apply());
    }
}
