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
import java.util.Map;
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

    /**
     * What one upload costs before a single byte of content moves, expressed in bytes.
     *
     * <p>Progress used to be weighted purely by bytes, which made the bar sit at zero through
     * dozens of small files and then leap when one large one landed. That is not a display quirk:
     * measured against a real Nextcloud, a run moved 60 MB in 246 objects at roughly 350 KB/s and
     * ~700 ms per object. For anything under a few hundred kilobytes the request overhead is the
     * entire cost, so time tracks the number of objects, not their size.
     *
     * <p>Weighting each chunk as {@code size + this} models both ends: small files advance the bar
     * by a visible, even amount, while a nine-megabyte table still takes proportionally longer.
     * 250 KB is what 700 ms buys at the measured rate.
     */
    private static final long PER_OBJECT_COST_BYTES = 250 * 1024;

    /**
     * How many uploads run at once.
     *
     * <p>Four rather than more: the point is to overlap time the server spends thinking, not to
     * saturate somebody's own machine, and a phone doing this on battery has thermal limits of its
     * own — a backup is quite capable of throttling itself.
     */
    private static final int UPLOAD_CONCURRENCY = 4;

    private IncrementalBackup() {}

    /** Asked between chunks so a run can be stopped promptly when the user returns. */
    public interface Abort {
        boolean isAborted();

        /**
         * Whether the chunks already uploaded should be removed on the way out.
         *
         * <p>True only when the user came back and the run is standing aside for them, where
         * leaving debris would be rude. False when the system took the job away — thermal
         * throttling most often, which a backup is quite capable of causing — because the work is
         * still wanted and discarding it would make the retry start from nothing, heat the phone
         * again, and be stopped again. Kept chunks are inert: nothing references them until a
         * manifest does, and the next run reuses them.
         */
        default boolean shouldDiscardUploads() {
            return true;
        }

        /** Never aborts. */
        Abort NEVER = () -> false;
    }

    /**
     * Written last, once a snapshot is complete, and removed before a run begins.
     *
     * <p>Its presence is the only reliable way to know the store has no half-uploaded chunks. A
     * flag inside a manifest cannot say this: a later run that dies partway leaves debris but
     * writes no manifest, so the newest manifest would still be claiming the store is clean while
     * it no longer is. A marker that is cleared at the start and restored at the end tracks the run
     * itself rather than the snapshot.
     */
    static final String CLEAN_MARKER = "clean";

    /** Thrown when a run was stopped on request. Distinct so callers do not treat it as failure. */
    public static class AbortedException extends Exception {
        AbortedException(String message) {
            super(message);
        }
    }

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
            BackupProgress progress,
            Abort abort)
            throws IOException, BackupCrypto.BackupCryptoException, AbortedException {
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
        int scanned = 0;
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
            scanned++;
            progress.progress(
                    hashed, totalToHash, String.format(Locale.US, "%d of %d", scanned, files.size()));
        }

        progress.stage("Checking what is already stored", 2, stages);
        // Today's folder, created before anything is written: the address is the user's storage
        // root, so neither it nor the dated folder inside it may exist yet, and a WebDAV PUT or
        // SFTP write into a missing directory fails rather than creating one.
        String day = ChunkStore.dayFolder(nowMillis);
        target.ensureFolder(day);

        // Where every already-stored blob lives, taken from the newest snapshot rather than from a
        // directory listing. Once blobs are bundled into packs the listing no longer names them, so
        // the manifest is the only thing that knows. It is also the safer source: manifests are
        // written only after a run succeeds, so a half-uploaded pack from a failed run is named by
        // nothing and can never be mistaken for stored data.
        Map<String, BackupManifest.Entry> known =
                previousLocations(target, scratch, passwordKey);

        List<BackupManifest.Entry> pending = new ArrayList<>();
        long pendingBytes = 0;
        // Split so the per-object overhead below can be charged per object rather than per file.
        long packedBytes = 0;
        int standaloneCount = 0;
        for (BackupManifest.Entry entry : manifest.entries()) {
            BackupManifest.Entry prior = known.get(hex(entry.hash));
            if (prior != null && prior.isPacked()) {
                entry.locate(prior.pack, prior.offset, prior.length);
                continue;
            }
            pending.add(entry);
            pendingBytes += entry.size;
            if (entry.size >= STANDALONE_THRESHOLD_BYTES) {
                standaloneCount++;
            } else {
                packedBytes += entry.size;
            }
        }

        progress.stage("Uploading", 3, stages);
        // The fixed cost of writing an object — request, round trip, overhead — is charged once per
        // object. Charging it per file, as this did before blobs were bundled, inflates the total
        // by the packing ratio and nothing else changes to match: the upload side credits it once
        // per object, so the bar cannot fill. Measured on a 1388-file profile that packs into four
        // objects, the denominator came out at 380 MB for 23 MB of data and the bar stopped at 13%.
        long estimatedObjects =
                standaloneCount + (packedBytes + PACK_TARGET_BYTES - 1) / PACK_TARGET_BYTES;
        final long totalToUpload = pendingBytes + estimatedObjects * PER_OBJECT_COST_BYTES;
        final java.util.concurrent.atomic.AtomicLong doneWeight =
                new java.util.concurrent.atomic.AtomicLong();
        final java.util.concurrent.atomic.AtomicInteger finished =
                new java.util.concurrent.atomic.AtomicInteger();
        final List<String> written = java.util.Collections.synchronizedList(new ArrayList<>());
        final Set<String> vanished = java.util.Collections.synchronizedSet(new HashSet<String>());
        final java.util.concurrent.atomic.AtomicReference<Exception> failure =
                new java.util.concurrent.atomic.AtomicReference<>();
        final int totalItems = pending.size();

        java.util.concurrent.ExecutorService pool =
                java.util.concurrent.Executors.newFixedThreadPool(UPLOAD_CONCURRENCY);
        // One scratch file per worker, claimed for the duration of an upload. Two threads sharing
        // one would write over each other and send whichever half won the race.
        final java.util.concurrent.BlockingQueue<Integer> slots =
                new java.util.concurrent.ArrayBlockingQueue<>(UPLOAD_CONCURRENCY);
        for (int k = 0; k < UPLOAD_CONCURRENCY; k++) slots.add(k);

        File blob = new File(scratch, "blob.enc");
        // Where this run has already put each content, so two files holding the same bytes are
        // stored once. Dedup against the previous snapshot cannot cover this: a duplicate that is
        // new to the store has no prior location, and before packing the two simply collided on the
        // same content-addressed object name and cost nothing. Bundled into packs they no longer
        // collide, so without this a profile stores its duplicates twice — measured at 179 of 417
        // files on a real profile, which is not a rounding error.
        Map<String, BackupManifest.Entry> placed = new java.util.HashMap<>();
        // Plaintext actually staged for upload. Not simply the sum over `pending`: a file that
        // deduplicated against a twin in this same run, or vanished before it could be read, is
        // pending but sends nothing.
        long stagedBytes = 0;
        Pack pack = null;
        try {
            for (BackupManifest.Entry entry : pending) {
                if (abort.isAborted() || failure.get() != null) break;
                BackupManifest.Entry twin = placed.get(hex(entry.hash));
                if (twin != null) {
                    // The twin's offset was fixed when it was appended, so this is valid whether or
                    // not its object has finished uploading.
                    entry.locate(twin.pack, twin.offset, twin.length);
                    // Its bytes only; a twin rides in an object that is already being paid for.
                    long at = doneWeight.addAndGet(entry.size);
                    progress.progress(
                            at,
                            totalToUpload,
                            String.format(Locale.US, "%d of %d files",
                                    finished.incrementAndGet(), totalItems));
                    continue;
                }
                File source = ProfileArchive.resolve(dataRoot, entry.path);
                byte[] stored;
                try {
                    stored = store.encrypt(source, blob, entry.hash);
                } catch (java.io.FileNotFoundException e) {
                    // Gone since it was hashed; a live profile rotates its own files. Drop it
                    // rather than fail the backup, and keep it out of the manifest.
                    Log.i(TAG, "File vanished mid-backup, omitting: %s", entry.path);
                    vanished.add(entry.path);
                    continue;
                } catch (GeneralSecurityException e) {
                    throw new BackupCrypto.BackupCryptoException("Could not encrypt a blob.", e);
                }

                // A file can change between the hashing pass and this one — LevelDB compacts and
                // SQLite checkpoints while the profile is live, and a background backup runs with
                // the browser process started. Storing those bytes under the earlier hash produces
                // a snapshot that restores no further than this file: decryption succeeds, because
                // both sides derive the key from the recorded hash, and then the content check
                // rejects it. Caught here it is still fixable; caught at restore it is not.
                if (!java.security.MessageDigest.isEqual(stored, entry.hash)) {
                    Log.i(TAG, "File changed while being backed up, re-reading: %s", entry.path);
                    entry.adopt(stored, source.length());
                    try {
                        byte[] again = store.encrypt(source, blob, entry.hash);
                        if (!java.security.MessageDigest.isEqual(again, entry.hash)) {
                            // Being written to to right now. One honest omission beats a snapshot
                            // that refuses to restore.
                            Log.w(TAG, "File will not settle, omitting: %s", entry.path);
                            vanished.add(entry.path);
                            continue;
                        }
                    } catch (java.io.FileNotFoundException e) {
                        vanished.add(entry.path);
                        continue;
                    } catch (GeneralSecurityException e) {
                        throw new BackupCrypto.BackupCryptoException(
                                "Could not encrypt a blob.", e);
                    }
                }
                long blobLength = blob.length();

                // Keeps the bar moving through hashing-and-packing stretches where nothing is
                // finishing an upload. The count itself belongs to the uploads; see submit().
                progress.progress(
                        doneWeight.get(),
                        totalToUpload,
                        String.format(Locale.US, "%d of %d files", finished.get(), totalItems));

                // Big blobs go alone. They are already one request each, and bundling them would
                // tie a pack's lifetime to a file that may outlive or predecease everything beside
                // it — the whole pack then has to be kept for the sake of one member.
                if (blobLength >= STANDALONE_THRESHOLD_BYTES) {
                    String name = day + "/" + idFor(store, entry.hash);
                    entry.locate(name, 0, blobLength);
                    placed.put(hex(entry.hash), entry);
                    stagedBytes += entry.size;
                    submit(pool, slots, scratch, blob, blobLength, name, target, written, failure,
                            doneWeight, finished, progress, totalToUpload, totalItems, entry.size,
                            1);
                    continue;
                }

                if (pack == null) pack = new Pack(scratch, day);
                long offset = pack.append(blob);
                entry.locate(pack.name, offset, blobLength);
                placed.put(hex(entry.hash), entry);
                stagedBytes += entry.size;
                if (pack.length() >= PACK_TARGET_BYTES) {
                    pack.close();
                    submit(pool, slots, scratch, pack.file, pack.length(), pack.name, target,
                            written, failure, doneWeight, finished, progress, totalToUpload,
                            totalItems, pack.plaintextBytes, pack.blobs);
                    pack = null;
                }
            }
            if (pack != null && !abort.isAborted() && failure.get() == null) {
                pack.close();
                submit(pool, slots, scratch, pack.file, pack.length(), pack.name, target, written,
                        failure, doneWeight, finished, progress, totalToUpload, totalItems,
                        pack.plaintextBytes, pack.blobs);
                pack = null;
            }
            pool.shutdown();
            pool.awaitTermination(6, java.util.concurrent.TimeUnit.HOURS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IOException("Interrupted while uploading", e);
        } finally {
            pool.shutdownNow();
            delete(blob);
        }

        Exception failed = failure.get();
        if (failed != null) {
            if (failed instanceof IOException) throw (IOException) failed;
            throw new BackupCrypto.BackupCryptoException("Could not upload.", failed);
        }
        if (abort.isAborted()) {
            if (abort.shouldDiscardUploads()) {
                discard(target, written);
                throw new AbortedException(
                        "Backup stopped; " + written.size() + " partial object(s) removed.");
            }
            throw new AbortedException("Backup interrupted; " + written.size()
                    + " uploaded object(s) kept for the next attempt.");
        }

        int uploaded = written.size();
        long uploadedBytes = stagedBytes;

        // Written after the uploads, so anything that disappeared along the way is simply not in
        // the snapshot. A manifest naming a blob that was never stored would fail a restore loudly,
        // which is worse than a snapshot honestly missing a log file.
        if (!vanished.isEmpty()) {
            Log.i(TAG, "%d file(s) vanished during the backup and were omitted", vanished.size());
            manifest.entries().removeIf(entry -> vanished.contains(entry.path));
        }

        progress.stage("Finishing", 4, stages);
        String manifestName =
                uploadManifest(store, manifest, scratch, target, passwordKey, publicKey, nowMillis,
                        day);
        writeCleanMarker(target, scratch);
        Log.i(
                TAG,
                "Snapshot %s: %d files, %d object(s) uploaded (%d of %d MB)",
                manifestName,
                manifest.size(),
                uploaded,
                uploadedBytes / (1024 * 1024),
                manifest.totalBytes() / (1024 * 1024));
        return new Result(
                manifest.size(), manifest.totalBytes(), uploaded, uploadedBytes, manifestName);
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
            long nowMillis,
            String day)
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
            String name = day + "/" + manifestName(nowMillis);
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
            if (ChunkStore.isManifest(entry.name)) names.add(entry.name);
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
        // Grouped by the object each blob sits in, so a pack holding fifty files is fetched once
        // rather than fifty times. Order within a pack does not matter; the manifest carries each
        // blob's offset.
        java.util.LinkedHashMap<String, List<BackupManifest.Entry>> byObject =
                new java.util.LinkedHashMap<>();
        List<BackupManifest.Entry> legacy = new ArrayList<>();
        for (BackupManifest.Entry entry : manifest.entries()) {
            if (entry.isPacked()) {
                byObject.computeIfAbsent(entry.pack, k -> new ArrayList<>()).add(entry);
            } else {
                // Written before packing existed: the blob is its own object, named after its
                // content. Still restorable, which is the point of keeping the old shape readable.
                legacy.add(entry);
            }
        }

        File object = new File(scratch, "object.bin");
        File blob = new File(scratch, "blob.enc");
        long done = 0;
        long total = manifest.totalBytes();
        int written = 0;
        try {
            for (Map.Entry<String, List<BackupManifest.Entry>> group : byObject.entrySet()) {
                try {
                    target.download(group.getKey(), object);
                } catch (IOException e) {
                    throw new IOException(
                            "This backup is incomplete: " + group.getKey()
                                    + " is missing from the destination. Refusing to restore half a"
                                    + " profile.",
                            e);
                }
                for (BackupManifest.Entry entry : group.getValue()) {
                    extract(object, entry.offset, entry.length, blob);
                    writeBlob(store, blob, staging, entry);
                    written++;
                    done += entry.size;
                    progress.progress(done, total);
                }
            }

            Map<String, BackupTarget.Entry> located =
                    legacy.isEmpty() ? java.util.Collections.emptyMap() : existingChunks(target);
            for (BackupManifest.Entry entry : legacy) {
                BackupTarget.Entry stored = located.get(idFor(store, entry.hash));
                if (stored == null) {
                    throw new IOException(
                            "This backup is incomplete: the stored data for " + entry.path
                                    + " is not at the destination. Refusing to restore half a"
                                    + " profile.");
                }
                target.download(stored.name, blob);
                writeBlob(store, blob, staging, entry);
                written++;
                done += entry.size;
                progress.progress(done, total);
            }
        } finally {
            delete(object);
            delete(blob);
        }
        return written;
    }

    // ------------------------------------------------------------------ utils

    /**
     * Every chunk at the destination, as bare id to the path it lives at.
     *
     * <p>The path matters because chunks are spread across dated folders and shared between them:
     * a chunk written weeks ago is still the one a snapshot taken today refers to.
     */
    static Map<String, BackupTarget.Entry> existingChunks(BackupTarget target) throws IOException {
        Map<String, BackupTarget.Entry> present = new java.util.HashMap<>();
        for (BackupTarget.Entry entry : target.list()) {
            if (!ChunkStore.isChunk(entry.name)) continue;
            present.put(ChunkStore.baseName(entry.name), entry);
        }
        return present;
    }

    /**
     * Whether a stored object is the whole chunk rather than a cut-off upload.
     *
     * <p>Size only. Reading every chunk back would cost as much as uploading it again, and a
     * truncated PUT is the failure this needs to catch. A target that does not report sizes says
     * zero and is given the benefit of the doubt.
     */
    private static boolean isWholeChunk(BackupTarget.Entry stored, long plaintextSize) {
        if (stored.bytes <= 0) return true;
        return stored.bytes == plaintextSize + ChunkStore.CIPHERTEXT_OVERHEAD;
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
        String name = ChunkStore.baseName(manifestName);
        if (!name.startsWith(ChunkStore.MANIFEST_PREFIX)) return -1;
        try {
            return Long.parseLong(name.substring(ChunkStore.MANIFEST_PREFIX.length()));
        } catch (NumberFormatException e) {
            return -1;
        }
    }

    /** True when the last run finished, so nothing at the destination is half-written. */
    public static boolean isStoreClean(BackupTarget target) throws IOException {
        for (BackupTarget.Entry entry : target.list()) {
            if (CLEAN_MARKER.equals(entry.name)) return true;
        }
        return false;
    }

    /** Marks the store complete. Content is irrelevant; only its presence means anything. */
    private static void writeCleanMarker(BackupTarget target, File scratch) throws IOException {
        File marker = new File(scratch, "clean");
        try (FileOutputStream out = new FileOutputStream(marker)) {
            out.write("ok".getBytes("UTF-8"));
        }
        try {
            target.upload(CLEAN_MARKER, marker);
        } finally {
            delete(marker);
        }
    }

    /** Copies {@code length} bytes at {@code offset} out of a pack into its own file. */
    private static void extract(File pack, long offset, long length, File dest) throws IOException {
        try (java.io.RandomAccessFile in = new java.io.RandomAccessFile(pack, "r");
                java.io.OutputStream out = new FileOutputStream(dest)) {
            in.seek(offset);
            byte[] buffer = new byte[64 * 1024];
            long remaining = length;
            while (remaining > 0) {
                int read = in.read(buffer, 0, (int) Math.min(buffer.length, remaining));
                if (read == -1) throw new IOException("Pack ended early: " + pack.getName());
                out.write(buffer, 0, read);
                remaining -= read;
            }
        }
    }

    /** Decrypts one blob into its place in the staged profile. */
    private static void writeBlob(
            ChunkStore store, File blob, File staging, BackupManifest.Entry entry)
            throws IOException, BackupCrypto.BackupCryptoException {
        File dest = ProfileArchive.resolve(staging, entry.path);
        File parent = dest.getParentFile();
        if (parent != null) parent.mkdirs();
        try {
            store.decrypt(blob, dest, entry.hash);
        } catch (GeneralSecurityException e) {
            throw new BackupCrypto.BackupCryptoException(
                    "Could not decrypt the stored data for " + entry.path, e);
        } catch (IOException e) {
            // Name what failed and where it sits. Without this the content check reports only that
            // some chunk did not match, which says nothing about whether the store is at fault or
            // the manifest describes bytes that were never written.
            throw new IOException(
                    e.getMessage()
                            + " [" + entry.path + " in " + (entry.isPacked() ? entry.pack : "its"
                            + " own object") + " at " + entry.offset + "+" + entry.length + "]",
                    e);
        }
    }

    /** Target size for a pack. Big enough to amortise a request, small enough to lose little. */
    private static final long PACK_TARGET_BYTES = 8L * 1024 * 1024;

    /** Blobs at least this large are stored on their own rather than bundled. */
    private static final long STANDALONE_THRESHOLD_BYTES = 1024 * 1024;

    /**
     * A pack under construction: encrypted blobs appended back to back into one object.
     *
     * <p>Each blob keeps its own key and GCM tag, so a pack is a container rather than a crypto
     * unit — one blob can be read out of it without touching the rest, and a corrupt neighbour
     * cannot spoil it.
     */
    private static final class Pack {
        final File file;
        final String name;
        long plaintextBytes;

        /** How many files ride in this object, for the progress count. */
        int blobs;

        private final java.io.OutputStream mOut;
        private long mLength;

        Pack(File scratch, String day) throws IOException {
            // Named for when it was made plus a counter: pack contents depend on what happened to
            // be new in this run, so there is nothing stable to address them by.
            name = day + "/" + ChunkStore.PACK_PREFIX + java.util.UUID.randomUUID().toString()
                    .replace("-", "").substring(0, 24);
            file = new File(scratch, "pack-" + Math.abs(name.hashCode()) + ".bin");
            mOut = new java.io.BufferedOutputStream(new FileOutputStream(file));
        }

        /** Appends one encrypted blob, returning the offset it starts at. */
        long append(File blob) throws IOException {
            long offset = mLength;
            byte[] buffer = new byte[64 * 1024];
            try (java.io.InputStream in = new java.io.FileInputStream(blob)) {
                int read;
                while ((read = in.read(buffer)) != -1) {
                    mOut.write(buffer, 0, read);
                    mLength += read;
                }
            }
            plaintextBytes += blob.length();
            blobs++;
            return offset;
        }

        long length() {
            return mLength;
        }

        void close() throws IOException {
            mOut.close();
        }
    }

    /** Uploads one finished object on the pool, borrowing a scratch slot for the duration. */
    private static void submit(
            java.util.concurrent.ExecutorService pool,
            java.util.concurrent.BlockingQueue<Integer> slots,
            File scratch,
            File source,
            long length,
            String name,
            BackupTarget target,
            List<String> written,
            java.util.concurrent.atomic.AtomicReference<Exception> failure,
            java.util.concurrent.atomic.AtomicLong doneWeight,
            java.util.concurrent.atomic.AtomicInteger finished,
            BackupProgress progress,
            long totalToUpload,
            int totalItems,
            long weight,
            int fileCount)
            throws IOException, InterruptedException {
        // Hand the file to a worker under a name of its own, so the builder can start on the next
        // pack immediately without overwriting what is still being sent.
        int slot = slots.take();
        File handoff = new File(scratch, "send-" + slot + ".bin");
        delete(handoff);
        if (!source.renameTo(handoff)) {
            slots.put(slot);
            throw new IOException("Could not stage " + name + " for upload");
        }
        pool.execute(
                () -> {
                    try {
                        // The count is in files, not objects — one pack carries dozens, and a
                        // per-object tick would crawl to fourteen and read as stuck. It is credited
                        // here rather than where the blobs were prepared, because preparing is local
                        // and fast: a builder-owned counter races to the total in seconds and then
                        // sits there for the rest of the run, which reads as stuck just as badly.
                        long at = doneWeight.addAndGet(PER_OBJECT_COST_BYTES);
                        progress.progress(at, totalToUpload,
                                String.format(Locale.US, "%d of %d files", finished.get(),
                                        totalItems));
                        target.upload(name, handoff);
                        written.add(name);
                        at = doneWeight.addAndGet(weight);
                        progress.progress(at, totalToUpload,
                                String.format(Locale.US, "%d of %d files",
                                        finished.addAndGet(fileCount), totalItems));
                    } catch (Exception e) {
                        failure.compareAndSet(null, e);
                    } finally {
                        delete(handoff);
                        slots.add(slot);
                    }
                });
    }

    /**
     * Where the newest snapshot put every blob, keyed by content hash.
     *
     * <p>One small download instead of listing the destination. It also decides what dedup can
     * trust: only blobs a completed snapshot vouches for, never an object that merely exists.
     */
    private static Map<String, BackupManifest.Entry> previousLocations(
            BackupTarget target, File scratch, BackupCrypto.PasswordKey passwordKey) {
        Map<String, BackupManifest.Entry> known = new java.util.HashMap<>();
        File sealed = new File(scratch, "prev.enc");
        File payload = new File(scratch, "prev.plain");
        try {
            List<String> snapshots = listSnapshots(target);
            if (snapshots.isEmpty()) return known;
            target.download(snapshots.get(0), sealed);
            try (java.io.InputStream in = new java.io.FileInputStream(sealed)) {
                BackupCrypto.decryptWithStoredKey(in, payload, passwordKey);
            }
            try (DataInputStream in = new DataInputStream(
                    new java.io.BufferedInputStream(new java.io.FileInputStream(payload)))) {
                in.readInt();
                int keyLength = in.readInt();
                in.readFully(new byte[keyLength]);
                for (BackupManifest.Entry entry : BackupManifest.readFrom(in).entries()) {
                    if (entry.isPacked()) known.put(hex(entry.hash), entry);
                }
            }
            Log.i(TAG, "Reusing %d blob location(s) from %s", known.size(), snapshots.get(0));
        } catch (IOException | BackupCrypto.BackupCryptoException e) {
            // No usable previous snapshot: everything is uploaded afresh. Slower, never wrong.
            Log.i(TAG, "No previous snapshot to reuse (%s)", e.getMessage());
            known.clear();
        } finally {
            delete(sealed);
            delete(payload);
        }
        return known;
    }

    private static String hex(byte[] bytes) {
        StringBuilder out = new StringBuilder(bytes.length * 2);
        for (byte b : bytes) {
            out.append(Character.forDigit((b >> 4) & 0xF, 16));
            out.append(Character.forDigit(b & 0xF, 16));
        }
        return out.toString();
    }

    /** Removes chunks an interrupted run had uploaded. Best effort; retention catches the rest. */
    private static void discard(BackupTarget target, List<String> ids) {
        for (String id : ids) {
            try {
                target.delete(id);
            } catch (IOException e) {
                Log.w(TAG, "Could not remove partial chunk %s", id, e);
            }
        }
    }

    private static void delete(File file) {
        if (file.exists() && !file.delete()) {
            Log.w(TAG, "Could not remove scratch file %s", file.getName());
        }
    }
}
