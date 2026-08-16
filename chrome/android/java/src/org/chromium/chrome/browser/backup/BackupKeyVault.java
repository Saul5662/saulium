// Copyright 2026 The Ultimatum Authors
// Use of this source code is governed by a BSD-style license that can be
// found in the LICENSE file.

package org.chromium.chrome.browser.backup;

import android.security.keystore.KeyGenParameterSpec;
import android.security.keystore.KeyProperties;
import android.util.Base64;

import org.chromium.base.Log;
import org.chromium.build.annotations.NullMarked;
import org.chromium.build.annotations.Nullable;
import org.chromium.chrome.browser.backup.BackupCrypto.PasswordKey;

import java.io.IOException;
import java.security.GeneralSecurityException;
import java.security.KeyStore;
import java.security.ProviderException;

import javax.crypto.Cipher;
import javax.crypto.KeyGenerator;
import javax.crypto.SecretKey;
import javax.crypto.spec.GCMParameterSpec;

/**
 * Holds the stretched recovery password so backups can be written when nobody is present.
 *
 * <h2>Why this exists, and what it costs</h2>
 *
 * <p>A backup written on app close has nobody to prompt for a password. Without one it could only
 * carry the device-bound public-key wrap, which makes it unreadable if the handset is lost — the
 * exact case an automatic backup exists for. So automatic backups need password material available
 * unattended.
 *
 * <p>What is stored is the PBKDF2 output, not the password: the salt and iteration count are kept
 * alongside it, so the archives written from it are opened on any other device by typing the
 * password as usual. The password itself is never written to disk and cannot be recovered from
 * here.
 *
 * <p>That is a real reduction in security and is not dressed up as anything else. The stretched key
 * is sealed with an AndroidKeyStore AES key that requires no user authentication — it has to, or the
 * unattended job could not use it — so code running as this app on an unlocked device can unseal it
 * and decrypt every automatic backup. It is hardware-bound and cannot be copied off the phone, and
 * an attacker holding only an uploaded archive still faces the password. Enrolment is therefore
 * explicit opt-in, and the settings screen states this trade before asking.
 *
 * <p>Manual exports never consult this class; they use the password typed at the time.
 *
 * <p>One consequence of stretching once and reusing: every automatic archive carries the same salt,
 * so a single PBKDF2 grind would open all of them rather than one. That costs nothing real — they
 * share a password, so cracking it opens them all anyway — and each archive still gets its own
 * random data key and its own nonce, so no key or nonce is ever reused across two files.
 */
@NullMarked
public final class BackupKeyVault {
    private static final String TAG = "BackupKeyVault";

    private static final String KEYSTORE = "AndroidKeyStore";

    /** Keystore entry sealing the stretched password. Separate from the archive key pair. */
    private static final String KEY_ALIAS = "saulium_backup_vault_v1";

    private static final String PREF_BLOB = "saulium_backup_vault_blob";
    private static final String PREF_SALT = "saulium_backup_vault_salt";
    private static final String PREF_ITERATIONS = "saulium_backup_vault_iterations";

    private static final int GCM_TAG_BITS = 128;

    private BackupKeyVault() {}

    /** True when an automatic backup could produce a recoverable archive right now. */
    public static boolean isEnrolled() {
        return BackupPrefs.stringOrNull(PREF_BLOB) != null
                && BackupPrefs.stringOrNull(PREF_SALT) != null;
    }

    /**
     * Stretches {@code password} and seals the result for unattended use.
     *
     * <p>Blocking — PBKDF2 is deliberately slow. Never call on the UI thread. Replaces any previous
     * enrolment; archives already written under the old one stay readable, since each carries its
     * own salt.
     */
    public static void enroll(char[] password)
            throws BackupCrypto.BackupCryptoException, GeneralSecurityException, IOException {
        PasswordKey key = BackupCrypto.deriveKeyFromPassword(password);
        try {
            SecretKey sealingKey = ensureSealingKey();
            byte[] sealed = seal(key.kek, sealingKey);
            BackupPrefs.get()
                    .edit()
                    .putString(PREF_BLOB, Base64.encodeToString(sealed, Base64.NO_WRAP))
                    .putString(PREF_SALT, Base64.encodeToString(key.salt, Base64.NO_WRAP))
                    .putInt(PREF_ITERATIONS, key.iterations)
                    .apply();
        } finally {
            key.clear();
        }
    }

    /**
     * Returns the stretched password for an unattended backup, or null when none is stored or the
     * Keystore key has gone.
     *
     * <p>Blocking; never call on the UI thread. The caller owns the result and must clear it.
     */
    public static @Nullable PasswordKey load() {
        String blob = BackupPrefs.stringOrNull(PREF_BLOB);
        String salt = BackupPrefs.stringOrNull(PREF_SALT);
        int iterations = BackupPrefs.get().getInt(PREF_ITERATIONS, 0);
        if (blob == null || salt == null || iterations <= 0) return null;

        try {
            KeyStore keyStore = KeyStore.getInstance(KEYSTORE);
            keyStore.load(null);
            SecretKey sealingKey = (SecretKey) keyStore.getKey(KEY_ALIAS, null);
            if (sealingKey == null) {
                // The entry is gone — a device restore, or the user clearing app data on a path
                // that spared shared preferences. Nothing here can be recovered; say so rather
                // than writing archives that cannot be opened.
                Log.w(TAG, "Vault key missing; automatic backups cannot be made recoverable.");
                return null;
            }
            byte[] kek = open(Base64.decode(blob, Base64.NO_WRAP), sealingKey);
            return new PasswordKey(kek, Base64.decode(salt, Base64.NO_WRAP), iterations);
        } catch (GeneralSecurityException | IOException | IllegalArgumentException e) {
            Log.w(TAG, "Could not open the backup vault", e);
            return null;
        }
    }

    /** Forgets the stored key material and the Keystore entry behind it. */
    public static void clear() {
        BackupPrefs.get()
                .edit()
                .remove(PREF_BLOB)
                .remove(PREF_SALT)
                .remove(PREF_ITERATIONS)
                .apply();
        try {
            KeyStore keyStore = KeyStore.getInstance(KEYSTORE);
            keyStore.load(null);
            if (keyStore.containsAlias(KEY_ALIAS)) keyStore.deleteEntry(KEY_ALIAS);
        } catch (GeneralSecurityException | IOException e) {
            Log.w(TAG, "Could not remove the vault key", e);
        }
    }

    // ------------------------------------------------------------------ sealing

    private static SecretKey ensureSealingKey() throws GeneralSecurityException, IOException {
        KeyStore keyStore = KeyStore.getInstance(KEYSTORE);
        keyStore.load(null);
        SecretKey existing = (SecretKey) keyStore.getKey(KEY_ALIAS, null);
        if (existing != null) return existing;

        // StrongBox first, then the TEE. Note the catch takes ProviderException as well:
        // Keystore reports unsupported parameters through it, and it extends RuntimeException, so
        // catching only GeneralSecurityException would skip the fallback entirely — the same trap
        // that once left backups without a device key.
        Exception lastFailure = null;
        for (boolean strongBox : new boolean[] {true, false}) {
            try {
                return generateSealingKey(strongBox);
            } catch (GeneralSecurityException | ProviderException e) {
                lastFailure = e;
            }
        }
        throw new GeneralSecurityException("No usable Keystore AES key for the vault", lastFailure);
    }

    private static SecretKey generateSealingKey(boolean strongBox)
            throws GeneralSecurityException {
        KeyGenParameterSpec.Builder builder =
                new KeyGenParameterSpec.Builder(
                                KEY_ALIAS,
                                KeyProperties.PURPOSE_ENCRYPT | KeyProperties.PURPOSE_DECRYPT)
                        .setKeySize(256)
                        .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                        .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                        // No authentication requirement, by necessity: the whole point is a key
                        // usable while the user is absent. This is the cost documented above.
                        .setUserAuthenticationRequired(false);
        if (strongBox) builder.setIsStrongBoxBacked(true);

        KeyGenerator generator = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, KEYSTORE);
        generator.init(builder.build());
        return generator.generateKey();
    }

    /**
     * Seals as {@code ivLength || iv || ciphertext}.
     *
     * <p>The IV comes from the Keystore rather than from us: a Keystore key created with the
     * default {@code setRandomizedEncryptionRequired(true)} rejects a caller-supplied IV, so it
     * must be read back off the Cipher and stored.
     */
    private static byte[] seal(byte[] plaintext, SecretKey key) throws GeneralSecurityException {
        Cipher cipher = Cipher.getInstance("AES/GCM/NoPadding");
        cipher.init(Cipher.ENCRYPT_MODE, key);
        byte[] iv = cipher.getIV();
        byte[] sealed = cipher.doFinal(plaintext);
        byte[] out = new byte[1 + iv.length + sealed.length];
        out[0] = (byte) iv.length;
        System.arraycopy(iv, 0, out, 1, iv.length);
        System.arraycopy(sealed, 0, out, 1 + iv.length, sealed.length);
        return out;
    }

    private static byte[] open(byte[] stored, SecretKey key) throws GeneralSecurityException {
        if (stored.length < 2) throw new GeneralSecurityException("Vault blob is truncated");
        int ivLength = stored[0] & 0xFF;
        if (ivLength == 0 || stored.length <= 1 + ivLength) {
            throw new GeneralSecurityException("Vault blob is malformed");
        }
        byte[] iv = java.util.Arrays.copyOfRange(stored, 1, 1 + ivLength);
        byte[] sealed = java.util.Arrays.copyOfRange(stored, 1 + ivLength, stored.length);
        Cipher cipher = Cipher.getInstance("AES/GCM/NoPadding");
        cipher.init(Cipher.DECRYPT_MODE, key, new GCMParameterSpec(GCM_TAG_BITS, iv));
        return cipher.doFinal(sealed);
    }
}
