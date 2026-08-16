// Copyright 2026 The Ultimatum Authors
// Use of this source code is governed by a BSD-style license that can be
// found in the LICENSE file.

package org.chromium.chrome.browser.backup;

import org.chromium.build.annotations.NullMarked;

import java.io.File;
import java.io.IOException;
import java.util.List;

/**
 * Somewhere finished backups are stored.
 *
 * <p>Implementations move opaque, already-encrypted blobs; none of them ever see plaintext, and none
 * should be given a way to. Everything here blocks and must run off the UI thread.
 */
@NullMarked
public interface BackupTarget {
    /** One stored object. */
    class Entry {
        public final String name;
        public final long bytes;

        /** Milliseconds since the epoch, or 0 when the target does not report it. */
        public final long modifiedMillis;

        public Entry(String name, long bytes, long modifiedMillis) {
            this.name = name;
            this.bytes = bytes;
            this.modifiedMillis = modifiedMillis;
        }
    }

    /** Short label for settings, e.g. {@code "WebDAV (nextcloud.example.com)"}. */
    String displayName();

    /**
     * Checks the target is reachable and the credentials work, without transferring a backup.
     *
     * <p>Used by the settings screen so a misconfiguration surfaces immediately rather than at the
     * first unattended upload, where nobody is watching.
     */
    void checkAccess() throws IOException;

    /** Stores {@code file} under {@code name}, replacing any existing object with that name. */
    void upload(String name, File file) throws IOException;

    /** Lists stored objects. */
    List<Entry> list() throws IOException;

    /** Fetches {@code name} into {@code dest}. */
    void download(String name, File dest) throws IOException;

    /** Removes {@code name}. Used by retention, which prunes oldest first. */
    void delete(String name) throws IOException;
}
