// Copyright 2026 The Ultimatum Authors
// Use of this source code is governed by a BSD-style license that can be
// found in the LICENSE file.

package org.chromium.chrome.browser.backup;

import android.content.Context;
import android.os.Build;
import android.os.PowerManager;

import org.chromium.base.ApplicationStatus;
import org.chromium.base.ContextUtils;
import org.chromium.base.Log;
import org.chromium.build.annotations.NullMarked;
import org.chromium.components.background_task_scheduler.BackgroundTaskSchedulerFactory;
import org.chromium.components.background_task_scheduler.TaskIds;
import org.chromium.components.background_task_scheduler.TaskInfo;

import java.util.concurrent.TimeUnit;

/**
 * Asks the system to upload a backup once the browser has been closed.
 *
 * <p>Scheduled through {@link org.chromium.components.background_task_scheduler.TaskInfo} rather
 * than run in {@code onDestroy}: the browser process is killed too readily for teardown work to be
 * reliable, and a backup that only sometimes happens is worse than none, because it is trusted
 * anyway. Handing the work to the job scheduler also means the constraints — network type, battery
 * — are enforced by the system instead of guessed at here.
 *
 * <p>The window opens immediately when the session ends and closes hours later; within it the
 * system picks the moment. Returning to the browser cancels a run in flight — see {@link
 * #onForegroundSessionStart()}.
 */
@NullMarked
public final class BackupScheduler {
    private static final String TAG = "BackupScheduler";

    /**
     * No grace period: the backup starts as soon as the browser is closed.
     *
     * <p>A delay used to guard against someone flicking away and straight back starting a large
     * upload. That is now handled properly instead — returning to the browser cancels the run and
     * removes what it had uploaded — so waiting only made backups less likely to happen at all.
     */
    private static final long WINDOW_START_MS = 0;

    /** Deadline. Long, because the default constraint is Wi-Fi and that may take a while. */
    private static final long WINDOW_END_MS = TimeUnit.HOURS.toMillis(12);

    private BackupScheduler() {}

    /**
     * Called when the last browser activity stops.
     *
     * <p>Cheap and silent when the feature is off, which is the usual case: it reads a couple of
     * preferences and returns.
     */
    public static void onForegroundSessionEnd() {
        if (!BackupPrefs.bool(BackupPrefs.ON_CLOSE)) {
            return;
        }
        // Check the type before building anything. This runs on the UI thread as the last activity
        // stops, and constructing an SFTP target pulls in JSch — no work worth doing here to
        // discover the destination is "none".
        if (BackupPrefs.TYPE_NONE.equals(
                BackupPrefs.string(BackupPrefs.TARGET_TYPE, BackupPrefs.TYPE_NONE))) {
            return;
        }
        if (BackupTargets.fromPreferences() == null) {
            Log.w(TAG, "Backup on close is on but no destination is configured.");
            return;
        }
        if (!BackupKeyVault.isEnrolled()) {
            // Without stored key material the job could only write a device-bound archive, which
            // would be worthless if the phone were lost. Refuse rather than upload something that
            // looks like a backup and is not.
            Log.w(TAG, "Backup on close is on but no recovery key is enrolled.");
            return;
        }
        schedule();
        warnIfThermallyBlocked();
    }

    /**
     * Says so when the system will not run the job because the phone is too hot.
     *
     * <p>Worth surfacing rather than leaving as a silent non-event. Android holds deferrable jobs
     * from {@code THERMAL_STATUS_MODERATE} upwards and waits on temperature, not on a timer, so
     * without this the backup simply never happens and nothing anywhere says why. Observed on a
     * Samsung SM-S908U1 after sustained work: {@code Restricted due to: thermal} in {@code dumpsys
     * jobscheduler}, holding the job indefinitely.
     *
     * <p>The job stays scheduled and runs by itself once the phone cools; this only explains the
     * wait.
     */
    private static void warnIfThermallyBlocked() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) return;
        Context context = ContextUtils.getApplicationContext();
        PowerManager power = context.getSystemService(PowerManager.class);
        if (power == null) return;
        int status = power.getCurrentThermalStatus();
        if (status < PowerManager.THERMAL_STATUS_MODERATE) return;
        Log.i(TAG, "Backup deferred: thermal status %d", status);
        BackupNotification.postBlocked(
                context, "Cannot auto-backup due to excessive temperature");
    }

    /**
     * True when the user has granted this app unrestricted background access.
     *
     * <p>This is not a nicety. Under battery saver the system blocks a background app's network at
     * the firewall — {@code blocked=BATTERY_SAVER|APP_BACKGROUND} in {@code dumpsys netpolicy} —
     * and JobScheduler will not treat the connectivity constraint as satisfiable while that holds.
     * Measured on a Samsung SM-S908U1: the job sat unrunnable until the app was allowlisted, at
     * which point it dispatched immediately.
     */
    public static boolean hasUnrestrictedBackgroundAccess(Context context) {
        PowerManager power = context.getSystemService(PowerManager.class);
        return power != null && power.isIgnoringBatteryOptimizations(context.getPackageName());
    }

    private static void schedule() {
        boolean allowMetered = BackupPrefs.bool(BackupPrefs.ALLOW_METERED);
        Context context = ContextUtils.getApplicationContext();

        // Require charging unless the user has lifted background restrictions.
        //
        // Charging is what makes this work without any permission at all: battery saver disengages
        // once the phone is on power, which clears the firewall block that would otherwise make the
        // upload impossible. It also happens to be the right default on its own merits, since a
        // full backup is hundreds of megabytes.
        //
        // Deliberately not relying on the deadline to rescue an unrunnable job: an override
        // deadline makes JobScheduler dispatch regardless of the other constraints, so a job left
        // waiting on a blocked network would eventually fire into that block, fail to connect, and
        // retry with backoff — a guaranteed failure dressed up as a schedule.
        boolean unrestricted = hasUnrestrictedBackgroundAccess(context);

        TaskInfo.TimingInfo timing =
                TaskInfo.OneOffInfo.create()
                        .setWindowStartTimeMs(WINDOW_START_MS)
                        .setWindowEndTimeMs(WINDOW_END_MS)
                        .build();
        TaskInfo task =
                TaskInfo.createTask(TaskIds.SAULIUM_BACKUP_UPLOAD_JOB_ID, timing)
                        .setRequiresCharging(!unrestricted)
                        .setRequiredNetworkType(
                                allowMetered
                                        ? TaskInfo.NetworkType.ANY
                                        : TaskInfo.NetworkType.UNMETERED)
                        // Survives a reboot: the phone being restarted is not a reason to skip a
                        // backup, and the window is long enough to span one.
                        .setIsPersisted(true)
                        // Leave an already-pending job alone rather than replacing it, so the
                        // deadline set by the first close is the one that counts
                        // (BackgroundTaskSchedulerJobService:225 skips when one is pending).
                        .setUpdateCurrent(false)
                        .build();
        BackgroundTaskSchedulerFactory.getScheduler().schedule(context, task);
    }

    /**
     * Called when the browser comes back to the foreground.
     *
     * <p>Stops a backup that is in flight. The user's session takes priority over a background
     * upload, and a half-finished snapshot is not left behind: cancelling makes the job's stop
     * callback fire, and the run deletes the chunks it had uploaded before returning.
     */
    public static void onForegroundSessionStart() {
        if (!BackupPrefs.bool(BackupPrefs.ON_CLOSE)) return;
        // Belt and braces alongside the caller's activity-state check: a background backup runs in
        // this same process, so "the browser is running" is not the same as "the user is looking at
        // it", and cancelling on the wrong signal makes unattended backups impossible.
        if (!ApplicationStatus.hasVisibleActivities()) return;
        cancel();
    }

    /**
     * Set just before a cancel we asked for, so the running job can tell who stopped it.
     *
     * <p>The distinction decides what happens to work already uploaded. If the user came back, the
     * run tidies up and leaves the destination as it found it. If the system stopped us — thermal
     * throttling is the common one, and a backup is quite capable of heating a phone into it —
     * throwing the work away would mean the next attempt starts from nothing, heats the phone
     * again, and is stopped again. That never converges.
     */
    private static volatile boolean sCancelledByUs;

    /** True once, for the job to consume: was the last stop one we asked for? */
    public static boolean consumeUserCancelled() {
        boolean value = sCancelledByUs;
        sCancelledByUs = false;
        return value;
    }

    /** Drops any pending upload, and stops one already running. */
    public static void cancel() {
        sCancelledByUs = true;
        BackgroundTaskSchedulerFactory.getScheduler()
                .cancel(ContextUtils.getApplicationContext(), TaskIds.SAULIUM_BACKUP_UPLOAD_JOB_ID);
    }
}
