// Copyright 2026 The Ultimatum Authors
// Use of this source code is governed by a BSD-style license that can be
// found in the LICENSE file.

package org.chromium.chrome.browser.backup;

import org.chromium.base.Log;
import org.chromium.build.annotations.NullMarked;

import java.io.DataInputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.IOException;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.concurrent.TimeUnit;

/**
 * Keeps the destination from growing without limit.
 *
 * <p>Two rules. One snapshot per day is kept, because a dozen snapshots of an evening's browsing
 * are not a dozen useful restore points; and snapshots older than the retention window are dropped.
 * The most recent snapshot is never dropped whatever its age, so a phone left alone for two months
 * still has something to restore from.
 *
 * <p>Chunks are then collected by reference, not by age. Chunks are shared — that sharing is the
 * whole point of the store — so a chunk written for January's snapshot may be the only copy of a
 * file that has not changed since. Deleting by age would quietly gut every older snapshot that
 * still names it.
 *
 * <p>Everything here blocks. Never call it on the UI thread.
 */
@NullMarked
public final class BackupRetention {
    private static final String TAG = "BackupRetention";

    /** How long snapshots are kept. */
    public static final int DEFAULT_RETENTION_DAYS = 30;

    private BackupRetention() {}

    /** What a prune removed, for logging and for the settings screen. */
    public static class Result {
        public final int snapshotsDeleted;
        public final int chunksDeleted;
        public final int snapshotsKept;

        Result(int snapshotsDeleted, int chunksDeleted, int snapshotsKept) {
            this.snapshotsDeleted = snapshotsDeleted;
            this.chunksDeleted = chunksDeleted;
            this.snapshotsKept = snapshotsKept;
        }
    }

    /**
     * Applies both rules and collects whatever is then unreferenced.
     *
     * @param nowMillis current time, passed in so the caller owns the clock.
     */
    public static Result prune(
            BackupTarget target,
            File scratch,
            BackupCrypto.PasswordKey passwordKey,
            long nowMillis,
            int retentionDays,
            BackupProgress progress)
            throws IOException, BackupCrypto.BackupCryptoException {
        final int stages = 3;
        progress.stage("Reviewing snapshots", 0, stages);

        List<String> snapshots = IncrementalBackup.listSnapshots(target);
        if (snapshots.isEmpty()) return new Result(0, 0, 0);

        List<String> doomed = selectForDeletion(snapshots, nowMillis, retentionDays);
        List<String> survivors = new ArrayList<>(snapshots);
        survivors.removeAll(doomed);

        // Read every survivor before deleting anything. If one cannot be read, stop: the reference
        // set would be incomplete, and collecting against an incomplete set deletes chunks that a
        // snapshot still needs. A store that is merely too large is recoverable; one with holes in
        // it is not.
        progress.stage("Checking what is still referenced", 1, stages);
        Set<String> referenced = new HashSet<>();
        boolean referencesComplete = true;
        int index = 0;
        for (String name : survivors) {
            try {
                referenced.addAll(chunkIdsOf(target, name, scratch, passwordKey));
            } catch (BackupCrypto.BackupCryptoException e) {
                // Written under a different password enrolment, so its chunk names cannot be
                // derived here. Snapshots may still be pruned by age, but nothing may be collected:
                // an incomplete reference set would delete data this snapshot still needs.
                Log.w(TAG, "Cannot read snapshot %s; skipping chunk collection", name, e);
                referencesComplete = false;
            }
            progress.progress(++index, survivors.size());
        }

        progress.stage("Removing what is no longer needed", 2, stages);
        int snapshotsDeleted = 0;
        for (String name : doomed) {
            try {
                target.delete(name);
                snapshotsDeleted++;
            } catch (IOException e) {
                // Leaving a snapshot behind is harmless; its chunks simply stay referenced. Do not
                // let one failure abort the rest.
                Log.w(TAG, "Could not delete snapshot %s", name, e);
            }
        }

        // Held so the dated folders can be tidied afterwards: an empty collection is not reported
        // by a listing, so once its contents are gone there is nothing left to notice it by.
        List<BackupTarget.Entry> listing = referencesComplete ? target.list() : NO_ENTRIES;
        Set<String> gone = new HashSet<>(doomed);

        int chunksDeleted = 0;
        for (BackupTarget.Entry entry : listing) {
            if (!ChunkStore.isChunk(entry.name)) continue;
            // Packs are referenced by their full path, standalone blobs by their bare name; check
            // both, because a store can hold objects of either shape.
            if (referenced.contains(entry.name)
                    || referenced.contains(ChunkStore.baseName(entry.name))) {
                continue;
            }
            try {
                target.delete(entry.name);
                chunksDeleted++;
                gone.add(entry.name);
            } catch (IOException e) {
                Log.w(TAG, "Could not delete chunk %s", entry.name, e);
            }
        }

        int foldersDeleted = emptyFolders(target, listing, gone);

        Log.i(
                TAG,
                "Retention: kept %d snapshots, removed %d snapshots, %d chunks and %d empty folders",
                survivors.size(),
                snapshotsDeleted,
                chunksDeleted,
                foldersDeleted);
        return new Result(snapshotsDeleted, chunksDeleted, survivors.size());
    }

    /**
     * Chooses what to drop: everything past the window, and all but the newest of any day.
     *
     * <p>{@code snapshots} arrives newest first. The newest overall is always kept.
     */
    static List<String> selectForDeletion(
            List<String> snapshots, long nowMillis, int retentionDays) {
        long cutoff = nowMillis - TimeUnit.DAYS.toMillis(retentionDays);
        List<String> doomed = new ArrayList<>();
        Set<Long> daysSeen = new HashSet<>();
        boolean first = true;
        for (String name : snapshots) {
            long stamp = IncrementalBackup.timestampOf(name);
            if (stamp < 0) continue; // Not one of ours; leave it alone.
            if (first) {
                // Always keep the most recent, however old. A phone that has been off for two
                // months should still have something to restore.
                first = false;
                daysSeen.add(TimeUnit.MILLISECONDS.toDays(stamp));
                continue;
            }
            if (stamp < cutoff) {
                doomed.add(name);
                continue;
            }
            if (!daysSeen.add(TimeUnit.MILLISECONDS.toDays(stamp))) doomed.add(name);
        }
        return doomed;
    }

    /**
     * Removes dated folders whose last object has just been deleted.
     *
     * <p>Retention empties a day's folder but nothing removed the folder itself, so a store gained
     * one empty directory per day and never lost one — a year of backups left a year of stubs, and
     * every listing walked all of them. Deleting an object is not enough on its own.
     *
     * <p>Worked out from the listing taken before the deletions, because an empty collection is not
     * reported by a listing: once a folder's contents are gone, nothing names it any more. A folder
     * is removed only when every object seen in it was deleted, so today's folder — which holds the
     * snapshot just written — is never a candidate.
     *
     * @param gone names deleted in this pass, both snapshots and chunks.
     * @return how many folders were removed.
     */
    private static int emptyFolders(
            BackupTarget target, List<BackupTarget.Entry> listing, Set<String> gone) {
        Set<String> folders = new HashSet<>();
        Set<String> stillOccupied = new HashSet<>();
        for (BackupTarget.Entry entry : listing) {
            int slash = entry.name.indexOf('/');
            // An object sitting in the root predates dated folders. It has no folder to tidy.
            if (slash <= 0) continue;
            String folder = entry.name.substring(0, slash);
            folders.add(folder);
            if (!gone.contains(entry.name)) stillOccupied.add(folder);
        }

        int deleted = 0;
        for (String folder : folders) {
            if (stillOccupied.contains(folder)) continue;
            try {
                target.delete(folder);
                deleted++;
            } catch (IOException e) {
                // Not worth failing a prune over. On a store with no real directories — S3 keys
                // only look like paths — there is nothing here to delete in the first place.
                Log.w(TAG, "Could not delete the empty folder %s", folder, e);
            }
        }
        return deleted;
    }

    /** Chunk names one snapshot references. */
    private static Set<String> chunkIdsOf(
            BackupTarget target, String manifestName, File scratch,
            BackupCrypto.PasswordKey passwordKey)
            throws IOException, BackupCrypto.BackupCryptoException {
        File sealed = new File(scratch, "prune.enc");
        File payload = new File(scratch, "prune.plain");
        try {
            target.download(manifestName, sealed);
            try (java.io.InputStream in = new FileInputStream(sealed)) {
                BackupCrypto.decryptWithStoredKey(in, payload, passwordKey);
            }
            try (DataInputStream in =
                    new DataInputStream(
                            new java.io.BufferedInputStream(new FileInputStream(payload)))) {
                in.readInt(); // payload version
                int keyLength = in.readInt();
                byte[] storeKey = new byte[keyLength];
                in.readFully(storeKey);
                ChunkStore store = ChunkStore.fromStoreKey(storeKey);
                java.util.Arrays.fill(storeKey, (byte) 0);
                BackupManifest manifest = BackupManifest.readFrom(in);
                Set<String> objects = new HashSet<>();
                for (BackupManifest.Entry entry : manifest.entries()) {
                    if (entry.isPacked()) {
                        // The object a blob lives in. A pack survives while any one of its blobs is
                        // still wanted — blobs cannot be removed from it individually, so the
                        // alternative would be rewriting packs, which costs more than the space it
                        // reclaims.
                        objects.add(entry.pack);
                        continue;
                    }
                    try {
                        objects.add(store.idFor(entry.hash));
                    } catch (java.security.GeneralSecurityException e) {
                        throw new BackupCrypto.BackupCryptoException(
                                "Could not derive an object name while pruning.", e);
                    }
                }
                return objects;
            }
        } finally {
            delete(sealed);
            delete(payload);
        }
    }

    /** Empty listing, used to skip collection when the reference set is known to be partial. */
    private static final List<BackupTarget.Entry> NO_ENTRIES = new ArrayList<>();

    private static void delete(File file) {
        if (file.exists() && !file.delete()) {
            Log.w(TAG, "Could not remove scratch file %s", file.getName());
        }
    }
}
