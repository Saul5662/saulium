// Copyright 2026 The Ultimatum Authors
// Use of this source code is governed by a BSD-style license that can be
// found in the LICENSE file.

package org.chromium.chrome.browser.backup;

import org.jni_zero.JNINamespace;
import org.jni_zero.JniType;
import org.jni_zero.NativeMethods;

import org.chromium.build.annotations.NullMarked;

import java.io.File;

/**
 * zstd compression for profile archives, backed by the copy of zstd already in the tree.
 *
 * <p>Measured on a real 615 MB profile: {@link #LEVEL_DEFAULT} produces 441 MB in 4.8 s where the
 * old zip produced 463 MB in 19.9 s, and decompresses roughly four times faster. {@link
 * #LEVEL_SMALLEST} with long-distance matching reaches 378 MB, beating xz on both size and time,
 * but takes well over a minute on desktop and longer on a phone.
 */
@NullMarked
@JNINamespace("android_backup")
public final class ArchiveCodec {
    /** Everyday setting: most of the size win, a fraction of the cost. */
    public static final int LEVEL_DEFAULT = 9;

    /** For when size matters more than time; pair with {@code longMode}. */
    public static final int LEVEL_SMALLEST = 19;

    private ArchiveCodec() {}

    /**
     * Compresses {@code source} into {@code dest}, replacing it if present.
     *
     * <p>Blocking; never call on the UI thread.
     *
     * @param longMode enables long-distance matching, which finds duplicate blobs far apart in the
     *     archive. Costs memory and time; decompression handles it transparently.
     * @return whether the whole stream was written.
     */
    public static boolean compress(File source, File dest, int level, boolean longMode) {
        return ArchiveCodecJni.get()
                .compress(source.getAbsolutePath(), dest.getAbsolutePath(), level, longMode);
    }

    /**
     * Decompresses {@code source} into {@code dest}, replacing it if present.
     *
     * <p>Blocking; never call on the UI thread. Returns false for a truncated archive rather than
     * leaving a short file behind that would look like a valid profile.
     */
    public static boolean decompress(File source, File dest) {
        return ArchiveCodecJni.get().decompress(source.getAbsolutePath(), dest.getAbsolutePath());
    }

    @NativeMethods
    interface Natives {
        boolean compress(
                @JniType("std::string") String source,
                @JniType("std::string") String dest,
                int level,
                boolean longMode);

        boolean decompress(
                @JniType("std::string") String source, @JniType("std::string") String dest);
    }
}
