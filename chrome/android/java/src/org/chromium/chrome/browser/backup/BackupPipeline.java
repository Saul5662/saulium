// Copyright 2026 The Ultimatum Authors
// Use of this source code is governed by a BSD-style license that can be
// found in the LICENSE file.

package org.chromium.chrome.browser.backup;

import org.chromium.base.Log;
import org.chromium.build.annotations.NullMarked;
import org.chromium.build.annotations.Nullable;

import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.security.PublicKey;
import java.util.Set;

import javax.crypto.Cipher;

/**
 * Turns a profile directory into an encrypted archive and back.
 *
 * <p>Pack, then compress, then encrypt — in that order, because compressing ciphertext achieves
 * nothing. Each stage writes a temporary file in app-private storage; they are removed on the way
 * out whether or not the run succeeded.
 *
 * <p>Everything here blocks. Never call it on the UI thread.
 */
@NullMarked
public final class BackupPipeline {
    private static final String TAG = "BackupPipeline";

    /** Result of a successful export, for reporting back to the user. */
    public static class Result {
        public final int files;
        public final long bytes;

        Result(int files, long bytes) {
            this.files = files;
            this.bytes = bytes;
        }
    }

    private BackupPipeline() {}

    /**
     * Writes an encrypted backup of {@code dataRoot} to {@code dest}.
     *
     * @param excludedOrigins IndexedDB origins to leave out; empty means include everything, which
     *     is the default.
     * @param password recovery password, required — it is the only way to read the archive off this
     *     device.
     * @param publicKey optional device key, letting this handset restore with a fingerprint.
     * @param smallest trade time for size; see {@link ArchiveCodec}.
     */
    public static Result exportTo(
            File dataRoot,
            File scratchDir,
            OutputStream dest,
            Set<String> excludedOrigins,
            char[] password,
            @Nullable PublicKey publicKey,
            boolean smallest)
            throws IOException, BackupCrypto.BackupCryptoException {
        BackupCrypto.PasswordKey key = BackupCrypto.deriveKeyFromPassword(password);
        try {
            return exportTo(dataRoot, scratchDir, dest, excludedOrigins, key, publicKey, smallest);
        } finally {
            key.clear();
        }
    }

    /**
     * Same as {@link #exportTo(File, File, OutputStream, Set, char[], PublicKey, boolean)}, driven
     * by an already-stretched password key.
     *
     * <p>The unattended on-close job takes this path: it recovers a key from {@link BackupKeyVault}
     * and never sees the password, yet the archive it writes opens on any device with that
     * password. The caller owns {@code key} and should clear it.
     */
    public static Result exportTo(
            File dataRoot,
            File scratchDir,
            OutputStream dest,
            Set<String> excludedOrigins,
            BackupCrypto.PasswordKey key,
            @Nullable PublicKey publicKey,
            boolean smallest)
            throws IOException, BackupCrypto.BackupCryptoException {
        File packed = new File(scratchDir, "backup.pack");
        File compressed = new File(scratchDir, "backup.zst");
        try {
            int files = ProfileArchive.pack(dataRoot, packed, excludedOrigins);
            if (files == 0) throw new IOException("Nothing to back up.");

            int level = smallest ? ArchiveCodec.LEVEL_SMALLEST : ArchiveCodec.LEVEL_DEFAULT;
            if (!ArchiveCodec.compress(packed, compressed, level, smallest)) {
                throw new IOException("Compression failed.");
            }
            long bytes = compressed.length();

            BackupCrypto.encrypt(compressed, dest, key, publicKey);
            return new Result(files, bytes);
        } finally {
            delete(packed);
            delete(compressed);
        }
    }

    /**
     * Decrypts and unpacks a backup into {@code stagingDir}.
     *
     * <p>Staging, not the live profile: a half-written restore over a running profile leaves a
     * state no restart recovers from. The caller swaps the staged tree into place once this
     * returns.
     *
     * <p>Supply either a non-empty {@code password} or an {@code authorisedCipher}. The cipher
     * comes from a {@code BiometricPrompt} and unwraps the device key; the password path works
     * anywhere. Neither is retained.
     */
    public static int importFrom(
            InputStream source,
            File scratchDir,
            File stagingDir,
            char[] password,
            @Nullable Cipher authorisedCipher)
            throws IOException, BackupCrypto.BackupCryptoException {
        File compressed = new File(scratchDir, "restore.zst");
        File packed = new File(scratchDir, "restore.pack");
        try {
            if (authorisedCipher != null) {
                BackupCrypto.decryptWithBiometricCipher(source, compressed, authorisedCipher);
            } else if (password.length > 0) {
                BackupCrypto.decryptWithPassword(source, compressed, password);
            } else {
                throw new IOException("No way to decrypt: no password and no device key.");
            }

            if (!ArchiveCodec.decompress(compressed, packed)) {
                // decompress() rejects a truncated stream rather than returning a short file, so
                // this means the archive is damaged, not merely interrupted.
                throw new IOException("Archive is damaged and could not be decompressed.");
            }
            return ProfileArchive.unpack(packed, stagingDir);
        } finally {
            delete(compressed);
            delete(packed);
        }
    }

    /** True if the first bytes look like our own format rather than a legacy .zip export. */
    public static boolean isEncryptedBackup(InputStream markSupported) throws IOException {
        markSupported.mark(4);
        byte[] magic = new byte[4];
        int read = 0;
        while (read < 4) {
            int n = markSupported.read(magic, read, 4 - read);
            if (n == -1) break;
            read += n;
        }
        markSupported.reset();
        return read == 4 && magic[0] == 'S' && magic[1] == 'L' && magic[2] == 'B' && magic[3] == 'K';
    }

    private static void delete(File file) {
        if (file.exists() && !file.delete()) {
            Log.w(TAG, "Could not remove scratch file %s", file.getName());
        }
    }
}
