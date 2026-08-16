// Copyright 2026 The Ultimatum Authors
// Use of this source code is governed by a BSD-style license that can be
// found in the LICENSE file.

package org.chromium.chrome.browser.backup;

import org.chromium.build.annotations.NullMarked;

import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.util.ArrayList;
import java.util.List;

/**
 * What one snapshot contains: a list of files and the content each holds.
 *
 * <p>A snapshot is a manifest plus the chunks it names. The manifest is the only part that is
 * rewritten every time; chunks are shared between snapshots, which is what makes a routine backup
 * small. Measured on a real profile, 385 MB of it is IndexedDB blobs written once and never
 * mutated, and LevelDB SSTs are immutable by design, so a second snapshot re-uploads almost
 * nothing.
 *
 * <p>Entries carry size and modification time as well as the hash. Neither is trusted for
 * correctness — the hash decides what a file contains — but together they let a re-scan skip
 * re-reading a file whose metadata has not moved.
 *
 * <p>Layout, all big-endian, repeated {@code count} times after the header:
 *
 * <pre>
 *   bytes  magic "SLMF"
 *   int    format version
 *   int    entry count
 *   ---
 *   int    path length
 *   bytes  path, UTF-8, relative to the data root, '/' separated
 *   long   file size
 *   long   modified time, millis since the epoch
 *   bytes  content hash, 32 bytes of SHA-256
 * </pre>
 */
@NullMarked
public final class BackupManifest {
    private static final byte[] MAGIC = {'S', 'L', 'M', 'F'};
    private static final int FORMAT_VERSION = 1;

    /** SHA-256. */
    public static final int HASH_LENGTH = 32;

    /** Guards against a corrupt length being turned into an enormous allocation. */
    private static final int MAX_PATH_LENGTH = 4096;

    private static final int MAX_ENTRIES = 5_000_000;

    /** One file in a snapshot. */
    public static class Entry {
        public final String path;
        public final long size;
        public final long modifiedMillis;
        public final byte[] hash;

        public Entry(String path, long size, long modifiedMillis, byte[] hash) {
            this.path = path;
            this.size = size;
            this.modifiedMillis = modifiedMillis;
            this.hash = hash;
        }
    }

    private final List<Entry> mEntries = new ArrayList<>();

    public void add(Entry entry) {
        mEntries.add(entry);
    }

    public List<Entry> entries() {
        return mEntries;
    }

    public int size() {
        return mEntries.size();
    }

    /** Total bytes the snapshot represents, whether or not they need uploading. */
    public long totalBytes() {
        long total = 0;
        for (Entry entry : mEntries) total += entry.size;
        return total;
    }

    public void writeTo(File dest) throws IOException {
        try (DataOutputStream out =
                new DataOutputStream(
                        new java.io.BufferedOutputStream(new FileOutputStream(dest)))) {
            writeTo(out);
        }
    }

    /** Writes into an open stream, so a caller can put its own header in front. */
    public void writeTo(DataOutputStream out) throws IOException {
        {
            out.write(MAGIC);
            out.writeInt(FORMAT_VERSION);
            out.writeInt(mEntries.size());
            for (Entry entry : mEntries) {
                byte[] path = entry.path.getBytes("UTF-8");
                out.writeInt(path.length);
                out.write(path);
                out.writeLong(entry.size);
                out.writeLong(entry.modifiedMillis);
                out.write(entry.hash);
            }
        }
    }

    public static BackupManifest readFrom(File source) throws IOException {
        try (DataInputStream in =
                new DataInputStream(new java.io.BufferedInputStream(new FileInputStream(source)))) {
            return readFrom(in);
        }
    }

    /** Reads from an open stream positioned at the manifest's magic. */
    public static BackupManifest readFrom(DataInputStream in) throws IOException {
        {
            byte[] magic = new byte[MAGIC.length];
            in.readFully(magic);
            if (!java.util.Arrays.equals(magic, MAGIC)) {
                throw new IOException("Not a backup manifest.");
            }
            int version = in.readInt();
            if (version != FORMAT_VERSION) {
                throw new IOException("Manifest was written by a newer version of the browser.");
            }
            int count = in.readInt();
            if (count < 0 || count > MAX_ENTRIES) {
                throw new IOException("Manifest is corrupt: entry count " + count);
            }

            BackupManifest manifest = new BackupManifest();
            for (int i = 0; i < count; i++) {
                int pathLength = in.readInt();
                if (pathLength <= 0 || pathLength > MAX_PATH_LENGTH) {
                    throw new IOException("Manifest is corrupt: path length " + pathLength);
                }
                byte[] path = new byte[pathLength];
                in.readFully(path);
                long size = in.readLong();
                long modified = in.readLong();
                if (size < 0) throw new IOException("Manifest is corrupt: negative size");
                byte[] hash = new byte[HASH_LENGTH];
                in.readFully(hash);
                manifest.add(new Entry(new String(path, "UTF-8"), size, modified, hash));
            }
            return manifest;
        }
    }
}
