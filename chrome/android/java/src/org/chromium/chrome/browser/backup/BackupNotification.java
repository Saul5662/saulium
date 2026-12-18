// Copyright 2026 The Ultimatum Authors
// Use of this source code is governed by a BSD-style license that can be
// found in the LICENSE file.

package org.chromium.chrome.browser.backup;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.content.Context;
import android.os.Build;

import org.chromium.base.Log;
import org.chromium.build.annotations.NullMarked;
import org.chromium.build.annotations.Nullable;

/**
 * Shows how a backup running in the background is getting on.
 *
 * <p>Every stage reports a real denominator — file count from the scan, byte counts from the
 * manifest and from what dedup left to send — so the bar means something. Nothing here invents a
 * percentage; a stage with an unknown total is shown as indeterminate instead.
 *
 * <p>Updates are rate limited. Hashing a profile calls back once per file, thousands of times, and
 * posting a notification per call would cost more than the hashing.
 */
@NullMarked
public class BackupNotification implements BackupProgress {
    private static final String TAG = "BackupNotification";

    private static final String CHANNEL_ID = "saulium_backup";
    private static final int NOTIFICATION_ID = 0x5A17;

    /** Minimum gap between posts. Below roughly this, the shade coalesces updates anyway. */
    private static final long MIN_INTERVAL_MS = 400;

    /**
     * Minimum change in percent worth a repost.
     *
     * <p>One, because the bar has a hundred steps and uploads now report per buffer rather than per
     * file — anything coarser makes a long upload look stalled, which is what it did at two.
     */
    private static final int MIN_PERCENT_STEP = 1;

    /**
     * How long the completion notice lingers before removing itself.
     *
     * <p>A backup that finished is not news the user has to dismiss by hand. Long enough to be
     * noticed if they are looking at the phone, short enough not to sit in the shade for hours.
     */
    private static final long COMPLETION_TIMEOUT_MS = 8000;

    private final Context mContext;
    private final NotificationManager mManager;
    private final String mTitle;

    private String mStage = "";
    private String mDetail = "";
    private int mStageIndex;
    private int mStageCount;
    private long mLastPostMs;
    private int mLastPercent = -1;
    private boolean mFailed;

    public BackupNotification(Context context, String title) {
        mContext = context;
        mTitle = title;
        mManager = context.getSystemService(NotificationManager.class);
        ensureChannel();

        // Check up front rather than posting into the void. Since Android 13 notify() does not
        // throw when POST_NOTIFICATIONS is denied — it silently drops the notification — so
        // without this the whole progress feature reports nothing and looks like it is working.
        if (mManager != null && !mManager.areNotificationsEnabled()) {
            Log.i(TAG, "Notifications are not permitted; backup progress will not be shown.");
            mFailed = true;
        }
    }

    /** Whether progress can actually be displayed. False when the user has denied notifications. */
    public static boolean canShowProgress(Context context) {
        NotificationManager manager = context.getSystemService(NotificationManager.class);
        return manager != null && manager.areNotificationsEnabled();
    }

    private void ensureChannel() {
        ensureChannel(mManager);
    }

    private static void ensureChannel(@Nullable NotificationManager mManager) {
        if (mManager == null || Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return;
        NotificationChannel channel =
                new NotificationChannel(
                        CHANNEL_ID,
                        "Profile backups",
                        // Low: this is a progress report for work the user already asked for, not
                        // something to interrupt them with.
                        NotificationManager.IMPORTANCE_LOW);
        channel.setDescription("Progress while a profile backup is uploaded or restored.");
        channel.setShowBadge(false);
        mManager.createNotificationChannel(channel);
    }

    @Override
    public void stage(String label, int index, int count) {
        mStage = label;
        mStageIndex = index;
        mStageCount = count;
        mDetail = "";
        mLastPercent = -1;
        mLastPostMs = 0; // A new stage is always worth showing immediately.
        post(0, 0);
    }

    @Override
    public void progress(long done, long total, String detail) {
        mDetail = detail;
        progress(done, total);
    }

    @Override
    public void progress(long done, long total) {
        int percent = total > 0 ? (int) Math.min(100, (done * 100) / total) : 0;
        long now = android.os.SystemClock.elapsedRealtime();
        if (mLastPercent >= 0
                && percent - mLastPercent < MIN_PERCENT_STEP
                && now - mLastPostMs < MIN_INTERVAL_MS) {
            return;
        }
        mLastPercent = percent;
        mLastPostMs = now;
        post(done, total);
    }

    /**
     * Replaces the progress notification with a final one-line result that clears itself.
     *
     * <p>{@code setTimeoutAfter} makes the system remove it, rather than a handler here doing it:
     * this runs in a background job whose process may be gone seconds later, so anything we
     * scheduled ourselves would simply never fire and the notice would stay forever.
     */
    public void finish(String message) {
        if (mManager == null || mFailed) return;
        try {
            Notification.Builder builder =
                    baseBuilder()
                            .setContentTitle(mTitle)
                            .setContentText(message)
                            .setOngoing(false)
                            .setAutoCancel(true);
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                builder.setTimeoutAfter(COMPLETION_TIMEOUT_MS);
            }
            mManager.notify(NOTIFICATION_ID, builder.build());
        } catch (RuntimeException e) {
            Log.w(TAG, "Could not post the final notification", e);
        }
    }

    /**
     * Posts a standalone notice explaining why no backup is happening.
     *
     * <p>Static because there is no run to attach it to: the whole point is that the job never
     * started. Uses the same id as progress, so whenever a backup does get going its own
     * notification replaces this one rather than stacking beside it.
     *
     * <p>No timeout. The condition it describes can last hours, and a message that vanishes after
     * eight seconds would leave the user with the original mystery — a backup that silently is not
     * happening.
     */
    public static void postBlocked(Context context, String reason) {
        NotificationManager manager = context.getSystemService(NotificationManager.class);
        if (manager == null || !manager.areNotificationsEnabled()) return;
        try {
            ensureChannel(manager);
            Notification.Builder builder =
                    (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O
                                    ? new Notification.Builder(context, CHANNEL_ID)
                                    : new Notification.Builder(context))
                            .setSmallIcon(android.R.drawable.stat_sys_upload)
                            .setShowWhen(false)
                            .setOnlyAlertOnce(true)
                            .setContentTitle("Automatic backup")
                            .setContentText(reason)
                            .setOngoing(false)
                            .setAutoCancel(true);
            manager.notify(NOTIFICATION_ID, builder.build());
        } catch (RuntimeException e) {
            Log.w(TAG, "Could not post the postponed notice", e);
        }
    }

    /** Removes the notification entirely, for a run nobody needs told about. */
    public void dismiss() {
        if (mManager == null) return;
        try {
            mManager.cancel(NOTIFICATION_ID);
        } catch (RuntimeException e) {
            Log.w(TAG, "Could not dismiss the notification", e);
        }
    }

    private void post(long done, long total) {
        if (mManager == null || mFailed) return;
        try {
            String stageText =
                    mStageCount > 0
                            ? String.format(
                                    java.util.Locale.US,
                                    "%s (%d of %d)",
                                    mStage,
                                    mStageIndex + 1,
                                    mStageCount)
                            : mStage;
            // The count reconciles the bar with what is happening: the bar is weighted by bytes, so
            // one large file moves it a long way while the number of items barely changes.
            if (!mDetail.isEmpty()) stageText = stageText + " — " + mDetail;
            Notification.Builder builder =
                    baseBuilder().setContentTitle(mTitle).setContentText(stageText).setOngoing(true);
            if (total > 0) {
                builder.setProgress(100, (int) Math.min(100, (done * 100) / total), false);
            } else {
                // Genuinely unknown, so say so rather than showing a bar that means nothing.
                builder.setProgress(0, 0, true);
            }
            mManager.notify(NOTIFICATION_ID, builder.build());
        } catch (RuntimeException e) {
            // Posting can fail if notifications are denied. Progress is a courtesy; the backup
            // itself must not be affected, so give up quietly rather than retry every callback.
            Log.w(TAG, "Could not post progress; continuing without it", e);
            mFailed = true;
        }
    }

    @SuppressWarnings("deprecation") // The no-channel constructor is correct below O.
    private Notification.Builder baseBuilder() {
        Notification.Builder builder =
                Build.VERSION.SDK_INT >= Build.VERSION_CODES.O
                        ? new Notification.Builder(mContext, CHANNEL_ID)
                        : new Notification.Builder(mContext);
        return builder.setSmallIcon(android.R.drawable.stat_sys_upload)
                .setOnlyAlertOnce(true)
                .setShowWhen(false);
    }
}
