// Copyright 2026 The Ultimatum Authors
// Use of this source code is governed by a BSD-style license that can be
// found in the LICENSE file.

package org.chromium.chrome.browser.backup;

import org.chromium.build.annotations.NullMarked;
import org.chromium.build.annotations.Nullable;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.URL;
import java.net.URLEncoder;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.util.Base64;
import java.util.Locale;

/**
 * OAuth for Google Drive, using PKCE with a loopback redirect.
 *
 * <p>Not an "Android" OAuth client: Google dropped custom URI schemes on Android ("no longer
 * supported due to the risk of app impersonation"), leaving Android clients to go through Play
 * services and Credential Manager — which would drag Google sign-in back into a build that
 * deliberately removed it. A **desktop** client with a {@code http://127.0.0.1} redirect avoids all
 * of that, and has no package name or signing certificate bound to it, so the same credential works
 * for a dev build and the real one.
 *
 * <p>The "client secret" for an installed app is not a secret — RFC 8252 assumes it ships inside
 * the binary and can be extracted. It identifies the app; it does not authorise anything on its
 * own.
 *
 * <p>Blocking. Never call any of this on the UI thread.
 */
@NullMarked
public final class GoogleOAuth {
    private static final String AUTH_ENDPOINT = "https://accounts.google.com/o/oauth2/v2/auth";
    private static final String TOKEN_ENDPOINT = "https://oauth2.googleapis.com/token";

    /** Only the app's own hidden folder; never the user's real Drive files. */
    public static final String SCOPE_APPDATA = "https://www.googleapis.com/auth/drive.appdata";

    private static final int TIMEOUT_MS = 30_000;

    private GoogleOAuth() {}

    /** A PKCE verifier and the challenge derived from it. */
    public static class Pkce {
        public final String verifier;
        public final String challenge;

        Pkce(String verifier, String challenge) {
            this.verifier = verifier;
            this.challenge = challenge;
        }
    }

    public static Pkce createPkce() throws IOException {
        byte[] random = new byte[64];
        new SecureRandom().nextBytes(random);
        String verifier = Base64.getUrlEncoder().withoutPadding().encodeToString(random);
        try {
            byte[] digest = MessageDigest.getInstance("SHA-256").digest(verifier.getBytes("UTF-8"));
            return new Pkce(verifier, Base64.getUrlEncoder().withoutPadding().encodeToString(digest));
        } catch (java.security.NoSuchAlgorithmException e) {
            throw new IOException("SHA-256 unavailable", e);
        }
    }

    /** The URL to open in a browser or Custom Tab. */
    public static String authorizationUrl(String clientId, int port, Pkce pkce)
            throws IOException {
        return AUTH_ENDPOINT
                + "?client_id=" + encode(clientId)
                + "&redirect_uri=" + encode(redirectUri(port))
                + "&response_type=code"
                + "&scope=" + encode(SCOPE_APPDATA)
                + "&code_challenge=" + encode(pkce.challenge)
                + "&code_challenge_method=S256"
                // Without these two Google returns no refresh token on repeat authorisations,
                // and an access token alone dies in an hour — useless for unattended backups.
                + "&access_type=offline"
                + "&prompt=consent";
    }

    public static String redirectUri(int port) {
        return "http://127.0.0.1:" + port;
    }

    /**
     * Listens on loopback for the redirect and returns the authorization code.
     *
     * <p>Binds to 127.0.0.1 only, so nothing off the device can reach it, and closes as soon as the
     * code arrives.
     *
     * @param serverSocket an already-bound socket, so the caller knows the port before opening the
     *     browser.
     */
    public static String awaitCode(ServerSocket serverSocket) throws IOException {
        try (Socket socket = serverSocket.accept()) {
            BufferedReader reader =
                    new BufferedReader(new InputStreamReader(socket.getInputStream(), "UTF-8"));
            String request = reader.readLine();
            String body =
                    "<html><body style='font-family:sans-serif'><h3>Saulium</h3>"
                            + "<p>Authorisation received. You can close this tab.</p></body></html>";
            try (OutputStream out = socket.getOutputStream()) {
                out.write(("HTTP/1.1 200 OK\r\nContent-Type: text/html\r\nContent-Length: "
                                + body.length() + "\r\nConnection: close\r\n\r\n" + body)
                        .getBytes("UTF-8"));
            }
            if (request == null) throw new IOException("No redirect received");

            String code = paramFrom(request, "code");
            if (code == null) {
                String error = paramFrom(request, "error");
                throw new IOException("Authorisation failed: " + (error == null ? request : error));
            }
            return code;
        }
    }

    private static @Nullable String paramFrom(String requestLine, String name) {
        int query = requestLine.indexOf('?');
        if (query == -1) return null;
        int end = requestLine.indexOf(' ', query);
        String params = requestLine.substring(query + 1, end == -1 ? requestLine.length() : end);
        for (String pair : params.split("&")) {
            int equals = pair.indexOf('=');
            if (equals > 0 && pair.substring(0, equals).equals(name)) {
                try {
                    return java.net.URLDecoder.decode(pair.substring(equals + 1), "UTF-8");
                } catch (IOException e) {
                    return pair.substring(equals + 1);
                }
            }
        }
        return null;
    }

    /** Exchanges the authorization code for a refresh token. */
    public static String exchangeCodeForRefreshToken(
            String clientId, String clientSecret, String code, int port, Pkce pkce)
            throws IOException {
        String body =
                "code=" + encode(code)
                        + "&client_id=" + encode(clientId)
                        + "&client_secret=" + encode(clientSecret)
                        + "&code_verifier=" + encode(pkce.verifier)
                        + "&grant_type=authorization_code"
                        + "&redirect_uri=" + encode(redirectUri(port));
        String response = postForm(TOKEN_ENDPOINT, body);
        String refresh = jsonString(response, "refresh_token");
        if (refresh == null) {
            throw new IOException(
                    "Google returned no refresh token; re-authorise with prompt=consent");
        }
        return refresh;
    }

    /** Trades the long-lived refresh token for a short-lived access token. */
    public static String accessToken(String clientId, String clientSecret, String refreshToken)
            throws IOException {
        String body =
                "client_id=" + encode(clientId)
                        + "&client_secret=" + encode(clientSecret)
                        + "&refresh_token=" + encode(refreshToken)
                        + "&grant_type=refresh_token";
        String token = jsonString(postForm(TOKEN_ENDPOINT, body), "access_token");
        if (token == null) throw new IOException("Google returned no access token");
        return token;
    }

    private static String postForm(String url, String body) throws IOException {
        HttpURLConnection connection = (HttpURLConnection) new URL(url).openConnection();
        connection.setRequestMethod("POST");
        connection.setConnectTimeout(TIMEOUT_MS);
        connection.setReadTimeout(TIMEOUT_MS);
        connection.setDoOutput(true);
        connection.setRequestProperty("Content-Type", "application/x-www-form-urlencoded");
        try {
            try (OutputStream out = connection.getOutputStream()) {
                out.write(body.getBytes("UTF-8"));
            }
            int status = connection.getResponseCode();
            InputStream stream =
                    status < 400 ? connection.getInputStream() : connection.getErrorStream();
            String response = readAll(stream);
            if (status >= 400) {
                // Report Google's own error field; the body can echo request parameters.
                String error = jsonString(response, "error_description");
                if (error == null) error = jsonString(response, "error");
                throw new IOException(
                        String.format(Locale.US, "Token endpoint returned %d: %s", status, error));
            }
            return response;
        } finally {
            connection.disconnect();
        }
    }

    /**
     * Pulls one string field out of a JSON object.
     *
     * <p>These responses are flat and machine-generated, and pulling in a JSON parser for three
     * fields is not worth the dependency.
     */
    static @Nullable String jsonString(String json, String field) {
        String needle = "\"" + field + "\"";
        int at = json.indexOf(needle);
        if (at == -1) return null;
        int colon = json.indexOf(':', at + needle.length());
        if (colon == -1) return null;
        int start = json.indexOf('"', colon + 1);
        if (start == -1) return null;
        StringBuilder value = new StringBuilder();
        for (int i = start + 1; i < json.length(); i++) {
            char c = json.charAt(i);
            if (c == '\\' && i + 1 < json.length()) {
                value.append(json.charAt(++i));
            } else if (c == '"') {
                return value.toString();
            } else {
                value.append(c);
            }
        }
        return null;
    }

    static String readAll(@Nullable InputStream in) throws IOException {
        if (in == null) return "";
        java.io.ByteArrayOutputStream buffer = new java.io.ByteArrayOutputStream();
        byte[] chunk = new byte[8192];
        int read;
        while ((read = in.read(chunk)) != -1) buffer.write(chunk, 0, read);
        return buffer.toString("UTF-8");
    }

    static String encode(String value) throws IOException {
        return URLEncoder.encode(value, "UTF-8");
    }
}
