// Copyright 2026 The Ultimatum Authors
// Use of this source code is governed by a BSD-style license that can be
// found in the LICENSE file.

package org.chromium.chrome.browser.backup;

import org.chromium.build.annotations.NullMarked;

import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.security.GeneralSecurityException;
import java.security.MessageDigest;

import javax.crypto.Cipher;
import javax.crypto.CipherInputStream;
import javax.crypto.CipherOutputStream;
import javax.crypto.Mac;
import javax.crypto.spec.GCMParameterSpec;
import javax.crypto.spec.SecretKeySpec;

/**
 * Names and encrypts the deduplicated file contents a snapshot is built from.
 *
 * <h2>Why the encryption is deterministic</h2>
 *
 * <p>Dedup only helps if the device can tell what the destination already holds without keeping a
 * local index — an index is lost the moment app data is cleared, and is wrong the moment a second
 * device writes to the same store. So the destination is content-addressed: identical file contents
 * must always produce the identical object, which rules out a random key or nonce per upload.
 *
 * <p>Each chunk therefore gets a key derived from what it contains: {@code HMAC(storeKey,
 * "chunk-key" || contentHash)}. Because every distinct content has a distinct key, a fixed nonce is
 * safe — the dangerous case for GCM is one key with a repeated nonce over different plaintexts, and
 * that cannot arise here. Identical content re-encrypts to identical bytes, which is exactly the
 * property dedup needs.
 *
 * <p>The object name is {@code HMAC(storeKey, "chunk-id" || contentHash)} rather than the hash
 * itself. Both name the content, but the bare hash would let whoever holds the server test a guess:
 * hash a candidate file, look for it, and learn whether the user has it. Running it through the
 * store key leaves the server with opaque identifiers.
 *
 * <p>The trade convergent encryption always makes, stated plainly: someone who holds both the store
 * key and a candidate file can confirm that file is present. For a personal backup that is a fair
 * price for turning a 439 MB upload into a few megabytes. Nobody without the key learns anything.
 */
@NullMarked
public final class ChunkStore {
    /** Object name prefix for chunks. Flat namespace: no target needs to create directories. */
    public static final String CHUNK_PREFIX = "c_";

    /** Object name prefix for snapshot manifests. */
    public static final String MANIFEST_PREFIX = "m_";

    private static final String HMAC = "HmacSHA256";
    private static final int GCM_TAG_BITS = 128;

    /**
     * Fixed nonce. Safe only because every chunk has its own key; see the class comment. Do not
     * reuse this pattern anywhere a key covers more than one plaintext.
     */
    private static final byte[] FIXED_NONCE = new byte[12];

    private static final int BUFFER = 1 << 16;

    /** Length of the store key, and of the copy carried in each manifest. */
    public static final int STORE_KEY_LENGTH = 32;

    private final byte[] mStoreKey;

    private ChunkStore(byte[] storeKey) {
        mStoreKey = storeKey;
    }

    /**
     * Derives the store key from the stretched recovery password, which both the attended and the
     * unattended paths already hold. Nothing extra needs backing up.
     */
    public static ChunkStore fromPasswordKey(BackupCrypto.PasswordKey passwordKey)
            throws GeneralSecurityException {
        return new ChunkStore(
                hmac(
                        passwordKey.kek,
                        "saulium-chunk-store-v1".getBytes(
                                java.nio.charset.StandardCharsets.UTF_8)));
    }

    /**
     * Rebuilds the store from a key recovered elsewhere.
     *
     * <p>Needed because a fingerprint restore never sees the password: the device wrap yields the
     * manifest's contents but not the password key the store key is derived from. Each manifest
     * therefore carries a copy of the store key inside its encrypted payload, and this is how that
     * copy is used.
     */
    public static ChunkStore fromStoreKey(byte[] storeKey) {
        if (storeKey.length != STORE_KEY_LENGTH) {
            throw new IllegalArgumentException("Store key must be " + STORE_KEY_LENGTH + " bytes");
        }
        return new ChunkStore(storeKey.clone());
    }

    /** The store key, for embedding in a manifest. Treat as secret. */
    public byte[] storeKey() {
        return mStoreKey.clone();
    }

    /** SHA-256 of a file's contents. Streams, so a large file costs no extra memory. */
    public static byte[] hashOf(File file) throws IOException {
        MessageDigest digest;
        try {
            digest = MessageDigest.getInstance("SHA-256");
        } catch (GeneralSecurityException e) {
            throw new IOException("SHA-256 unavailable", e);
        }
        byte[] buffer = new byte[BUFFER];
        try (FileInputStream in = new FileInputStream(file)) {
            int read;
            while ((read = in.read(buffer)) != -1) digest.update(buffer, 0, read);
        }
        return digest.digest();
    }

    /** Destination object name for the given content. */
    public String idFor(byte[] contentHash) throws GeneralSecurityException {
        return CHUNK_PREFIX + hex(hmac(mStoreKey, concat("chunk-id", contentHash)));
    }

    private byte[] keyFor(byte[] contentHash) throws GeneralSecurityException {
        return hmac(mStoreKey, concat("chunk-key", contentHash));
    }

    /** Encrypts {@code source} into {@code dest}, ready to upload. */
    public void encrypt(File source, File dest, byte[] contentHash)
            throws IOException, GeneralSecurityException {
        Cipher cipher = Cipher.getInstance("AES/GCM/NoPadding");
        cipher.init(
                Cipher.ENCRYPT_MODE,
                new SecretKeySpec(keyFor(contentHash), "AES"),
                new GCMParameterSpec(GCM_TAG_BITS, FIXED_NONCE));
        try (InputStream in = new FileInputStream(source);
                OutputStream out = new CipherOutputStream(new FileOutputStream(dest), cipher)) {
            copy(in, out);
        }
    }

    /**
     * Decrypts a downloaded chunk into {@code dest} and checks it really is what was asked for.
     *
     * <p>The hash is re-checked rather than trusted. GCM already rejects tampering, but the check
     * also catches the store handing back the wrong object under the right name — a silent
     * corruption that would otherwise be written into the restored profile.
     */
    public void decrypt(File source, File dest, byte[] contentHash)
            throws IOException, GeneralSecurityException {
        Cipher cipher = Cipher.getInstance("AES/GCM/NoPadding");
        cipher.init(
                Cipher.DECRYPT_MODE,
                new SecretKeySpec(keyFor(contentHash), "AES"),
                new GCMParameterSpec(GCM_TAG_BITS, FIXED_NONCE));
        try (InputStream in = new CipherInputStream(new FileInputStream(source), cipher);
                OutputStream out = new FileOutputStream(dest)) {
            copy(in, out);
        }
        if (!MessageDigest.isEqual(hashOf(dest), contentHash)) {
            throw new IOException("Restored chunk does not match the hash the manifest recorded.");
        }
    }

    // ------------------------------------------------------------------ utils

    private static byte[] hmac(byte[] key, byte[] data) throws GeneralSecurityException {
        Mac mac = Mac.getInstance(HMAC);
        mac.init(new SecretKeySpec(key, HMAC));
        return mac.doFinal(data);
    }

    private static byte[] concat(String label, byte[] tail) {
        byte[] head = label.getBytes(java.nio.charset.StandardCharsets.UTF_8);
        byte[] out = new byte[head.length + tail.length];
        System.arraycopy(head, 0, out, 0, head.length);
        System.arraycopy(tail, 0, out, head.length, tail.length);
        return out;
    }

    private static String hex(byte[] bytes) {
        StringBuilder builder = new StringBuilder(bytes.length * 2);
        for (byte b : bytes) {
            builder.append(Character.forDigit((b >> 4) & 0xF, 16));
            builder.append(Character.forDigit(b & 0xF, 16));
        }
        return builder.toString();
    }

    private static void copy(InputStream in, OutputStream out) throws IOException {
        byte[] buffer = new byte[BUFFER];
        int read;
        while ((read = in.read(buffer)) != -1) out.write(buffer, 0, read);
    }
}
