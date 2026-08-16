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

    /** Minimum change in percent worth a repost, so a long stage does not spam identical bars. */
    private static final int MIN_PERCENT_STEP = 2;

    private final Context mContext;
    private final NotificationManager mManager;
    private final String mTitle;

    private String mStage = "";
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
    }

    private void ensureChannel() {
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
        mLastPercent = -1;
        mLastPostMs = 0; // A new stage is always worth showing immediately.
        post(0, 0);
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

    /** Replaces the progress notification with a final one-line result. */
    public void finish(String message) {
        if (mManager == null) return;
        try {
            Notification notification =
                    baseBuilder()
                            .setContentTitle(mTitle)
                            .setContentText(message)
                            .setOngoing(false)
                            .setAutoCancel(true)
                            .build();
            mManager.notify(NOTIFICATION_ID, notification);
        } catch (RuntimeException e) {
            Log.w(TAG, "Could not post the final notification", e);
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
