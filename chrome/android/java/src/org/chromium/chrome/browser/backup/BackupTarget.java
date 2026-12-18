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
     * Creates the backup folder if it is not already there.
     *
     * <p>Called before the first upload of a run. The address the user gives is the root of their
     * storage, and backups live in a subfolder of it, so that folder has to be brought into
     * existence — a WebDAV PUT into a collection that does not exist fails, and so does an SFTP
     * write into a missing directory. Object stores have no directories, so for them this is
     * nothing.
     *
     * <p>Must succeed quietly when the folder already exists, which is the usual case.
     */
    default void ensureFolder(String subPath) throws IOException {}

    /**
     * Checks the target is reachable and the credentials work, without transferring a backup.
     *
     * <p>Used by the settings screen so a misconfiguration surfaces immediately rather than at the
     * first unattended upload, where nobody is watching.
     */
    void checkAccess() throws IOException;

    /** Told how many bytes of the current object have gone out, so a bar can move mid-file. */
    interface BytesWritten {
        void onBytes(long written);
    }

    /** Stores {@code file} under {@code name}, replacing any existing object with that name. */
    void upload(String name, File file) throws IOException;

    /**
     * Same, reporting progress as the bytes go out.
     *
     * <p>Worth having because chunk sizes are wildly uneven: most are a few kilobytes and land
     * instantly, but a LevelDB table can be nine megabytes, and reporting only on completion leaves
     * the bar frozen for seconds at a time on exactly the files that take longest.
     *
     * <p>Default ignores the sink, so a target that has not implemented it still works at
     * per-object granularity.
     */
    default void upload(String name, File file, BytesWritten sink) throws IOException {
        upload(name, file);
    }

    /** Lists stored objects. */
    List<Entry> list() throws IOException;

    /** Fetches {@code name} into {@code dest}. */
    void download(String name, File dest) throws IOException;

    /** Removes {@code name}. Used by retention, which prunes oldest first. */
    void delete(String name) throws IOException;
}
