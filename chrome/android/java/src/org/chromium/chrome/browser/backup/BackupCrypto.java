// Copyright 2026 The Ultimatum Authors
// Use of this source code is governed by a BSD-style license that can be
// found in the LICENSE file.

package org.chromium.chrome.browser.backup;

import android.security.keystore.KeyGenParameterSpec;
import android.security.keystore.KeyProperties;

import org.chromium.base.Log;
import org.chromium.build.annotations.NullMarked;
import org.chromium.build.annotations.Nullable;

import java.io.BufferedInputStream;
import java.io.BufferedOutputStream;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.security.GeneralSecurityException;
import java.security.KeyPairGenerator;
import java.security.KeyStore;
import java.security.PrivateKey;
import java.security.PublicKey;
import java.security.SecureRandom;
import java.security.spec.MGF1ParameterSpec;

import javax.crypto.Cipher;
import javax.crypto.SecretKey;
import javax.crypto.SecretKeyFactory;
import javax.crypto.spec.GCMParameterSpec;
import javax.crypto.spec.OAEPParameterSpec;
import javax.crypto.spec.PBEKeySpec;
import javax.crypto.spec.PSource;
import javax.crypto.spec.SecretKeySpec;

/**
 * Encryption for profile backups.
 *
 * <p>Backups are written unattended when the browser closes, so the key that encrypts them cannot
 * sit behind a fingerprint prompt: a Keystore key with {@code setUserAuthenticationRequired} is
 * unusable without a fresh authentication, which would mean a prompt on every single close. The
 * scheme is therefore asymmetric.
 *
 * <p>Each archive gets a fresh random AES-256-GCM data key, and that key is wrapped twice into the
 * header:
 *
 * <ul>
 *   <li><b>Public key</b> from a Keystore RSA pair whose <i>private</i> half is biometric-gated.
 *       Wrapping needs no authentication, so writing a backup is silent; reading one back on this
 *       device costs a fingerprint.
 *   <li><b>Password</b>, via PBKDF2. This is the only wrap that is useful off-device, so it is the
 *       recovery path when the phone is lost, wiped, or replaced.
 * </ul>
 *
 * <p>The consequence worth stating plainly: a running browser can create backups it cannot itself
 * read. Someone holding the unlocked phone cannot decrypt backup history without your fingerprint,
 * and an attacker holding an uploaded archive has only the password to attack.
 *
 * <p>Decryption never persists the data key.
 */
@NullMarked
public final class BackupCrypto {
    private static final String TAG = "BackupCrypto";

    /** File magic, so a wrong file is rejected before anything else is attempted. */
    private static final byte[] MAGIC = {'S', 'L', 'B', 'K'};

    private static final int FORMAT_VERSION = 1;

    /** Keystore entry holding the backup key pair. */
    public static final String KEY_ALIAS = "saulium_backup_v2";

    private static final String KEYSTORE = "AndroidKeyStore";

    /**
     * Key sizes to try, strongest first.
     *
     * <p>Measured on a Samsung SM-S908U1: Keymaster rejects RSA-3072 outright with
     * UNSUPPORTED_KEY_SIZE, in StrongBox and in the TEE. RSA-2048 is the size that is universally
     * available and is ample here — it wraps a 32-byte key, and the archive itself is AES-256.
     */
    private static final int[] KEY_SIZES = {3072, 2048};

    /** Plaintext bytes per GCM chunk. Bounds memory on a 400 MB archive. */
    private static final int CHUNK_SIZE = 1 << 20;

    private static final int GCM_TAG_BITS = 128;
    private static final int NONCE_LENGTH = 12;
    private static final int NONCE_PREFIX_LENGTH = 4;
    private static final int SALT_LENGTH = 16;
    private static final int DATA_KEY_LENGTH = 32;

    /**
     * PBKDF2 iterations. Deliberately high: this wrap is the one that travels with the file, so an
     * uploaded archive is only as strong as the password behind this derivation.
     */
    private static final int PBKDF2_ITERATIONS = 210_000;

    private BackupCrypto() {}

    /** Thrown when a backup cannot be read: wrong password, wrong file, or tampering. */
    public static class BackupCryptoException extends Exception {
        public BackupCryptoException(String message, @Nullable Throwable cause) {
            super(message, cause);
        }
    }

    /**
     * A password already stretched into a key-encryption key, together with the salt and iteration
     * count that produced it.
     *
     * <p>Carrying the three together is what lets a backup be written without the password itself
     * being present: the header records the salt and count, so {@link #decryptWithPassword} on any
     * device re-derives the same KEK from the typed password. Separating them would produce an
     * archive nothing could open.
     *
     * @see BackupKeyVault
     */
    public static final class PasswordKey {
        final byte[] kek;
        final byte[] salt;
        final int iterations;

        public PasswordKey(byte[] kek, byte[] salt, int iterations) {
            // The header has a fixed-width salt field, so a salt of the wrong length would write
            // an archive whose remaining fields are all misread. Fail at construction instead.
            if (salt.length != SALT_LENGTH) {
                throw new IllegalArgumentException("Salt must be " + SALT_LENGTH + " bytes");
            }
            if (kek.length != DATA_KEY_LENGTH) {
                throw new IllegalArgumentException("Key must be " + DATA_KEY_LENGTH + " bytes");
            }
            this.kek = kek;
            this.salt = salt;
            this.iterations = iterations;
        }

        /** Wipes the key material. Call once the archive has been written. */
        public void clear() {
            java.util.Arrays.fill(kek, (byte) 0);
        }
    }

    /**
     * Stretches {@code password} against a fresh random salt.
     *
     * <p>Blocking, and deliberately slow — see {@link #PBKDF2_ITERATIONS}. Never call on the UI
     * thread.
     */
    public static PasswordKey deriveKeyFromPassword(char[] password)
            throws BackupCryptoException {
        if (password.length == 0) {
            throw new BackupCryptoException("A recovery password is required.", null);
        }
        byte[] salt = new byte[SALT_LENGTH];
        new SecureRandom().nextBytes(salt);
        try {
            SecretKey kek = deriveKey(password, salt, PBKDF2_ITERATIONS);
            return new PasswordKey(kek.getEncoded(), salt, PBKDF2_ITERATIONS);
        } catch (GeneralSecurityException e) {
            throw new BackupCryptoException("Could not derive a key from the password.", e);
        }
    }

    // ---------------------------------------------------------------- key pair

    /**
     * Creates the Keystore key pair if it is not already present.
     *
     * <p>The private half requires a strong biometric. Device credential is deliberately not
     * accepted, so a PIN or pattern cannot stand in for a fingerprint. StrongBox is requested and
     * quietly dropped if the hardware lacks it.
     */
    public static void ensureKeyPair() throws GeneralSecurityException, IOException {
        KeyStore keyStore = KeyStore.getInstance(KEYSTORE);
        keyStore.load(null);
        if (keyStore.containsAlias(KEY_ALIAS)) return;

        // Walk hardware and key size together, best first. Note the catch includes
        // ProviderException: Keystore reports an unsupported key size through it, and it extends
        // RuntimeException rather than GeneralSecurityException, so catching only the latter
        // silently skipped every fallback and left backups without a device key.
        Exception lastFailure = null;
        for (boolean strongBox : new boolean[] {true, false}) {
            for (int keySize : KEY_SIZES) {
                try {
                    generateKeyPair(strongBox, keySize);
                    Log.i(TAG, "Backup key: RSA-%d strongbox=%b", keySize, strongBox);
                    return;
                } catch (GeneralSecurityException | java.security.ProviderException e) {
                    lastFailure = e;
                }
            }
        }
        throw new GeneralSecurityException(
                "No usable Keystore key size; backups will be password-only", lastFailure);
    }

    private static void generateKeyPair(boolean strongBox, int keySize)
            throws GeneralSecurityException {
        KeyGenParameterSpec.Builder builder =
                new KeyGenParameterSpec.Builder(
                                KEY_ALIAS,
                                KeyProperties.PURPOSE_ENCRYPT | KeyProperties.PURPOSE_DECRYPT)
                        .setKeySize(keySize)
                        .setDigests(KeyProperties.DIGEST_SHA256, KeyProperties.DIGEST_SHA1)
                        .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_RSA_OAEP)
                        // Only the private half is gated; wrapping with the public half stays
                        // usable with no prompt, which is what lets backups run on app close.
                        .setUserAuthenticationRequired(true)
                        .setUserAuthenticationParameters(
                                /* timeout= */ 0, KeyProperties.AUTH_BIOMETRIC_STRONG)
                        // Enrolling a new fingerprint invalidates the key. On-device restore then
                        // needs the password, which is the correct trade: the alternative lets a
                        // coerced enrolment unlock old backups.
                        .setInvalidatedByBiometricEnrollment(true);
        if (strongBox) {
            builder.setIsStrongBoxBacked(true);
        }

        KeyPairGenerator generator = KeyPairGenerator.getInstance(KeyProperties.KEY_ALGORITHM_RSA, KEYSTORE);
        generator.initialize(builder.build());
        generator.generateKeyPair();
    }

    /** Returns the public half, or null if no key pair has been set up yet. */
    public static @Nullable PublicKey getPublicKey()
            throws GeneralSecurityException, IOException {
        KeyStore keyStore = KeyStore.getInstance(KEYSTORE);
        keyStore.load(null);
        java.security.cert.Certificate cert = keyStore.getCertificate(KEY_ALIAS);
        return cert == null ? null : cert.getPublicKey();
    }

    /**
     * Returns the biometric-gated private key.
     *
     * <p>Using it requires a {@code Cipher} authorised through {@code BiometricPrompt}; see {@link
     * #unwrapCipher}.
     */
    public static @Nullable PrivateKey getPrivateKey()
            throws GeneralSecurityException, IOException {
        KeyStore keyStore = KeyStore.getInstance(KEYSTORE);
        keyStore.load(null);
        return (PrivateKey) keyStore.getKey(KEY_ALIAS, null);
    }

    /**
     * Builds the Cipher to hand to {@code BiometricPrompt.CryptoObject}. The prompt authorises this
     * exact Cipher; nothing else can use the private key.
     */
    public static Cipher unwrapCipher(PrivateKey privateKey) throws GeneralSecurityException {
        Cipher cipher = Cipher.getInstance("RSA/ECB/OAEPPadding");
        cipher.init(Cipher.DECRYPT_MODE, privateKey, oaepParams());
        return cipher;
    }

    /**
     * OAEP with a SHA-256 digest but <b>MGF1 over SHA-1</b>.
     *
     * <p>The mismatch is deliberate and required. Wrapping runs in the default JCE provider, which
     * honours whatever MGF1 digest is asked for, while unwrapping runs inside AndroidKeyStore,
     * which uses SHA-1 for MGF1 regardless. Asking for MGF1-SHA256 therefore encrypts fine and
     * fails at decrypt time with IllegalBlockSizeException — observed on device before this was
     * pinned down. Both sides must be told SHA-1 explicitly, and the key must authorise SHA-1 as
     * well as SHA-256.
     *
     * <p>This is not a weakness: MGF1 is a mask generator, and its security does not rest on the
     * collision resistance of the hash. The OAEP digest itself stays SHA-256.
     */
    private static OAEPParameterSpec oaepParams() {
        return new OAEPParameterSpec(
                "SHA-256", "MGF1", MGF1ParameterSpec.SHA1, PSource.PSpecified.DEFAULT);
    }

    // ----------------------------------------------------------------- encrypt

    /**
     * Encrypts {@code source} into {@code dest}.
     *
     * <p>Blocking; never call on the UI thread. Requires no authentication, by design.
     *
     * @param password recovery password. Required: without it the backup would only ever be
     *     readable on this handset, which defeats the point of having one.
     * @param publicKey optional Keystore public half; when present, this device can restore with a
     *     fingerprint instead of typing the password.
     */
    public static void encrypt(
            File source, OutputStream dest, char[] password, @Nullable PublicKey publicKey)
            throws BackupCryptoException {
        PasswordKey key = deriveKeyFromPassword(password);
        try {
            encrypt(source, dest, key, publicKey);
        } finally {
            key.clear();
        }
    }

    /**
     * Encrypts {@code source} into {@code dest} using an already-stretched password key.
     *
     * <p>This is the entry point the unattended on-close job uses: it holds a {@link PasswordKey}
     * recovered from {@link BackupKeyVault} but never the password, and the archive it writes is
     * nonetheless openable anywhere with that password. Behaviour is otherwise identical to {@link
     * #encrypt(File, OutputStream, char[], PublicKey)}.
     *
     * <p>Blocking; never call on the UI thread. The caller owns {@code key} and should clear it.
     */
    public static void encrypt(
            File source, OutputStream dest, PasswordKey key, @Nullable PublicKey publicKey)
            throws BackupCryptoException {
        try (FileInputStream in = new FileInputStream(source);
                DataOutputStream out = new DataOutputStream(new BufferedOutputStream(dest))) {
            SecureRandom random = new SecureRandom();
            byte[] dataKey = new byte[DATA_KEY_LENGTH];
            random.nextBytes(dataKey);
            byte[] noncePrefix = new byte[NONCE_PREFIX_LENGTH];
            random.nextBytes(noncePrefix);

            byte[] passwordWrapped = wrapWithAes(dataKey, new SecretKeySpec(key.kek, "AES"));
            byte[] keyWrapped = publicKey == null ? new byte[0] : wrapWithPublicKey(dataKey, publicKey);

            out.write(MAGIC);
            out.writeInt(FORMAT_VERSION);
            out.writeInt(CHUNK_SIZE);
            out.write(noncePrefix);
            out.writeInt(key.iterations);
            out.write(key.salt);
            out.writeInt(passwordWrapped.length);
            out.write(passwordWrapped);
            out.writeInt(keyWrapped.length);
            if (keyWrapped.length > 0) out.write(keyWrapped);

            writeChunks(in, out, dataKey, noncePrefix);
            java.util.Arrays.fill(dataKey, (byte) 0);
        } catch (IOException | GeneralSecurityException e) {
            throw new BackupCryptoException("Could not encrypt the backup.", e);
        }
    }

    private static void writeChunks(
            FileInputStream in, DataOutputStream out, byte[] dataKey, byte[] noncePrefix)
            throws IOException, GeneralSecurityException {
        SecretKey key = new SecretKeySpec(dataKey, "AES");
        byte[] plain = new byte[CHUNK_SIZE];
        long counter = 0;
        int read;
        while ((read = in.read(plain)) != -1) {
            Cipher cipher = Cipher.getInstance("AES/GCM/NoPadding");
            cipher.init(
                    Cipher.ENCRYPT_MODE,
                    key,
                    new GCMParameterSpec(GCM_TAG_BITS, nonceFor(noncePrefix, counter)));
            byte[] chunk = cipher.doFinal(plain, 0, read);
            out.writeInt(chunk.length);
            out.write(chunk);
            counter++;
        }
        out.writeInt(-1); // Terminator: distinguishes a complete archive from a truncated one.
    }

    // ----------------------------------------------------------------- decrypt

    /**
     * Decrypts using the recovery password. Works on any device, which is the point of it.
     *
     * <p>Blocking; never call on the UI thread. The derived key is discarded on return: importing a
     * backup never leaves a key behind.
     */
    public static void decryptWithPassword(InputStream source, File dest, char[] password)
            throws BackupCryptoException {
        try (DataInputStream in = new DataInputStream(new BufferedInputStream(source));
                FileOutputStream out = new FileOutputStream(dest)) {
            Header header = readHeader(in);
            SecretKey kek = deriveKey(password, header.salt, header.iterations);
            byte[] dataKey = unwrapWithAes(header.passwordWrapped, kek);
            readChunks(in, out, dataKey, header.noncePrefix);
            java.util.Arrays.fill(dataKey, (byte) 0);
        } catch (IOException | GeneralSecurityException e) {
            throw new BackupCryptoException(
                    "Could not decrypt the backup. Wrong password, or the file is damaged.", e);
        }
    }

    /**
     * Decrypts using an already-stretched password key rather than a typed password.
     *
     * <p>For unattended work that has to read its own archives back — retention, which must know
     * which chunks a surviving snapshot still references, and has nobody to prompt.
     *
     * <p>Only works on an archive written under the same enrolment: the key encrypts nothing by
     * itself, it is the output of PBKDF2 over a specific salt and iteration count, so a file whose
     * header names different ones needs the password itself. That case is reported rather than
     * guessed at, because the alternative — treating "cannot read" as "references nothing" — would
     * collect chunks that snapshot still needs.
     */
    public static void decryptWithStoredKey(InputStream source, File dest, PasswordKey key)
            throws BackupCryptoException {
        try (DataInputStream in = new DataInputStream(new BufferedInputStream(source));
                FileOutputStream out = new FileOutputStream(dest)) {
            Header header = readHeader(in);
            if (header.iterations != key.iterations
                    || !java.util.Arrays.equals(header.salt, key.salt)) {
                throw new BackupCryptoException(
                        "This archive was written under a different password enrolment.", null);
            }
            byte[] dataKey = unwrapWithAes(header.passwordWrapped, new SecretKeySpec(key.kek, "AES"));
            readChunks(in, out, dataKey, header.noncePrefix);
            java.util.Arrays.fill(dataKey, (byte) 0);
        } catch (IOException | GeneralSecurityException e) {
            throw new BackupCryptoException("Could not decrypt the archive.", e);
        }
    }

    /**
     * Decrypts using a Cipher already authorised by {@code BiometricPrompt}.
     *
     * <p>Blocking; never call on the UI thread. The unwrapped key is discarded on return.
     */
    public static void decryptWithBiometricCipher(
            InputStream source, File dest, Cipher authorised) throws BackupCryptoException {
        try (DataInputStream in = new DataInputStream(new BufferedInputStream(source));
                FileOutputStream out = new FileOutputStream(dest)) {
            Header header = readHeader(in);
            if (header.keyWrapped.length == 0) {
                throw new BackupCryptoException(
                        "This backup carries no device key; restore it with the password.", null);
            }
            byte[] dataKey = authorised.doFinal(header.keyWrapped);
            readChunks(in, out, dataKey, header.noncePrefix);
            java.util.Arrays.fill(dataKey, (byte) 0);
        } catch (IOException | GeneralSecurityException e) {
            throw new BackupCryptoException("Could not decrypt the backup on this device.", e);
        }
    }

    private static void readChunks(
            DataInputStream in, FileOutputStream out, byte[] dataKey, byte[] noncePrefix)
            throws IOException, GeneralSecurityException, BackupCryptoException {
        SecretKey key = new SecretKeySpec(dataKey, "AES");
        long counter = 0;
        while (true) {
            int length = in.readInt();
            if (length == -1) return; // Clean end of archive.
            if (length <= 0 || length > CHUNK_SIZE + 64) {
                throw new BackupCryptoException("Backup is corrupt: bad chunk length.", null);
            }
            byte[] chunk = new byte[length];
            in.readFully(chunk);
            Cipher cipher = Cipher.getInstance("AES/GCM/NoPadding");
            cipher.init(
                    Cipher.DECRYPT_MODE,
                    key,
                    new GCMParameterSpec(GCM_TAG_BITS, nonceFor(noncePrefix, counter)));
            out.write(cipher.doFinal(chunk));
            counter++;
        }
    }

    // ------------------------------------------------------------------ header

    private static class Header {
        int iterations;
        byte[] salt = new byte[0];
        byte[] noncePrefix = new byte[0];
        byte[] passwordWrapped = new byte[0];
        byte[] keyWrapped = new byte[0];
    }

    private static Header readHeader(DataInputStream in)
            throws IOException, BackupCryptoException {
        byte[] magic = new byte[MAGIC.length];
        in.readFully(magic);
        if (!java.util.Arrays.equals(magic, MAGIC)) {
            throw new BackupCryptoException("Not a Saulium backup file.", null);
        }
        int version = in.readInt();
        if (version != FORMAT_VERSION) {
            throw new BackupCryptoException(
                    "Backup was written by a newer version of the browser.", null);
        }
        in.readInt(); // Chunk size, informational; chunks carry their own lengths.

        Header header = new Header();
        header.noncePrefix = new byte[NONCE_PREFIX_LENGTH];
        in.readFully(header.noncePrefix);
        header.iterations = in.readInt();
        header.salt = new byte[SALT_LENGTH];
        in.readFully(header.salt);
        header.passwordWrapped = new byte[in.readInt()];
        in.readFully(header.passwordWrapped);
        header.keyWrapped = new byte[in.readInt()];
        if (header.keyWrapped.length > 0) in.readFully(header.keyWrapped);
        return header;
    }

    // ------------------------------------------------------------------- wraps

    private static SecretKey deriveKey(char[] password, byte[] salt, int iterations)
            throws GeneralSecurityException {
        SecretKeyFactory factory = SecretKeyFactory.getInstance("PBKDF2WithHmacSHA256");
        PBEKeySpec spec = new PBEKeySpec(password, salt, iterations, DATA_KEY_LENGTH * 8);
        try {
            return new SecretKeySpec(factory.generateSecret(spec).getEncoded(), "AES");
        } finally {
            spec.clearPassword();
        }
    }

    /**
     * Seals {@code plaintext} under {@code kek} as {@code nonce || ciphertext}.
     *
     * <p>The nonce is chosen here, which is fine for an ordinary JCE key. A key held in
     * AndroidKeyStore refuses a caller-supplied IV outright, so {@link BackupKeyVault} generates
     * its own sealing rather than calling this.
     */
    private static byte[] wrapWithAes(byte[] plaintext, SecretKey kek)
            throws GeneralSecurityException {
        Cipher cipher = Cipher.getInstance("AES/GCM/NoPadding");
        byte[] nonce = new byte[NONCE_LENGTH];
        new SecureRandom().nextBytes(nonce);
        cipher.init(Cipher.ENCRYPT_MODE, kek, new GCMParameterSpec(GCM_TAG_BITS, nonce));
        byte[] sealed = cipher.doFinal(plaintext);
        byte[] out = new byte[nonce.length + sealed.length];
        System.arraycopy(nonce, 0, out, 0, nonce.length);
        System.arraycopy(sealed, 0, out, nonce.length, sealed.length);
        return out;
    }

    private static byte[] unwrapWithAes(byte[] wrapped, SecretKey kek)
            throws GeneralSecurityException {
        byte[] nonce = java.util.Arrays.copyOfRange(wrapped, 0, NONCE_LENGTH);
        byte[] sealed = java.util.Arrays.copyOfRange(wrapped, NONCE_LENGTH, wrapped.length);
        Cipher cipher = Cipher.getInstance("AES/GCM/NoPadding");
        cipher.init(Cipher.DECRYPT_MODE, kek, new GCMParameterSpec(GCM_TAG_BITS, nonce));
        return cipher.doFinal(sealed);
    }

    private static byte[] wrapWithPublicKey(byte[] dataKey, PublicKey publicKey)
            throws GeneralSecurityException {
        Cipher cipher = Cipher.getInstance("RSA/ECB/OAEPPadding");
        cipher.init(Cipher.ENCRYPT_MODE, publicKey, oaepParams());
        return cipher.doFinal(dataKey);
    }

    /** Nonce is prefix plus chunk counter, so no two chunks share one under the same key. */
    private static byte[] nonceFor(byte[] prefix, long counter) {
        byte[] nonce = new byte[NONCE_LENGTH];
        System.arraycopy(prefix, 0, nonce, 0, NONCE_PREFIX_LENGTH);
        for (int i = 0; i < 8; i++) {
            nonce[NONCE_PREFIX_LENGTH + i] = (byte) (counter >>> (8 * (7 - i)));
        }
        return nonce;
    }
}
