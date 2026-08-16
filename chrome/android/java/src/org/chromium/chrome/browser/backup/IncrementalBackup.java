// Copyright 2026 The Ultimatum Authors
// Use of this source code is governed by a BSD-style license that can be
// found in the LICENSE file.

package org.chromium.chrome.browser.backup;

import org.chromium.base.Log;
import org.chromium.build.annotations.NullMarked;
import org.chromium.build.annotations.Nullable;

import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.security.GeneralSecurityException;
import java.security.PublicKey;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;

import javax.crypto.Cipher;

/**
 * Snapshots the profile as a manifest plus deduplicated chunks, and puts it back again.
 *
 * <p>The point is the second backup, not the first. A full export of a real profile is 439 MB and
 * pushing that on every close is untenable; 385 MB of it is IndexedDB blobs written once and never
 * touched again, and LevelDB SSTs are immutable by design. Uploading only contents the destination
 * lacks turns a routine snapshot into a few megabytes, so whole-file dedup is enough and sub-file
 * chunking is not needed.
 *
 * <p>Everything here blocks. Never call it on the UI thread.
 */
@NullMarked
public final class IncrementalBackup {
    private static final String TAG = "IncrementalBackup";

    /** How the payload of a manifest object is laid out, before it is encrypted. */
    private static final int PAYLOAD_VERSION = 1;

    private IncrementalBackup() {}

    /** What a snapshot cost, for reporting back. */
    public static class Result {
        public final int files;
        public final long totalBytes;
        public final int uploadedChunks;
        public final long uploadedBytes;
        public final String manifestName;

        Result(
                int files,
                long totalBytes,
                int uploadedChunks,
                long uploadedBytes,
                String manifestName) {
            this.files = files;
            this.totalBytes = totalBytes;
            this.uploadedChunks = uploadedChunks;
            this.uploadedBytes = uploadedBytes;
            this.manifestName = manifestName;
        }
    }

    // ------------------------------------------------------------------ write

    /**
     * Builds a snapshot and uploads what the destination does not already hold.
     *
     * @param nowMillis timestamp for the snapshot name; passed in so the caller decides the clock.
     */
    public static Result export(
            File dataRoot,
            File scratch,
            BackupTarget target,
            BackupCrypto.PasswordKey passwordKey,
            @Nullable PublicKey publicKey,
            Set<String> excludedOrigins,
            long nowMillis,
            BackupProgress progress)
            throws IOException, BackupCrypto.BackupCryptoException {
        final int stages = 5;
        ChunkStore store;
        try {
            store = ChunkStore.fromPasswordKey(passwordKey);
        } catch (GeneralSecurityException e) {
            throw new BackupCrypto.BackupCryptoException("Could not derive the store key.", e);
        }

        progress.stage("Scanning", 0, stages);
        List<File> files = ProfileArchive.listFiles(dataRoot, excludedOrigins);
        if (files.isEmpty()) throw new IOException("Nothing to back up.");
        progress.progress(files.size(), files.size());

        progress.stage("Hashing", 1, stages);
        BackupManifest manifest = new BackupManifest();
        long hashed = 0;
        long totalToHash = 0;
        for (File file : files) totalToHash += file.length();
        for (File file : files) {
            String path = ProfileArchive.pathOf(file, dataRoot);
            try {
                // Read the length once and reuse it. A live profile is being read while the browser
                // may still write to it, so asking twice can give two answers and put a size in the
                // manifest that does not match the bytes that were hashed.
                long size = file.length();
                byte[] hash = ChunkStore.hashOf(file);
                manifest.add(new BackupManifest.Entry(path, size, file.lastModified(), hash));
            } catch (IOException e) {
                // One unreadable file should not cost the whole snapshot; it is left out, and its
                // absence is visible because the manifest simply does not mention it.
                Log.w(TAG, "Skipping unreadable file: %s", path);
            }
            hashed += file.length();
            progress.progress(hashed, totalToHash);
        }

        progress.stage("Checking what is already stored", 2, stages);
        Set<String> present = existingChunkIds(target);

        progress.stage("Uploading", 3, stages);
        File sealed = new File(scratch, "chunk.enc");
        Set<String> uploadedThisRun = new HashSet<>();
        List<BackupManifest.Entry> pending = new ArrayList<>();
        long pendingBytes = 0;
        try {
            for (BackupManifest.Entry entry : manifest.entries()) {
                String id = idFor(store, entry.hash);
                // Two guards, not one: `present` covers earlier snapshots, `uploadedThisRun` covers
                // a file duplicated inside this one. Without the second, identical files would be
                // uploaded once each instead of once in total.
                if (present.contains(id) || !uploadedThisRun.add(id)) continue;
                pending.add(entry);
                pendingBytes += entry.size;
            }

            int uploaded = 0;
            long uploadedBytes = 0;
            for (BackupManifest.Entry entry : pending) {
                File source = ProfileArchive.resolve(dataRoot, entry.path);
                String id = idFor(store, entry.hash);
                try {
                    store.encrypt(source, sealed, entry.hash);
                } catch (GeneralSecurityException e) {
                    throw new BackupCrypto.BackupCryptoException("Could not encrypt a chunk.", e);
                }
                target.upload(id, sealed);
                uploaded++;
                uploadedBytes += entry.size;
                progress.progress(uploadedBytes, pendingBytes);
            }

            progress.stage("Finishing", 4, stages);
            String manifestName = uploadManifest(store, manifest, scratch, target, passwordKey,
                    publicKey, nowMillis);
            Log.i(
                    TAG,
                    "Snapshot %s: %d files, %d chunks uploaded (%d of %d MB)",
                    manifestName,
                    manifest.size(),
                    uploaded,
                    uploadedBytes / (1024 * 1024),
                    manifest.totalBytes() / (1024 * 1024));
            return new Result(
                    manifest.size(), manifest.totalBytes(), uploaded, uploadedBytes, manifestName);
        } finally {
            delete(sealed);
        }
    }

    /**
     * Writes the manifest, sealed the same way a full export is.
     *
     * <p>The store key rides inside the encrypted payload. It has to: a fingerprint restore unwraps
     * the archive with the device key and never sees the password the store key is derived from, so
     * without this copy the manifest would be readable while every chunk it names stayed shut.
     */
    private static String uploadManifest(
            ChunkStore store,
            BackupManifest manifest,
            File scratch,
            BackupTarget target,
            BackupCrypto.PasswordKey passwordKey,
            @Nullable PublicKey publicKey,
            long nowMillis)
            throws IOException, BackupCrypto.BackupCryptoException {
        File payload = new File(scratch, "manifest.plain");
        File sealed = new File(scratch, "manifest.enc");
        try {
            byte[] storeKey = store.storeKey();
            try (DataOutputStream out =
                    new DataOutputStream(
                            new java.io.BufferedOutputStream(new FileOutputStream(payload)))) {
                out.writeInt(PAYLOAD_VERSION);
                out.writeInt(storeKey.length);
                out.write(storeKey);
                manifest.writeTo(out);
            } finally {
                java.util.Arrays.fill(storeKey, (byte) 0);
            }

            try (OutputStream out = new FileOutputStream(sealed)) {
                BackupCrypto.encrypt(payload, out, passwordKey, publicKey);
            }
            String name = manifestName(nowMillis);
            target.upload(name, sealed);
            return name;
        } finally {
            delete(payload);
            delete(sealed);
        }
    }

    // ------------------------------------------------------------------- read

    /** Snapshot names at the destination, newest first. */
    public static List<String> listSnapshots(BackupTarget target) throws IOException {
        List<String> names = new ArrayList<>();
        for (BackupTarget.Entry entry : target.list()) {
            if (entry.name.startsWith(ChunkStore.MANIFEST_PREFIX)) names.add(entry.name);
        }
        // Names embed a zero-padded timestamp, so lexical order is chronological order.
        Collections.sort(names, Collections.reverseOrder());
        return names;
    }

    /**
     * Rebuilds a snapshot into {@code staging}.
     *
     * <p>A chunk the manifest names but the store no longer holds is fatal, not a warning. Half a
     * profile that looks restored is worse than a restore that refused: the browser would come back
     * with a database missing files it believes exist. Retention is what could cause this, by
     * deleting a chunk a live manifest still references, which is why pruning is refcounted.
     *
     * @return number of files written.
     */
    public static int restore(
            BackupTarget target,
            String manifestName,
            File scratch,
            File staging,
            char[] password,
            @Nullable Cipher authorisedCipher,
            BackupProgress progress)
            throws IOException, BackupCrypto.BackupCryptoException {
        final int stages = 2;
        progress.stage("Fetching the index", 0, stages);

        File sealed = new File(scratch, "manifest.enc");
        File payload = new File(scratch, "manifest.plain");
        BackupManifest manifest;
        ChunkStore store;
        try {
            target.download(manifestName, sealed);
            try (java.io.InputStream in = new FileInputStream(sealed)) {
                if (authorisedCipher != null) {
                    BackupCrypto.decryptWithBiometricCipher(in, payload, authorisedCipher);
                } else if (password.length > 0) {
                    BackupCrypto.decryptWithPassword(in, payload, password);
                } else {
                    throw new IOException("No way to decrypt: no password and no device key.");
                }
            }
            try (DataInputStream in =
                    new DataInputStream(
                            new java.io.BufferedInputStream(new FileInputStream(payload)))) {
                int version = in.readInt();
                if (version != PAYLOAD_VERSION) {
                    throw new IOException("Snapshot was written by a newer version of the browser.");
                }
                int keyLength = in.readInt();
                if (keyLength != ChunkStore.STORE_KEY_LENGTH) {
                    throw new IOException("Snapshot index is corrupt: bad store key length.");
                }
                byte[] storeKey = new byte[keyLength];
                in.readFully(storeKey);
                store = ChunkStore.fromStoreKey(storeKey);
                java.util.Arrays.fill(storeKey, (byte) 0);
                manifest = BackupManifest.readFrom(in);
            }
        } finally {
            delete(sealed);
            delete(payload);
        }

        progress.stage("Restoring", 1, stages);
        File chunk = new File(scratch, "chunk.enc");
        long done = 0;
        long total = manifest.totalBytes();
        int written = 0;
        try {
            for (BackupManifest.Entry entry : manifest.entries()) {
                File dest = ProfileArchive.resolve(staging, entry.path);
                File parent = dest.getParentFile();
                if (parent != null) parent.mkdirs();

                String id = idFor(store, entry.hash);
                try {
                    target.download(id, chunk);
                } catch (IOException e) {
                    throw new IOException(
                            "This backup is incomplete: the stored data for "
                                    + entry.path
                                    + " is missing. Refusing to restore half a profile.",
                            e);
                }
                try {
                    store.decrypt(chunk, dest, entry.hash);
                } catch (GeneralSecurityException e) {
                    throw new BackupCrypto.BackupCryptoException(
                            "Could not decrypt the stored data for " + entry.path, e);
                }
                written++;
                done += entry.size;
                progress.progress(done, total);
            }
        } finally {
            delete(chunk);
        }
        return written;
    }

    // ------------------------------------------------------------------ utils

    /** Chunk names already at the destination. */
    private static Set<String> existingChunkIds(BackupTarget target) throws IOException {
        Set<String> present = new HashSet<>();
        for (BackupTarget.Entry entry : target.list()) {
            if (entry.name.startsWith(ChunkStore.CHUNK_PREFIX)) present.add(entry.name);
        }
        return present;
    }

    private static String idFor(ChunkStore store, byte[] hash)
            throws BackupCrypto.BackupCryptoException {
        try {
            return store.idFor(hash);
        } catch (GeneralSecurityException e) {
            throw new BackupCrypto.BackupCryptoException("Could not derive a chunk name.", e);
        }
    }

    /** Zero-padded so the names sort chronologically as plain strings. */
    public static String manifestName(long millis) {
        return String.format(
                Locale.US, "%s%013d", ChunkStore.MANIFEST_PREFIX, millis);
    }

    /** Epoch millis a manifest name encodes, or -1 when it is not one of ours. */
    public static long timestampOf(String manifestName) {
        if (!manifestName.startsWith(ChunkStore.MANIFEST_PREFIX)) return -1;
        try {
            return Long.parseLong(manifestName.substring(ChunkStore.MANIFEST_PREFIX.length()));
        } catch (NumberFormatException e) {
            return -1;
        }
    }

    private static void delete(File file) {
        if (file.exists() && !file.delete()) {
            Log.w(TAG, "Could not remove scratch file %s", file.getName());
        }
    }
}
