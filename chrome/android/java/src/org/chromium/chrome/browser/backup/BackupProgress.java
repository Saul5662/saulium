// Copyright 2026 The Ultimatum Authors
// Use of this source code is governed by a BSD-style license that can be
// found in the LICENSE file.

package org.chromium.chrome.browser.backup;

import org.chromium.build.annotations.NullMarked;

/**
 * Reports how far a backup or restore has got.
 *
 * <p>Every stage here knows its own total before it starts — the file count from the scan, the
 * byte count from the manifest, the upload size from what dedup left to send. So the bars are real
 * percentages, not an animation that pretends. A stage that genuinely cannot know its size should
 * report a total of zero and be rendered indeterminate rather than invent a denominator.
 *
 * <p>Called from the worker thread, often. Implementations must be cheap and must not block: rate
 * limiting belongs in the implementation, not at the call sites.
 */
@NullMarked
public interface BackupProgress {
    /** Does nothing. For callers that want no reporting. */
    BackupProgress NONE =
            new BackupProgress() {
                @Override
                public void stage(String label, int index, int count) {}

                @Override
                public void progress(long done, long total) {}
            };

    /**
     * Starts a new stage.
     *
     * @param label human-readable, e.g. "Uploading".
     * @param index zero-based position of this stage.
     * @param count how many stages this run has in total.
     */
    void stage(String label, int index, int count);

    /**
     * Progress within the current stage.
     *
     * @param total zero when the size is genuinely unknown; render indeterminate in that case.
     */
    void progress(long done, long total);

    /**
     * Progress plus a human-readable count of the items behind it.
     *
     * <p>The bar is weighted by bytes because bytes are what take time — a hundred small files can
     * land faster than one large one. That makes the bar jump when a big item completes, which
     * looks wrong unless the count is visible alongside it, so stages that know their item count
     * pass it here.
     */
    default void progress(long done, long total, String detail) {
        progress(done, total);
    }
}
