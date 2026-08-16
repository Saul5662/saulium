// Copyright 2026 The Ultimatum Authors
// Use of this source code is governed by a BSD-style license that can be
// found in the LICENSE file.

package org.chromium.chrome.browser.settings;

import android.app.Activity;
import android.app.AlertDialog;
import android.text.InputType;
import android.widget.Button;
import android.widget.EditText;
import android.widget.LinearLayout;

import org.chromium.build.annotations.NullMarked;
import org.chromium.build.annotations.Nullable;
import org.chromium.ui.widget.Toast;

/**
 * Asks for the backup password.
 *
 * <p>Shared by the export flow and by enrolling automatic backups, so the two cannot drift apart on
 * what counts as an acceptable password.
 *
 * <p>Enforces a length floor rather than a character-class rule: length is what actually resists the
 * offline attack this password has to survive, since an uploaded archive can be ground against
 * indefinitely.
 */
@NullMarked
public final class BackupPasswordDialog {
    /** Shortest password accepted anywhere in the backup feature. */
    private static final int MINIMUM_LENGTH = 10;

    /** Callback carrying the password the user typed. The caller owns and should clear it. */
    public interface PasswordCallback {
        void onPassword(char[] password);
    }

    private BackupPasswordDialog() {}

    /**
     * @param confirm whether to require the password twice, for cases where a typo would produce an
     *     archive nobody can open.
     */
    public static void show(
            @Nullable Activity activity,
            boolean confirm,
            String title,
            String message,
            PasswordCallback callback) {
        if (activity == null) return;

        LinearLayout layout = new LinearLayout(activity);
        layout.setOrientation(LinearLayout.VERTICAL);
        int pad = Math.round(24 * activity.getResources().getDisplayMetrics().density);
        layout.setPadding(pad, pad / 2, pad, 0);

        EditText first = new EditText(activity);
        first.setHint("Backup password");
        first.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_PASSWORD);
        layout.addView(first);

        EditText second = null;
        if (confirm) {
            second = new EditText(activity);
            second.setHint("Repeat password");
            second.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_PASSWORD);
            layout.addView(second);
        }
        final EditText repeat = second;

        AlertDialog dialog =
                new AlertDialog.Builder(activity)
                        .setTitle(title)
                        .setMessage(message)
                        .setView(layout)
                        .setNegativeButton("Cancel", (d, which) -> d.dismiss())
                        .setPositiveButton("Continue", (d, which) -> {})
                        .create();

        // The positive button's listener is replaced after show(), because the stock one dismisses
        // the dialog whatever the listener does — which would throw away what the user typed the
        // moment validation rejected it.
        dialog.setOnShowListener(
                shown -> {
                    Button positive = dialog.getButton(AlertDialog.BUTTON_POSITIVE);
                    positive.setOnClickListener(
                            view -> {
                                String value = first.getText().toString();
                                if (value.length() < MINIMUM_LENGTH) {
                                    Toast.makeText(
                                                    activity,
                                                    "Use at least "
                                                            + MINIMUM_LENGTH
                                                            + " characters.",
                                                    Toast.LENGTH_SHORT)
                                            .show();
                                    return;
                                }
                                if (repeat != null && !value.equals(repeat.getText().toString())) {
                                    Toast.makeText(
                                                    activity,
                                                    "The passwords do not match.",
                                                    Toast.LENGTH_SHORT)
                                            .show();
                                    return;
                                }
                                dialog.dismiss();
                                callback.onPassword(value.toCharArray());
                            });
                });
        dialog.show();
    }
}
