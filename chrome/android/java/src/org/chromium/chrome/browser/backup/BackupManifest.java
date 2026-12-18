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

    /**
     * Version 2 records where each blob lives: which pack object, at what offset.
     *
     * <p>Version 1 entries had no such field because every blob was its own object. Those are still
     * read — an empty pack name means "this blob is an object of its own" — so snapshots written
     * before packing existed still restore.
     */
    private static final int FORMAT_VERSION = 2;

    private static final int MIN_SUPPORTED_VERSION = 1;

    /** SHA-256. */
    public static final int HASH_LENGTH = 32;

    /** Guards against a corrupt length being turned into an enormous allocation. */
    private static final int MAX_PATH_LENGTH = 4096;

    private static final int MAX_ENTRIES = 5_000_000;

    /** One file in a snapshot. */
    public static class Entry {
        public final String path;
        public long size;
        public final long modifiedMillis;
        public final byte[] hash;

        /**
         * Object holding this blob's ciphertext, or empty when the blob is its own object.
         *
         * <p>Recorded per entry rather than derived, because it is the only way a later backup can
         * know what is already stored without listing — and once blobs are bundled, a listing no
         * longer names them.
         */
        public String pack = "";

        /** Byte range of this blob's ciphertext within {@link #pack}. */
        public long offset;

        public long length;

        public Entry(String path, long size, long modifiedMillis, byte[] hash) {
            this.path = path;
            this.size = size;
            this.modifiedMillis = modifiedMillis;
            this.hash = hash;
        }

        /**
         * Re-points this entry at the bytes that were actually stored.
         *
         * <p>Used when a file changed between being hashed and being read for upload. The manifest
         * has to describe what the store holds, not what the file said earlier: a restore checks
         * each blob's content against the hash recorded here and refuses the whole snapshot on a
         * mismatch.
         */
        public void adopt(byte[] storedHash, long storedSize) {
            if (storedHash.length != HASH_LENGTH) {
                throw new IllegalArgumentException("Hash must be " + HASH_LENGTH + " bytes");
            }
            System.arraycopy(storedHash, 0, hash, 0, HASH_LENGTH);
            size = storedSize;
        }

        /** Where the ciphertext lives, for reuse by a later snapshot. */
        public void locate(String pack, long offset, long length) {
            this.pack = pack;
            this.offset = offset;
            this.length = length;
        }

        public boolean isPacked() {
            return !pack.isEmpty();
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
                byte[] pack = entry.pack.getBytes("UTF-8");
                out.writeInt(pack.length);
                out.write(pack);
                out.writeLong(entry.offset);
                out.writeLong(entry.length);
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
            if (version < MIN_SUPPORTED_VERSION || version > FORMAT_VERSION) {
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
                Entry entry = new Entry(new String(path, "UTF-8"), size, modified, hash);
                if (version >= 2) {
                    int packLength = in.readInt();
                    if (packLength < 0 || packLength > MAX_PATH_LENGTH) {
                        throw new IOException("Manifest is corrupt: bad pack name length");
                    }
                    byte[] pack = new byte[packLength];
                    in.readFully(pack);
                    entry.locate(new String(pack, "UTF-8"), in.readLong(), in.readLong());
                }
                manifest.add(entry);
            }
            return manifest;
        }
    }
}
