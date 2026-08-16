// Copyright 2026 The Ultimatum Authors
// Use of this source code is governed by a BSD-style license that can be
// found in the LICENSE file.

package org.chromium.chrome.browser.backup;

import org.chromium.base.Log;
import org.chromium.base.PathUtils;
import org.chromium.build.annotations.NullMarked;
import org.chromium.build.annotations.Nullable;

import java.io.File;
import java.io.FileInputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.io.PrintWriter;
import java.io.StringWriter;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Locale;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;

/**
 * Collects crash evidence so it can be handed to someone who can read it.
 *
 * <p>Nothing here is uploaded, ever. A minidump is a slice of the browser's memory at the moment it
 * died, so it can contain page contents, form input and cookies; sending that anywhere without
 * being asked would be indefensible. It is written to a file only when the user explicitly exports
 * one, and it is their choice where it goes.
 *
 * <p>Two sources, because the browser can die two ways. Crashpad already writes minidumps for
 * native crashes into the profile — the backup deliberately skips that directory, since restoring
 * old crash dumps onto a new device helps nobody. Java exceptions never reach Crashpad, so an
 * uncaught-exception handler records those separately as plain text.
 *
 * <p>The export is a plain zip rather than the encrypted backup format: it is meant to be opened by
 * a person, possibly on a desktop, and a format only this browser can read would defeat the point.
 */
@NullMarked
public final class CrashReports {
    private static final String TAG = "CrashReports";

    /** Where Crashpad puts native minidumps, relative to the data root. */
    private static final String[] MINIDUMP_DIRS = {
        "app_chrome/Crashpad/pending", "app_chrome/Crashpad/completed", "app_chrome/Crash Reports",
    };

    /** Our own Java stack traces, relative to the data root. */
    private static final String JAVA_CRASH_DIR = "app_chrome/saulium_java_crashes";

    /** Keep the directory from growing without limit; oldest go first. */
    private static final int MAX_JAVA_TRACES = 20;

    private static boolean sHandlerInstalled;

    private CrashReports() {}

    // ------------------------------------------------------- java crash capture

    /**
     * Records uncaught Java exceptions to a file, then lets the existing handler run.
     *
     * <p>Chaining rather than replacing is the whole trick: Chromium installs its own handler, and
     * displacing it would silently disable the crash reporting the browser already does. This adds
     * a record and then defers.
     *
     * <p>Safe to call more than once; only the first call installs anything.
     */
    public static synchronized void installJavaCrashHandler() {
        if (sHandlerInstalled) return;
        sHandlerInstalled = true;

        final Thread.UncaughtExceptionHandler previous =
                Thread.getDefaultUncaughtExceptionHandler();
        Thread.setDefaultUncaughtExceptionHandler(
                (thread, throwable) -> {
                    try {
                        writeTrace(thread, throwable);
                    } catch (Throwable t) {
                        // A crash handler that crashes replaces a useful report with a useless
                        // one. Swallow everything and hand over to whoever was here first.
                        Log.w(TAG, "Could not record the crash", t);
                    }
                    if (previous != null) previous.uncaughtException(thread, throwable);
                });
    }

    private static void writeTrace(Thread thread, Throwable throwable) throws IOException {
        File dir = new File(dataRoot(), JAVA_CRASH_DIR);
        if (!dir.isDirectory() && !dir.mkdirs()) return;
        prune(dir);

        StringWriter text = new StringWriter();
        try (PrintWriter writer = new PrintWriter(text)) {
            writer.println("thread: " + thread.getName());
            writer.println("time: " + System.currentTimeMillis());
            writer.println();
            throwable.printStackTrace(writer);
        }

        File out = new File(dir, String.format(Locale.US, "java-%d.txt", System.currentTimeMillis()));
        try (OutputStream stream = new java.io.FileOutputStream(out)) {
            stream.write(text.toString().getBytes("UTF-8"));
        }
    }

    /** Drops the oldest traces once there are too many. */
    private static void prune(File dir) {
        File[] existing = dir.listFiles();
        if (existing == null || existing.length < MAX_JAVA_TRACES) return;
        Arrays.sort(existing, (a, b) -> Long.compare(a.lastModified(), b.lastModified()));
        for (int i = 0; i <= existing.length - MAX_JAVA_TRACES; i++) {
            if (!existing[i].delete()) Log.w(TAG, "Could not prune %s", existing[i].getName());
        }
    }

    // ------------------------------------------------------------------ export

    /** A crash record found on disk. */
    public static class Report {
        public final File file;
        public final boolean isNative;

        Report(File file, boolean isNative) {
            this.file = file;
            this.isNative = isNative;
        }
    }

    /** Everything currently worth exporting, newest first. */
    public static List<Report> list() {
        List<Report> reports = new ArrayList<>();
        File root = dataRoot();
        for (String dir : MINIDUMP_DIRS) {
            File[] files = new File(root, dir).listFiles();
            if (files == null) continue;
            for (File file : files) {
                if (file.isFile()) reports.add(new Report(file, true));
            }
        }
        File[] traces = new File(root, JAVA_CRASH_DIR).listFiles();
        if (traces != null) {
            for (File file : traces) {
                if (file.isFile()) reports.add(new Report(file, false));
            }
        }
        java.util.Collections.sort(
                reports, (a, b) -> Long.compare(b.file.lastModified(), a.file.lastModified()));
        return reports;
    }

    /**
     * Writes every report into {@code dest} as a zip.
     *
     * <p>Blocking; never call on the UI thread.
     *
     * @return how many reports were written.
     */
    public static int exportTo(OutputStream dest, @Nullable BackupProgress progress)
            throws IOException {
        List<Report> reports = list();
        if (reports.isEmpty()) return 0;

        BackupProgress report = progress == null ? BackupProgress.NONE : progress;
        report.stage("Collecting crash reports", 0, 1);

        int written = 0;
        try (ZipOutputStream zip = new ZipOutputStream(dest)) {
            for (Report entry : reports) {
                String name =
                        (entry.isNative ? "native/" : "java/") + entry.file.getName();
                zip.putNextEntry(new ZipEntry(name));
                try (FileInputStream in = new FileInputStream(entry.file)) {
                    byte[] buffer = new byte[1 << 16];
                    int read;
                    while ((read = in.read(buffer)) != -1) zip.write(buffer, 0, read);
                } catch (IOException e) {
                    // A dump being written as we read it should not lose the rest of the report.
                    Log.w(TAG, "Skipping unreadable crash file %s", entry.file.getName());
                }
                zip.closeEntry();
                written++;
                report.progress(written, reports.size());
            }
        }
        return written;
    }

    /** Removes every collected report. */
    public static void clear() {
        for (Report entry : list()) {
            if (!entry.file.delete()) Log.w(TAG, "Could not delete %s", entry.file.getName());
        }
    }

    private static File dataRoot() {
        return new File(PathUtils.getDataDirectory()).getParentFile();
    }
}
