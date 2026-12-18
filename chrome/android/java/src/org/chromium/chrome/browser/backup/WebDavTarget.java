// Copyright 2026 The Ultimatum Authors
// Use of this source code is governed by a BSD-style license that can be
// found in the LICENSE file.

package org.chromium.chrome.browser.backup;

import android.util.Base64;

import org.chromium.base.Log;
import org.chromium.build.annotations.NullMarked;

import java.io.BufferedInputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.net.URLEncoder;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

/**
 * Stores backups on a WebDAV server, which is how a Nextcloud, ownCloud or plain Apache box is
 * reached without any vendor SDK.
 *
 * <p>Chosen as the first transport deliberately: it is ordinary HTTP with basic auth, so it needs
 * no OAuth dance, no signing, and no third-party dependency — which makes it the shortest path to
 * proving the whole pipeline end to end.
 *
 * <p>Everything blocks. Never call it on the UI thread.
 */
@NullMarked
public class WebDavTarget implements BackupTarget {
    private static final String TAG = "WebDavTarget";
    private static final int TIMEOUT_MS = 30_000;

    private final String mBaseUrl;
    private final String mAuthHeader;

    /**
     * @param baseUrl collection that holds the backups, e.g. {@code
     *     https://cloud.example.com/remote.php/dav/files/me/backups}. A trailing slash is optional.
     */
    public WebDavTarget(String baseUrl, String username, String password) {
        mBaseUrl = baseUrl.endsWith("/") ? baseUrl.substring(0, baseUrl.length() - 1) : baseUrl;
        String credentials = username + ":" + password;
        mAuthHeader =
                "Basic " + Base64.encodeToString(credentials.getBytes(), Base64.NO_WRAP);
    }

    @Override
    public String displayName() {
        try {
            return "WebDAV (" + new URL(mBaseUrl).getHost() + ")";
        } catch (IOException e) {
            return "WebDAV";
        }
    }

    @Override
    public void checkAccess() throws IOException {
        HttpURLConnection connection = open(mBaseUrl + "/", "PROPFIND");
        connection.setRequestProperty("Depth", "0");
        try {
            int status = connection.getResponseCode();
            // 207 is the WebDAV multi-status success; 200 is accepted for servers that simplify.
            if (status != 207 && status != 200) {
                throw new IOException(describe(status, connection));
            }
        } finally {
            connection.disconnect();
        }
    }

    @Override
    public void ensureFolder(String subPath) throws IOException {
        // Each level in turn: WebDAV will not create intermediate collections, so asking for
        // backups/2026-08-16 before backups exists simply fails.
        mkcol(mBaseUrl);
        StringBuilder walked = new StringBuilder();
        for (String segment : subPath.split("/")) {
            if (segment.isEmpty()) continue;
            walked.append(walked.length() == 0 ? "" : "/").append(segment);
            mkcol(url(walked.toString()));
        }
    }

    private void mkcol(String target) throws IOException {
        HttpURLConnection connection = open(target, "MKCOL");
        try {
            int status = connection.getResponseCode();
            // 201 created; 405 means it is already a collection, which is the normal case on every
            // run after the first. Anything else is a real problem worth surfacing now rather than
            // as a puzzling upload failure later.
            if (status != 201 && status != 405 && status != 301 && status != 200) {
                throw new IOException("Could not create the backup folder: "
                        + describe(status, connection));
            }
        } finally {
            connection.disconnect();
        }
    }

    @Override
    public void upload(String name, File file) throws IOException {
        upload(name, file, written -> {});
    }

    @Override
    public void upload(String name, File file, BytesWritten sink) throws IOException {
        HttpURLConnection connection = open(url(name), "PUT");
        connection.setDoOutput(true);
        connection.setFixedLengthStreamingMode(file.length());
        connection.setRequestProperty("Content-Type", "application/octet-stream");
        try (InputStream in = new BufferedInputStream(new FileInputStream(file));
                OutputStream out = connection.getOutputStream()) {
            byte[] buffer = new byte[64 * 1024];
            long written = 0;
            int read;
            while ((read = in.read(buffer)) != -1) {
                out.write(buffer, 0, read);
                written += read;
                sink.onBytes(written);
            }
        } finally {
            // Reading the status is what actually completes the request.
            int status = connection.getResponseCode();
            boolean created = status == 200 || status == 201 || status == 204;
            connection.disconnect();
            if (!created) throw new IOException(describe(status, connection));
        }
    }

    /**
     * Lists objects, walking one level into the dated folders.
     *
     * <p>Two levels by hand rather than {@code Depth: infinity}, which Nextcloud and most other
     * servers refuse by default. Entries come back with their folder attached — {@code
     * 2026-08-16/c_ab} — because that is the name every other method here takes.
     *
     * <p>Objects sitting directly in the root are still reported, so a store written before dated
     * folders existed keeps working.
     */
    @Override
    public List<Entry> list() throws IOException {
        String rootBody = propfind(mBaseUrl + "/");
        List<Entry> entries = new ArrayList<>(parseListing(rootBody));
        for (String folder : parseCollections(rootBody)) {
            for (Entry entry : parseListing(propfind(url(folder) + "/"))) {
                entries.add(new Entry(folder + "/" + entry.name, entry.bytes, entry.modifiedMillis));
            }
        }
        return entries;
    }

    // Connection reuse was tried here and reverted. Replacing disconnect() with a drain-and-pool
    // left okhttp's state machine inconsistent — a successful PUT leaves its response body unread,
    // the socket returns to the pool in that state, and the next thread to take it dies with
    // "IllegalStateException: state: 2" inside getResponseCode(). Concurrency made that certain
    // rather than intermittent. Doing it properly means draining the response body on every path,
    // success included; until that is written and tested, disconnect() is the correct behaviour and
    // the cost is one handshake per object.

    private String propfind(String target) throws IOException {
        HttpURLConnection connection = open(target, "PROPFIND");
        connection.setRequestProperty("Depth", "1");
        try {
            int status = connection.getResponseCode();
            if (status != 207 && status != 200) throw new IOException(describe(status, connection));
            return readAll(connection.getInputStream());
        } finally {
            connection.disconnect();
        }
    }

    /** Names of collections inside the listed one, excluding the collection itself. */
    private List<String> parseCollections(String xml) {
        List<String> folders = new ArrayList<>();
        String self = mBaseUrl.substring(mBaseUrl.lastIndexOf('/') + 1);
        for (String response : xml.split("(?i)<[a-z0-9]*:?response[ >]")) {
            String href = between(response, "href");
            if (href == null) continue;
            if (!response.contains(":collection") && !response.contains("<collection")) continue;
            String trimmed = href.endsWith("/") ? href.substring(0, href.length() - 1) : href;
            String name = decode(trimmed.substring(trimmed.lastIndexOf('/') + 1));
            // The listed collection reports itself; including it would recurse into the root again.
            if (name.isEmpty() || name.equals(decode(self))) continue;
            folders.add(name);
        }
        return folders;
    }

    /**
     * Pulls hrefs and sizes out of a PROPFIND multistatus.
     *
     * <p>Deliberately a scan rather than an XML parse: the response is machine-generated, we only
     * need two fields, and a namespace-aware parse would be far more code for no benefit here.
     */
    private List<Entry> parseListing(String xml) {
        List<Entry> entries = new ArrayList<>();
        String[] responses = xml.split("(?i)<[a-z0-9]*:?response[ >]");
        for (String response : responses) {
            String href = between(response, "href");
            if (href == null) continue;
            // Skip directories by resource type rather than by a trailing slash: servers are
            // inconsistent about the slash, and the collection being listed came back without one.
            if (response.contains(":collection") || response.contains("<collection")) continue;
            String name = href.substring(href.lastIndexOf('/') + 1);
            if (name.isEmpty()) continue;
            long size = 0;
            String length = between(response, "getcontentlength");
            if (length != null) {
                try {
                    size = Long.parseLong(length.trim());
                } catch (NumberFormatException ignored) {
                    // Server omitted or malformed the length; the name still matters.
                }
            }
            entries.add(new Entry(decode(name), size, 0));
        }
        return entries;
    }

    private static String decode(String value) {
        try {
            return java.net.URLDecoder.decode(value, "UTF-8");
        } catch (IOException e) {
            return value;
        }
    }

    private static String between(String haystack, String tag) {
        int start = haystack.indexOf(":" + tag + ">");
        int offset = tag.length() + 2;
        if (start == -1) {
            start = haystack.indexOf("<" + tag + ">");
            offset = tag.length() + 2;
            if (start == -1) return null;
        }
        int from = start + offset;
        int end = haystack.indexOf('<', from);
        return end == -1 ? null : haystack.substring(from, end);
    }

    @Override
    public void download(String name, File dest) throws IOException {
        HttpURLConnection connection = open(url(name), "GET");
        try {
            int status = connection.getResponseCode();
            if (status != 200) throw new IOException(describe(status, connection));
            try (InputStream in = new BufferedInputStream(connection.getInputStream());
                    OutputStream out = new FileOutputStream(dest)) {
                copy(in, out);
            }
        } finally {
            connection.disconnect();
        }
    }

    @Override
    public void delete(String name) throws IOException {
        HttpURLConnection connection = open(url(name), "DELETE");
        try {
            int status = connection.getResponseCode();
            if (status != 200 && status != 204 && status != 404) {
                throw new IOException(describe(status, connection));
            }
        } finally {
            connection.disconnect();
        }
    }

    // ----------------------------------------------------------------- plumbing

    private HttpURLConnection open(String url, String method) throws IOException {
        HttpURLConnection connection = (HttpURLConnection) new URL(url).openConnection();
        setMethod(connection, method);
        connection.setConnectTimeout(TIMEOUT_MS);
        connection.setReadTimeout(TIMEOUT_MS);
        connection.setRequestProperty("Authorization", mAuthHeader);
        return connection;
    }

    /**
     * Sets the HTTP method, falling back to reflection for WebDAV verbs.
     *
     * <p>{@link HttpURLConnection#setRequestMethod} validates against a fixed list that does not
     * include PROPFIND or MKCOL, and throws before any request is made. The field behind it accepts
     * anything, and the server never sees the difference. Ugly, but the alternative is hand-rolling
     * HTTP over a socket for the sake of one verb.
     */
    private static void setMethod(HttpURLConnection connection, String method) throws IOException {
        try {
            connection.setRequestMethod(method);
            return;
        } catch (java.net.ProtocolException e) {
            // Fall through to the reflective route.
        }
        Class<?> type = connection.getClass();
        while (type != null) {
            try {
                java.lang.reflect.Field field = type.getDeclaredField("method");
                field.setAccessible(true);
                field.set(connection, method);
                return;
            } catch (NoSuchFieldException e) {
                // Some implementations wrap another connection; follow the delegate.
                try {
                    java.lang.reflect.Field delegate = type.getDeclaredField("delegate");
                    delegate.setAccessible(true);
                    Object inner = delegate.get(connection);
                    if (inner instanceof HttpURLConnection) {
                        setMethod((HttpURLConnection) inner, method);
                        return;
                    }
                } catch (ReflectiveOperationException ignored) {
                    // Keep walking up.
                }
                type = type.getSuperclass();
            } catch (ReflectiveOperationException e) {
                throw new IOException("Cannot issue " + method + " on this platform", e);
            }
        }
        throw new IOException("Cannot issue " + method + " on this platform");
    }

    /**
     * Builds an object URL, encoding each path segment separately.
     *
     * <p>Names now carry a dated folder — {@code 2026-08-16/c_ab} — and encoding the whole string
     * would turn the separator into {@code %2F}, asking the server for one oddly-named file in the
     * root instead of a file in a folder.
     */
    private String url(String name) throws IOException {
        StringBuilder path = new StringBuilder(mBaseUrl);
        for (String segment : name.split("/")) {
            if (segment.isEmpty()) continue;
            path.append('/').append(URLEncoder.encode(segment, "UTF-8").replace("+", "%20"));
        }
        return path.toString();
    }

    /** Keeps the password out of any message that might reach a log or the screen. */
    private static String describe(int status, HttpURLConnection connection) {
        String message;
        try {
            message = connection.getResponseMessage();
        } catch (IOException e) {
            message = "";
        }
        return String.format(Locale.US, "WebDAV server returned %d %s", status, message);
    }

    private static void copy(InputStream in, OutputStream out) throws IOException {
        byte[] buffer = new byte[1 << 16];
        int read;
        while ((read = in.read(buffer)) != -1) {
            out.write(buffer, 0, read);
        }
    }

    private static String readAll(InputStream in) throws IOException {
        java.io.ByteArrayOutputStream buffer = new java.io.ByteArrayOutputStream();
        copy(in, buffer);
        return buffer.toString("UTF-8");
    }
}
