// Copyright 2026 The Ultimatum Authors
// Use of this source code is governed by a BSD-style license that can be
// found in the LICENSE file.

package org.chromium.chrome.browser.backup;

import org.chromium.build.annotations.NullMarked;
import org.chromium.build.annotations.Nullable;

import java.io.BufferedInputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

/**
 * Stores backups in Google Drive's hidden per-app folder.
 *
 * <p>Scoped to {@code drive.appdata}, so this can only ever see files it wrote itself — the user's
 * real Drive contents are unreachable even if the token leaks.
 *
 * <p>Note the quota consequence, which is easy to get wrong: {@code appDataFolder} **does** count
 * against the user's 15 GB. A real profile measured 439 MB, so retention has to be tight here in a
 * way it does not need to be on self-hosted storage.
 *
 * <p>Blocking. Never call it on the UI thread.
 */
@NullMarked
public class DriveTarget implements BackupTarget {
    private static final String FILES = "https://www.googleapis.com/drive/v3/files";
    private static final String UPLOAD =
            "https://www.googleapis.com/upload/drive/v3/files?uploadType=resumable";
    private static final int TIMEOUT_MS = 60_000;

    /** Resumable upload chunk. Must be a multiple of 256 KiB per Google's protocol. */
    private static final int CHUNK = 8 * 1024 * 1024;

    private final String mClientId;
    private final String mClientSecret;
    private final String mRefreshToken;

    private @Nullable String mAccessToken;

    public DriveTarget(String clientId, String clientSecret, String refreshToken) {
        mClientId = clientId;
        mClientSecret = clientSecret;
        mRefreshToken = refreshToken;
    }

    @Override
    public String displayName() {
        return "Google Drive (app folder)";
    }

    @Override
    public void checkAccess() throws IOException {
        // Listing the app folder proves the refresh token, the client and the scope all work,
        // without uploading anything.
        list();
    }

    @Override
    public void upload(String name, File file) throws IOException {
        String sessionUri = beginResumableUpload(name);
        long length = file.length();
        long offset = 0;
        try (InputStream in = new BufferedInputStream(new FileInputStream(file))) {
            byte[] buffer = new byte[CHUNK];
            while (offset < length) {
                int read = readFully(in, buffer);
                if (read <= 0) break;
                putChunk(sessionUri, buffer, read, offset, length);
                offset += read;
            }
        }
        if (offset != length) {
            throw new IOException("Upload ended early: " + offset + " of " + length + " bytes");
        }
    }

    private String beginResumableUpload(String name) throws IOException {
        HttpURLConnection connection = open(UPLOAD, "POST");
        connection.setDoOutput(true);
        connection.setRequestProperty("Content-Type", "application/json; charset=UTF-8");
        String metadata =
                "{\"name\":\"" + name.replace("\"", "") + "\",\"parents\":[\"appDataFolder\"]}";
        try {
            try (OutputStream out = connection.getOutputStream()) {
                out.write(metadata.getBytes("UTF-8"));
            }
            int status = connection.getResponseCode();
            if (status != 200) throw new IOException(describe(status, connection));
            String location = connection.getHeaderField("Location");
            if (location == null) throw new IOException("Drive returned no upload session");
            return location;
        } finally {
            connection.disconnect();
        }
    }

    private void putChunk(String sessionUri, byte[] data, int length, long offset, long total)
            throws IOException {
        HttpURLConnection connection = (HttpURLConnection) new URL(sessionUri).openConnection();
        connection.setRequestMethod("PUT");
        connection.setConnectTimeout(TIMEOUT_MS);
        connection.setReadTimeout(TIMEOUT_MS);
        connection.setDoOutput(true);
        connection.setFixedLengthStreamingMode(length);
        connection.setRequestProperty(
                "Content-Range",
                String.format(
                        Locale.US, "bytes %d-%d/%d", offset, offset + length - 1, total));
        try {
            try (OutputStream out = connection.getOutputStream()) {
                out.write(data, 0, length);
            }
            int status = connection.getResponseCode();
            // 308 means "keep going"; 200/201 means the last chunk completed the file.
            if (status != 308 && status != 200 && status != 201) {
                throw new IOException(describe(status, connection));
            }
        } finally {
            connection.disconnect();
        }
    }

    @Override
    public List<Entry> list() throws IOException {
        String url =
                FILES
                        + "?spaces=appDataFolder"
                        + "&fields=" + GoogleOAuth.encode("files(id,name,size,modifiedTime)")
                        + "&pageSize=100";
        HttpURLConnection connection = open(url, "GET");
        String body;
        try {
            int status = connection.getResponseCode();
            if (status != 200) throw new IOException(describe(status, connection));
            body = GoogleOAuth.readAll(connection.getInputStream());
        } finally {
            connection.disconnect();
        }

        List<Entry> entries = new ArrayList<>();
        for (String chunk : body.split("\\{")) {
            String name = GoogleOAuth.jsonString(chunk, "name");
            if (name == null) continue;
            String size = GoogleOAuth.jsonString(chunk, "size");
            long bytes = 0;
            if (size != null) {
                try {
                    bytes = Long.parseLong(size);
                } catch (NumberFormatException ignored) {
                    // Folders and shortcuts have no size; the name is what matters.
                }
            }
            entries.add(new Entry(name, bytes, 0));
        }
        return entries;
    }

    @Override
    public void download(String name, File dest) throws IOException {
        String id = idFor(name);
        HttpURLConnection connection = open(FILES + "/" + id + "?alt=media", "GET");
        try {
            int status = connection.getResponseCode();
            if (status != 200) throw new IOException(describe(status, connection));
            try (InputStream in = new BufferedInputStream(connection.getInputStream());
                    OutputStream out = new FileOutputStream(dest)) {
                byte[] buffer = new byte[1 << 16];
                int read;
                while ((read = in.read(buffer)) != -1) out.write(buffer, 0, read);
            }
        } finally {
            connection.disconnect();
        }
    }

    @Override
    public void delete(String name) throws IOException {
        HttpURLConnection connection = open(FILES + "/" + idFor(name), "DELETE");
        try {
            int status = connection.getResponseCode();
            if (status != 204 && status != 200 && status != 404) {
                throw new IOException(describe(status, connection));
            }
        } finally {
            connection.disconnect();
        }
    }

    /** Drive addresses files by id, so names have to be resolved first. */
    private String idFor(String name) throws IOException {
        String query = GoogleOAuth.encode("name = '" + name.replace("'", "") + "'");
        String url =
                FILES + "?spaces=appDataFolder&q=" + query
                        + "&fields=" + GoogleOAuth.encode("files(id,name)");
        HttpURLConnection connection = open(url, "GET");
        String body;
        try {
            int status = connection.getResponseCode();
            if (status != 200) throw new IOException(describe(status, connection));
            body = GoogleOAuth.readAll(connection.getInputStream());
        } finally {
            connection.disconnect();
        }
        String id = GoogleOAuth.jsonString(body, "id");
        if (id == null) throw new IOException("No such backup in Drive: " + name);
        return id;
    }

    private HttpURLConnection open(String url, String method) throws IOException {
        if (mAccessToken == null) {
            mAccessToken = GoogleOAuth.accessToken(mClientId, mClientSecret, mRefreshToken);
        }
        HttpURLConnection connection = (HttpURLConnection) new URL(url).openConnection();
        connection.setRequestMethod(method);
        connection.setConnectTimeout(TIMEOUT_MS);
        connection.setReadTimeout(TIMEOUT_MS);
        connection.setRequestProperty("Authorization", "Bearer " + mAccessToken);
        return connection;
    }

    /** Never includes the response body: it can echo the request, tokens included. */
    private static String describe(int status, HttpURLConnection connection) {
        String message;
        try {
            message = connection.getResponseMessage();
        } catch (IOException e) {
            message = "";
        }
        return String.format(Locale.US, "Drive returned %d %s", status, message);
    }

    private static int readFully(InputStream in, byte[] buffer) throws IOException {
        int total = 0;
        while (total < buffer.length) {
            int read = in.read(buffer, total, buffer.length - total);
            if (read == -1) break;
            total += read;
        }
        return total;
    }
}
