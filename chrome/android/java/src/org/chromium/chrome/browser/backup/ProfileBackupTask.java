// Copyright 2026 The Ultimatum Authors
// Use of this source code is governed by a BSD-style license that can be
// found in the LICENSE file.

package org.chromium.chrome.browser.backup;

import android.content.Context;

import org.chromium.base.Log;
import org.chromium.base.PathUtils;
import org.chromium.base.task.PostTask;
import org.chromium.base.task.TaskTraits;
import org.chromium.build.annotations.NullMarked;
import org.chromium.components.background_task_scheduler.NativeBackgroundTask;
import org.chromium.components.background_task_scheduler.TaskParameters;

import java.io.File;
import java.io.IOException;
import java.security.PublicKey;
import java.util.Locale;

/**
 * Writes a backup and uploads it, with the browser closed.
 *
 * <p>Scheduled by {@link BackupScheduler} when the last activity stops. It extends {@link
 * NativeBackgroundTask} so that the browser's own machinery — paths, threading — is up before any
 * of the profile is read.
 *
 * <p>Writes a deduplicated snapshot rather than a whole archive; see {@link IncrementalBackup} for
 * why. The snapshot index is sealed exactly as a manual export is, so it opens the same way: the
 * recovery password on any device, or a fingerprint on this one. What differs is only where the
 * password material came from — see {@link BackupKeyVault}.
 *
 * <p>Every failure is reported by rescheduling or by giving up, never by leaving something partial
 * that would masquerade as a backup.
 */
@NullMarked
public class ProfileBackupTask extends NativeBackgroundTask {
    private static final String TAG = "ProfileBackupTask";

    /**
     * Set when the system withdraws the job — usually because Wi-Fi dropped.
     *
     * <p>Checked between stages rather than inside them: packing and compressing take whole seconds
     * on a large profile and have no cancellation of their own, so a stop can waste the work
     * already done. It cannot waste the upload, which is the expensive part.
     */
    private volatile boolean mStopped;

    /**
     * Whether the stop was one we asked for, rather than the system taking the job away.
     *
     * <p>Only a stop we asked for discards the chunks already uploaded. A system stop — thermal
     * throttling above all, which a backup can trigger by itself — keeps them, because they are
     * content addressed and the next attempt reuses them instead of starting from nothing.
     */
    private volatile boolean mUserCancelled;

    @Override
    protected int onStartTaskBeforeNativeLoaded(
            Context context, TaskParameters taskParameters, TaskFinishedCallback callback) {
        // Compression is native, so there is nothing useful to do before it is up.
        return StartBeforeNativeResult.LOAD_NATIVE;
    }

    @Override
    protected void onStartTaskWithNative(
            Context context, TaskParameters taskParameters, TaskFinishedCallback callback) {
        PostTask.postTask(
                TaskTraits.BEST_EFFORT_MAY_BLOCK,
                () -> {
                    boolean reschedule = run(context);
                    callback.taskFinished(reschedule);
                });
    }

    @Override
    protected boolean onStopTaskBeforeNativeLoaded(Context context, TaskParameters taskParameters) {
        mUserCancelled = BackupScheduler.consumeUserCancelled();
        mStopped = true;
        return !mUserCancelled;
    }

    @Override
    protected boolean onStopTaskWithNative(Context context, TaskParameters taskParameters) {
        mUserCancelled = BackupScheduler.consumeUserCancelled();
        mStopped = true;
        // Reschedule unless the user themselves came back. Retrying then would fight them for the
        // network on the device they are holding, and closing the browser schedules a fresh run
        // anyway. Every other stop — thermal, connectivity, quota — is worth retrying, and the work
        // already uploaded is kept so the retry has less to do.
        return !mUserCancelled;
    }

    /**
     * Does the whole job.
     *
     * @return whether the task should be rescheduled.
     */
    private boolean run(Context context) {
        BackupTarget target = BackupTargets.fromPreferences();
        if (target == null) {
            Log.w(TAG, "No destination configured; dropping the scheduled backup.");
            return false;
        }

        BackupCrypto.PasswordKey key = BackupKeyVault.load();
        if (key == null) {
            // Enrolment has gone since the job was scheduled. Retrying cannot help — only the user
            // re-enrolling can — so do not reschedule.
            Log.w(TAG, "No recovery key available; dropping the scheduled backup.");
            return false;
        }

        File scratch = new File(context.getCacheDir(), "backup_auto");
        deleteRecursively(scratch);
        if (!scratch.mkdirs()) {
            Log.e(TAG, "Could not create the scratch directory.");
            key.clear();
            return true;
        }

        BackupNotification notification = new BackupNotification(context, "Backing up profile");
        try {
            // Best effort. Without a device key the snapshot is still fully restorable with the
            // password; it just cannot be unlocked here by fingerprint.
            PublicKey publicKey = null;
            try {
                BackupCrypto.ensureKeyPair();
                publicKey = BackupCrypto.getPublicKey();
            } catch (Exception e) {
                Log.w(TAG, "No device key; password-only backup", e);
            }

            if (mStopped) return true;

            IncrementalBackup.Result result =
                    IncrementalBackup.export(
                            dataRoot(),
                            scratch,
                            target,
                            key,
                            publicKey,
                            BackupPrefs.excludedOrigins(),
                            System.currentTimeMillis(),
                            notification,
                            new IncrementalBackup.Abort() {
                                @Override
                                public boolean isAborted() {
                                    return mStopped;
                                }

                                @Override
                                public boolean shouldDiscardUploads() {
                                    return mUserCancelled;
                                }
                            });

            // Prune after the upload, never before. Pruning first would spend the network budget
            // deleting things and then possibly fail to write the snapshot that justified it,
            // leaving fewer restore points than we started with.
            if (!mStopped) {
                try {
                    BackupRetention.prune(
                            target,
                            scratch,
                            key,
                            System.currentTimeMillis(),
                            BackupRetention.DEFAULT_RETENTION_DAYS,
                            notification);
                } catch (IOException | BackupCrypto.BackupCryptoException e) {
                    // The backup is already safely stored; failing to tidy up is not worth
                    // reporting as a failed backup or retrying the whole job for.
                    Log.w(TAG, "Snapshot stored but pruning failed", e);
                }
            }

            String summary =
                    String.format(
                            Locale.US,
                            "%d files, %d MB uploaded",
                            result.files,
                            result.uploadedBytes / (1024 * 1024));
            Log.i(
                    TAG,
                    "Backed up %d files to %s; %d chunks (%d MB) were new",
                    result.files,
                    target.displayName(),
                    result.uploadedChunks,
                    result.uploadedBytes / (1024 * 1024));
            notification.finish(summary);
            return false;
        } catch (IncrementalBackup.AbortedException e) {
            // Stopped on request, and it tidied up after itself. Not a failure, so no notice is
            // left behind and nothing is rescheduled here.
            Log.i(TAG, "Backup stopped: %s", e.getMessage());
            notification.dismiss();
            return false;
        } catch (IOException e) {
            // Network or server trouble: worth another attempt under the same constraints.
            Log.w(TAG, "Backup upload failed; will retry", e);
            notification.dismiss();
            return true;
        } catch (BackupCrypto.BackupCryptoException e) {
            // Retrying would fail identically.
            Log.e(TAG, "Backup could not be encrypted", e);
            notification.finish("Backup failed: " + e.getMessage());
            return false;
        } catch (RuntimeException e) {
            Log.e(TAG, "Backup failed", e);
            notification.finish("Backup failed");
            return false;
        } finally {
            key.clear();
            deleteRecursively(scratch);
        }
    }

    /**
     * The profile spans several siblings of the Chrome data directory, so operate on the parent —
     * the same root a manual export uses.
     */
    private static File dataRoot() {
        return new File(PathUtils.getDataDirectory()).getParentFile();
    }

    private static void deleteRecursively(File target) {
        if (!target.exists()) return;
        File[] children = target.listFiles();
        if (children != null) {
            for (File child : children) deleteRecursively(child);
        }
        if (!target.delete()) Log.w(TAG, "Could not delete %s", target);
    }
}
