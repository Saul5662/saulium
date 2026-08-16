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
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;

/**
 * Packs and unpacks the profile directory tree.
 *
 * <p>Deliberately not tar. Tar's 100-character name field would force GNU long-link records for
 * paths like {@code IndexedDB/https_anura.pro_0.indexeddb.blob/...}, and tar compatibility buys
 * nothing because the finished archive is encrypted with our own header anyway — no standard tool
 * can read it regardless. Entries are simply length-prefixed.
 *
 * <p>Entry layout, repeated until a path length of -1 marks the end:
 *
 * <pre>
 *   int    path length (-1 terminates)
 *   bytes  path, UTF-8, relative to the data root, '/' separated
 *   long   file size
 *   bytes  file contents
 * </pre>
 */
@NullMarked
public final class ProfileArchive {
    private static final String TAG = "ProfileArchive";

    /** Directories under the app data dir that make up a profile. Mirrors the old zip export. */
    private static final String[] PROFILE_DIRS = {
        "app_chrome", "app_tabs", "app_active_tabs", "shared_prefs", "databases",
    };

    /**
     * Pure caches, skipped wherever they appear. They dominate the profile on disk while holding
     * nothing worth keeping, and some embed absolute paths that would not survive a restore onto
     * another device.
     */
    private static final Set<String> SKIP_DIRS =
            new HashSet<>(
                    Arrays.asList(
                            "Cache", "Code Cache", "GPUCache", "DawnCache", "DawnGraphiteCache",
                            "DawnWebGPUCache", "GPUPersistentCache", "Crashpad", "Crash Reports",
                            "component_crx_cache", "extensions_crx_cache", "OnDeviceHeadSuggestModel",
                            "Subresource Filter", "Shared Dictionary", "blob_storage",
                            "Service Worker"));

    /** Where per-origin IndexedDB data lives, relative to the data root. */
    private static final String INDEXED_DB = "app_chrome/Default/IndexedDB";

    private static final int END_MARKER = -1;

    private ProfileArchive() {}

    /** One IndexedDB origin and what it costs to include. */
    public static class OriginUsage {
        /** Directory prefix identifying the origin, e.g. {@code https_example.com_0}. */
        public final String origin;

        public final long bytes;

        OriginUsage(String origin, long bytes) {
            this.origin = origin;
            this.bytes = bytes;
        }

        /** Human-readable origin for the settings list, e.g. {@code https://example.com}. */
        public String displayName() {
            String name = origin;
            int trailing = name.lastIndexOf('_');
            if (trailing > 0) name = name.substring(0, trailing);
            if (name.startsWith("chrome-extension_")) {
                // A bare 32-character id tells the user nothing; at least say what it is.
                return "Extension " + name.substring("chrome-extension_".length());
            }
            return name.replaceFirst("^(https?)_", "$1://");
        }
    }

    /**
     * Lists IndexedDB origins with their on-disk size, largest first.
     *
     * <p>Feeds the exclusion picker. Site data is included by default, but it dominates the
     * archive — measured at 73% of one real profile — so the user needs to see what each origin
     * costs before deciding.
     *
     * <p>Blocking; never call on the UI thread.
     */
    public static List<OriginUsage> listIndexedDbOrigins(File dataRoot) {
        File root = new File(dataRoot, INDEXED_DB);
        File[] entries = root.listFiles();
        if (entries == null) return Collections.emptyList();

        // One origin owns both a .leveldb and a .blob directory; report them as a single item so
        // the user cannot exclude half of a database.
        List<OriginUsage> usage = new ArrayList<>();
        Set<String> seen = new HashSet<>();
        for (File entry : entries) {
            String origin = originOf(entry.getName());
            if (!seen.add(origin)) continue;
            long bytes = 0;
            for (File sibling : entries) {
                if (originOf(sibling.getName()).equals(origin)) bytes += sizeOf(sibling);
            }
            usage.add(new OriginUsage(origin, bytes));
        }
        Collections.sort(usage, (a, b) -> Long.compare(b.bytes, a.bytes));
        return usage;
    }

    /** Strips the {@code .indexeddb.leveldb} / {@code .indexeddb.blob} suffix. */
    private static String originOf(String directoryName) {
        int marker = directoryName.indexOf(".indexeddb.");
        return marker == -1 ? directoryName : directoryName.substring(0, marker);
    }

    private static long sizeOf(File file) {
        if (file.isFile()) return file.length();
        File[] children = file.listFiles();
        if (children == null) return 0;
        long total = 0;
        for (File child : children) total += sizeOf(child);
        return total;
    }

    /**
     * Lists every file a backup would include, applying the same skip and exclusion rules {@link
     * #pack} does.
     *
     * <p>Shared with the incremental store deliberately: if the two disagreed about what belongs in
     * a profile, a full export and an incremental snapshot of the same device would restore to
     * different browsers, and only one of them would be right.
     *
     * <p>Blocking; never call on the UI thread.
     */
    public static List<File> listFiles(File dataRoot, Set<String> excludedOrigins) {
        List<File> files = new ArrayList<>();
        for (String dir : PROFILE_DIRS) {
            File start = new File(dataRoot, dir);
            if (start.exists()) collect(start, dataRoot, excludedOrigins, files);
        }
        return files;
    }

    private static void collect(
            File file, File dataRoot, Set<String> excludedOrigins, List<File> out) {
        if (file.isDirectory()) {
            if (SKIP_DIRS.contains(file.getName())) return;
            if (isExcludedOrigin(file, dataRoot, excludedOrigins)) return;
            File[] children = file.listFiles();
            if (children == null) return;
            for (File child : children) collect(child, dataRoot, excludedOrigins, out);
            return;
        }
        out.add(file);
    }

    /** Path of {@code file} relative to the data root, as stored in an archive or manifest. */
    public static String pathOf(File file, File dataRoot) {
        return relativePath(file, dataRoot);
    }

    /** Resolves a stored path back to a file, refusing anything that escapes the root. */
    public static File resolve(File dataRoot, String path) throws IOException {
        return safeTarget(dataRoot, path);
    }

    /**
     * Writes every included file into {@code dest}.
     *
     * <p>Blocking; never call on the UI thread.
     *
     * @param excludedOrigins IndexedDB origins to leave out, as returned by {@link OriginUsage}.
     *     Both the leveldb and blob directories of an excluded origin are dropped together —
     *     splitting them would leave that site's database corrupt on restore.
     * @return number of files written.
     */
    public static int pack(File dataRoot, File dest, Set<String> excludedOrigins)
            throws IOException {
        int count = 0;
        try (DataOutputStream out =
                new DataOutputStream(new java.io.BufferedOutputStream(new FileOutputStream(dest)))) {
            for (String dir : PROFILE_DIRS) {
                File start = new File(dataRoot, dir);
                if (start.exists()) count += packTree(start, dataRoot, out, excludedOrigins);
            }
            out.writeInt(END_MARKER);
        }
        return count;
    }

    private static int packTree(
            File file, File dataRoot, DataOutputStream out, Set<String> excludedOrigins)
            throws IOException {
        String name = file.getName();
        if (file.isDirectory()) {
            if (SKIP_DIRS.contains(name)) return 0;
            if (isExcludedOrigin(file, dataRoot, excludedOrigins)) return 0;
            File[] children = file.listFiles();
            if (children == null) return 0;
            int count = 0;
            for (File child : children) count += packTree(child, dataRoot, out, excludedOrigins);
            return count;
        }

        String path = relativePath(file, dataRoot);
        long size = file.length();
        byte[] pathBytes = path.getBytes("UTF-8");
        out.writeInt(pathBytes.length);
        out.write(pathBytes);
        out.writeLong(size);

        byte[] buffer = new byte[1 << 16];
        long written = 0;
        try (FileInputStream in = new FileInputStream(file)) {
            int read;
            while ((read = in.read(buffer)) != -1) {
                // A live profile is being read while the browser may still touch it, so a file can
                // shrink or grow mid-copy. Honour the length promised in the header exactly,
                // otherwise the reader loses framing for every entry that follows.
                if (written + read > size) read = (int) (size - written);
                if (read <= 0) break;
                out.write(buffer, 0, read);
                written += read;
            }
        } catch (IOException e) {
            Log.w(TAG, "Skipping unreadable file: %s", path);
        }
        while (written < size) {
            out.write(0);
            written++;
        }
        return 1;
    }

    private static boolean isExcludedOrigin(File dir, File dataRoot, Set<String> excluded) {
        if (excluded.isEmpty()) return false;
        File parent = dir.getParentFile();
        if (parent == null) return false;
        if (!relativePath(parent, dataRoot).equals(INDEXED_DB)) return false;
        return excluded.contains(originOf(dir.getName()));
    }

    /** Restores an archive produced by {@link #pack} into {@code dataRoot}. */
    public static int unpack(File source, File dataRoot) throws IOException {
        int count = 0;
        try (DataInputStream in =
                new DataInputStream(new java.io.BufferedInputStream(new FileInputStream(source)))) {
            while (true) {
                int pathLength = in.readInt();
                if (pathLength == END_MARKER) break;
                if (pathLength <= 0 || pathLength > 4096) {
                    throw new IOException("Archive is corrupt: bad path length " + pathLength);
                }
                byte[] pathBytes = new byte[pathLength];
                in.readFully(pathBytes);
                String path = new String(pathBytes, "UTF-8");
                long size = in.readLong();
                if (size < 0) throw new IOException("Archive is corrupt: negative entry size");

                File target = safeTarget(dataRoot, path);
                File parent = target.getParentFile();
                if (parent != null) parent.mkdirs();
                try (FileOutputStream out = new FileOutputStream(target)) {
                    byte[] buffer = new byte[1 << 16];
                    long remaining = size;
                    while (remaining > 0) {
                        int read = in.read(buffer, 0, (int) Math.min(buffer.length, remaining));
                        if (read == -1) throw new IOException("Archive ends mid-file: " + path);
                        out.write(buffer, 0, read);
                        remaining -= read;
                    }
                }
                count++;
            }
        }
        return count;
    }

    /** Rejects paths that would escape the profile directory. */
    private static File safeTarget(File dataRoot, String path) throws IOException {
        File target = new File(dataRoot, path);
        String root = dataRoot.getCanonicalPath();
        String resolved = target.getCanonicalPath();
        if (!resolved.equals(root) && !resolved.startsWith(root + File.separator)) {
            throw new IOException("Archive entry escapes the profile directory: " + path);
        }
        return target;
    }

    private static String relativePath(File file, File dataRoot) {
        String root = dataRoot.getAbsolutePath();
        String path = file.getAbsolutePath();
        return path.startsWith(root + File.separator) ? path.substring(root.length() + 1) : path;
    }

    /** Formats a byte count for the exclusion picker. */
    public static String formatSize(long bytes) {
        if (bytes >= 1024L * 1024 * 1024) {
            return String.format(Locale.US, "%.1f GB", bytes / (1024.0 * 1024 * 1024));
        }
        if (bytes >= 1024 * 1024) {
            return String.format(Locale.US, "%.0f MB", bytes / (1024.0 * 1024));
        }
        return String.format(Locale.US, "%.0f kB", bytes / 1024.0);
    }
}
