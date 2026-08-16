// Copyright 2026 The Ultimatum Authors
// Use of this source code is governed by a BSD-style license that can be
// found in the LICENSE file.

package org.chromium.chrome.browser.backup;

import android.content.Context;
import android.os.PowerManager;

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
 * <p>The window opens a few minutes after the session ends so that flicking away from the browser
 * and straight back does not start a several-hundred-megabyte upload. It closes hours later; within
 * that window the system picks the moment.
 */
@NullMarked
public final class BackupScheduler {
    private static final String TAG = "BackupScheduler";

    /** Grace period, so a brief switch away from the browser does not trigger an upload. */
    private static final long WINDOW_START_MS = TimeUnit.MINUTES.toMillis(5);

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
                        // Leave an already-pending job alone rather than replacing it. Replacing
                        // looks equivalent — either way ten launches in an evening produce one
                        // upload — but it rebuilds the window from now every time, so somebody who
                        // returns to the browser more often than WINDOW_START_MS would push the
                        // start and the deadline back indefinitely and never be backed up at all.
                        // Silently. With updateCurrent false the scheduler skips scheduling when a
                        // job is already pending (BackgroundTaskSchedulerJobService:225), so the
                        // first session end after enabling sets the clock and it actually expires.
                        .setUpdateCurrent(false)
                        .build();
        BackgroundTaskSchedulerFactory.getScheduler().schedule(context, task);
    }

    /** Drops any pending upload. Called when the feature is switched off. */
    public static void cancel() {
        BackgroundTaskSchedulerFactory.getScheduler()
                .cancel(ContextUtils.getApplicationContext(), TaskIds.SAULIUM_BACKUP_UPLOAD_JOB_ID);
    }
}
