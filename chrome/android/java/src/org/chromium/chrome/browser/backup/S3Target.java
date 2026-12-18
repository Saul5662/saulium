// Copyright 2026 The Ultimatum Authors
// Use of this source code is governed by a BSD-style license that can be
// found in the LICENSE file.

package org.chromium.chrome.browser.backup;

import org.chromium.build.annotations.NullMarked;

import java.io.BufferedInputStream;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.net.URLEncoder;
import java.security.MessageDigest;
import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Date;
import java.util.List;
import java.util.Locale;
import java.util.TimeZone;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;

/**
 * Stores backups in an S3-compatible bucket.
 *
 * <p>One implementation covers Backblaze B2, Cloudflare R2, MinIO, Wasabi and AWS itself, which is
 * why it is worth doing before any vendor-specific cloud: it reaches both hosted storage and a
 * self-hosted box with the same code.
 *
 * <p>Requests are signed with SigV4 by hand rather than through the AWS SDK — the SDK is a large
 * dependency for four HTTP verbs, and vendoring it would add real rebase surface.
 *
 * <p>Everything blocks. Never call it on the UI thread.
 */
@NullMarked
public class S3Target implements BackupTarget {
    private static final String ALGORITHM = "AWS4-HMAC-SHA256";
    private static final String SERVICE = "s3";
    private static final int TIMEOUT_MS = 30_000;

    /**
     * Sending an unsigned payload avoids hashing a 400 MB file before it can be uploaded, which
     * would mean reading the whole archive twice. The transport is what protects it; use HTTPS
     * anywhere but a loopback test server.
     */
    private static final String UNSIGNED_PAYLOAD = "UNSIGNED-PAYLOAD";

    private static final String EMPTY_SHA256 =
            "e3b0c44298fc1c149afbf4c8996fb92427ae41e4649b934ca495991b7852b855";

    private final String mEndpoint;
    private final String mRegion;
    private final String mBucket;
    private final String mPrefix;
    private final String mAccessKey;
    private final String mSecretKey;
    private final boolean mPathStyle;

    /**
     * @param endpoint scheme and host, e.g. {@code https://s3.eu-west-2.amazonaws.com} or {@code
     *     http://127.0.0.1:9900}.
     * @param pathStyle put the bucket in the path rather than the hostname. Required by MinIO and
     *     by any endpoint whose TLS certificate does not cover bucket subdomains.
     */
    public S3Target(
            String endpoint,
            String region,
            String bucket,
            String accessKey,
            String secretKey,
            String prefix,
            boolean pathStyle) {
        mEndpoint = endpoint.endsWith("/") ? endpoint.substring(0, endpoint.length() - 1) : endpoint;
        mRegion = region;
        mBucket = bucket;
        mAccessKey = accessKey;
        mSecretKey = secretKey;
        // Object stores have no folders, so the "folder" is simply a key prefix. Normalised here so
        // every call site can concatenate without worrying about stray slashes.
        String trimmed = prefix == null ? "" : prefix.replaceAll("^/+|/+$", "");
        mPrefix = trimmed.isEmpty() ? "" : trimmed + "/";
        mPathStyle = pathStyle;
    }

    @Override
    public String displayName() {
        return "S3 (" + mBucket + ")";
    }

    @Override
    public void checkAccess() throws IOException {
        // Listing with max-keys=0 proves the endpoint, credentials, region and bucket all line up
        // without transferring anything.
        request("GET", "", "list-type=2&max-keys=0", null, 0, null);
    }

    @Override
    public void upload(String name, File file) throws IOException {
        try (InputStream in = new BufferedInputStream(new FileInputStream(file))) {
            request("PUT", mPrefix + name, "", in, file.length(), null);
        }
    }

    @Override
    public List<Entry> list() throws IOException {
        ByteArrayOutputStream body = new ByteArrayOutputStream();
        request("GET", "", "list-type=2" + (mPrefix.isEmpty() ? "" : "&prefix=" + encode(mPrefix)),
                null, 0, body);
        return parseListing(body.toString("UTF-8"));
    }

    @Override
    public void download(String name, File dest) throws IOException {
        try (OutputStream out = new FileOutputStream(dest)) {
            request("GET", mPrefix + name, "", null, 0, out);
        }
    }

    @Override
    public void delete(String name) throws IOException {
        request("DELETE", mPrefix + name, "", null, 0, null);
    }

    /** Pulls keys and sizes out of a ListObjectsV2 response. */
    private List<Entry> parseListing(String xml) {
        List<Entry> entries = new ArrayList<>();
        for (String chunk : xml.split("<Contents>")) {
            String key = tag(chunk, "Key");
            if (key == null) continue;
            // Callers deal in plain names; the prefix is this class's business alone.
            if (!mPrefix.isEmpty()) {
                if (!key.startsWith(mPrefix)) continue;
                key = key.substring(mPrefix.length());
            }
            if (key.isEmpty()) continue;
            long size = 0;
            String sizeText = tag(chunk, "Size");
            if (sizeText != null) {
                try {
                    size = Long.parseLong(sizeText.trim());
                } catch (NumberFormatException ignored) {
                    // Keep the entry; the name is what retention needs.
                }
            }
            entries.add(new Entry(key, size, 0));
        }
        return entries;
    }

    private static String tag(String haystack, String name) {
        int start = haystack.indexOf("<" + name + ">");
        if (start == -1) return null;
        int from = start + name.length() + 2;
        int end = haystack.indexOf("</" + name + ">", from);
        return end == -1 ? null : haystack.substring(from, end);
    }

    // ------------------------------------------------------------------ signing

    private void request(
            String method,
            String key,
            String query,
            InputStream body,
            long bodyLength,
            OutputStream sink)
            throws IOException {
        String path = mPathStyle ? "/" + mBucket + (key.isEmpty() ? "/" : "/" + key)
                                 : (key.isEmpty() ? "/" : "/" + key);
        String canonicalUri = encodePath(path);

        URL url = new URL(mEndpoint + canonicalUri + (query.isEmpty() ? "" : "?" + query));
        String host = url.getHost() + (url.getPort() == -1 ? "" : ":" + url.getPort());

        SimpleDateFormat stampFormat = new SimpleDateFormat("yyyyMMdd'T'HHmmss'Z'", Locale.US);
        SimpleDateFormat dateFormat = new SimpleDateFormat("yyyyMMdd", Locale.US);
        stampFormat.setTimeZone(TimeZone.getTimeZone("UTC"));
        dateFormat.setTimeZone(TimeZone.getTimeZone("UTC"));
        Date now = new Date();
        String stamp = stampFormat.format(now);
        String date = dateFormat.format(now);

        String payloadHash = body == null ? EMPTY_SHA256 : UNSIGNED_PAYLOAD;
        String canonicalHeaders =
                "host:" + host + "\n"
                        + "x-amz-content-sha256:" + payloadHash + "\n"
                        + "x-amz-date:" + stamp + "\n";
        String signedHeaders = "host;x-amz-content-sha256;x-amz-date";

        String canonicalRequest =
                method + "\n"
                        + canonicalUri + "\n"
                        + canonicalQuery(query) + "\n"
                        + canonicalHeaders + "\n"
                        + signedHeaders + "\n"
                        + payloadHash;

        String scope = date + "/" + mRegion + "/" + SERVICE + "/aws4_request";
        String stringToSign =
                ALGORITHM + "\n" + stamp + "\n" + scope + "\n" + hex(sha256(canonicalRequest));

        byte[] signingKey = signingKey(date);
        String signature = hex(hmac(signingKey, stringToSign));

        HttpURLConnection connection = (HttpURLConnection) url.openConnection();
        connection.setRequestMethod(method);
        connection.setConnectTimeout(TIMEOUT_MS);
        connection.setReadTimeout(TIMEOUT_MS);
        connection.setRequestProperty("Host", host);
        connection.setRequestProperty("x-amz-date", stamp);
        connection.setRequestProperty("x-amz-content-sha256", payloadHash);
        connection.setRequestProperty(
                "Authorization",
                ALGORITHM
                        + " Credential=" + mAccessKey + "/" + scope
                        + ", SignedHeaders=" + signedHeaders
                        + ", Signature=" + signature);

        try {
            if (body != null) {
                connection.setDoOutput(true);
                connection.setFixedLengthStreamingMode(bodyLength);
                try (OutputStream out = connection.getOutputStream()) {
                    copy(body, out);
                }
            }
            int status = connection.getResponseCode();
            if (status < 200 || status >= 300) {
                throw new IOException(
                        String.format(
                                Locale.US, "S3 returned %d for %s %s", status, method, key));
            }
            if (sink != null) {
                try (InputStream in = new BufferedInputStream(connection.getInputStream())) {
                    copy(in, sink);
                }
            }
        } finally {
            connection.disconnect();
        }
    }

    private byte[] signingKey(String date) throws IOException {
        byte[] key = hmac(("AWS4" + mSecretKey).getBytes("UTF-8"), date);
        key = hmac(key, mRegion);
        key = hmac(key, SERVICE);
        return hmac(key, "aws4_request");
    }

    /** Query parameters must be sorted and encoded for the signature to match. */
    private static String canonicalQuery(String query) throws IOException {
        if (query.isEmpty()) return "";
        String[] parts = query.split("&");
        java.util.Arrays.sort(parts);
        StringBuilder out = new StringBuilder();
        for (String part : parts) {
            if (out.length() > 0) out.append('&');
            int equals = part.indexOf('=');
            if (equals == -1) {
                out.append(encode(part)).append('=');
            } else {
                out.append(encode(part.substring(0, equals)))
                        .append('=')
                        .append(encode(part.substring(equals + 1)));
            }
        }
        return out.toString();
    }

    /**
     * Encodes each path segment, leaving the separators alone.
     *
     * <p>Joins on the index rather than on whether anything has been written yet: the first segment
     * of an absolute path is empty, so the latter would swallow the leading slash and produce
     * {@code host:9900bucket}.
     */
    private static String encodePath(String path) throws IOException {
        String[] segments = path.split("/", -1);
        StringBuilder out = new StringBuilder();
        for (int i = 0; i < segments.length; i++) {
            if (i > 0) out.append('/');
            out.append(encode(segments[i]));
        }
        return out.toString();
    }

    private static String encode(String value) throws IOException {
        // URLEncoder is form encoding, which differs from AWS's rules in three places.
        return URLEncoder.encode(value, "UTF-8")
                .replace("+", "%20")
                .replace("*", "%2A")
                .replace("%7E", "~");
    }

    private static byte[] sha256(String value) throws IOException {
        try {
            return MessageDigest.getInstance("SHA-256").digest(value.getBytes("UTF-8"));
        } catch (java.security.NoSuchAlgorithmException e) {
            throw new IOException("SHA-256 unavailable", e);
        }
    }

    private static byte[] hmac(byte[] key, String data) throws IOException {
        try {
            Mac mac = Mac.getInstance("HmacSHA256");
            mac.init(new SecretKeySpec(key, "HmacSHA256"));
            return mac.doFinal(data.getBytes("UTF-8"));
        } catch (java.security.GeneralSecurityException e) {
            throw new IOException("HMAC-SHA256 unavailable", e);
        }
    }

    private static String hex(byte[] bytes) {
        StringBuilder out = new StringBuilder(bytes.length * 2);
        for (byte b : bytes) out.append(String.format(Locale.US, "%02x", b));
        return out.toString();
    }

    private static void copy(InputStream in, OutputStream out) throws IOException {
        byte[] buffer = new byte[1 << 16];
        int read;
        while ((read = in.read(buffer)) != -1) out.write(buffer, 0, read);
    }
}
