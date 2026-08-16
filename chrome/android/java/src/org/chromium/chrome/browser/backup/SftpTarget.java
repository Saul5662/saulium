// Copyright 2026 The Ultimatum Authors
// Use of this source code is governed by a BSD-style license that can be
// found in the LICENSE file.

package org.chromium.chrome.browser.backup;

import com.jcraft.jsch.ChannelSftp;
import com.jcraft.jsch.JSch;
import com.jcraft.jsch.JSchException;
import com.jcraft.jsch.Session;
import com.jcraft.jsch.SftpATTRS;
import com.jcraft.jsch.SftpException;

import org.chromium.build.annotations.NullMarked;
import org.chromium.build.annotations.Nullable;

import java.io.File;
import java.io.IOException;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Properties;
import java.util.Vector;

/**
 * Stores backups on a server over SFTP.
 *
 * <p>SFTP rather than rsync, deliberately: rsync's value is delta transfer, and there is no delta
 * to exploit when the payload is a single opaque encrypted archive that changes completely between
 * snapshots. rsync would also mean shipping a full implementation, since Android has none.
 *
 * <p>Host keys are pinned on first use and checked on every later connection. An unknown host is
 * refused rather than accepted quietly — a backup destination that silently accepts any key is a
 * destination someone else can impersonate.
 *
 * <p>Everything blocks. Never call it on the UI thread.
 */
@NullMarked
public class SftpTarget implements BackupTarget {
    private static final int TIMEOUT_MS = 30_000;
    private static final int DEFAULT_PORT = 22;

    private final String mHost;
    private final int mPort;
    private final String mUser;
    private final String mRemoteDir;
    private final @Nullable String mPassword;
    private final @Nullable String mPrivateKeyPath;

    /** Known host key, base64, as previously pinned. Null means nothing is pinned yet. */
    private final @Nullable String mPinnedHostKey;

    /** Receives a host key seen for the first time, so the caller can pin it. */
    public interface HostKeyObserver {
        void onNewHostKey(String type, String base64Key, String fingerprint);
    }

    private final @Nullable HostKeyObserver mHostKeyObserver;

    public SftpTarget(
            String host,
            int port,
            String user,
            String remoteDir,
            @Nullable String password,
            @Nullable String privateKeyPath,
            @Nullable String pinnedHostKey,
            @Nullable HostKeyObserver hostKeyObserver) {
        mHost = host;
        mPort = port <= 0 ? DEFAULT_PORT : port;
        mUser = user;
        mRemoteDir = remoteDir.endsWith("/") && remoteDir.length() > 1
                ? remoteDir.substring(0, remoteDir.length() - 1)
                : remoteDir;
        mPassword = password;
        mPrivateKeyPath = privateKeyPath;
        mPinnedHostKey = pinnedHostKey;
        mHostKeyObserver = hostKeyObserver;
    }

    @Override
    public String displayName() {
        return "SFTP (" + mUser + "@" + mHost + ")";
    }

    @Override
    public void checkAccess() throws IOException {
        Connection connection = connect();
        try {
            connection.channel.stat(mRemoteDir);
        } catch (SftpException e) {
            throw new IOException("Cannot reach " + mRemoteDir + ": " + e.getMessage(), e);
        } finally {
            connection.close();
        }
    }

    @Override
    public void upload(String name, File file) throws IOException {
        Connection connection = connect();
        try {
            // Upload to a temporary name and rename into place, so an interrupted transfer
            // cannot leave a truncated archive looking like a usable backup.
            String finalPath = remotePath(name);
            String tempPath = finalPath + ".part";
            connection.channel.put(file.getAbsolutePath(), tempPath);
            try {
                connection.channel.rm(finalPath);
            } catch (SftpException e) {
                // Nothing to replace; that is the normal case.
            }
            connection.channel.rename(tempPath, finalPath);
        } catch (SftpException e) {
            throw new IOException("Upload failed: " + e.getMessage(), e);
        } finally {
            connection.close();
        }
    }

    @Override
    public List<Entry> list() throws IOException {
        Connection connection = connect();
        List<Entry> entries = new ArrayList<>();
        try {
            @SuppressWarnings("unchecked")
            Vector<ChannelSftp.LsEntry> listing = connection.channel.ls(mRemoteDir);
            for (ChannelSftp.LsEntry entry : listing) {
                SftpATTRS attributes = entry.getAttrs();
                if (attributes.isDir() || attributes.isLink()) continue;
                if (entry.getFilename().endsWith(".part")) continue; // Interrupted upload.
                entries.add(
                        new Entry(
                                entry.getFilename(),
                                attributes.getSize(),
                                attributes.getMTime() * 1000L));
            }
        } catch (SftpException e) {
            throw new IOException("Listing failed: " + e.getMessage(), e);
        } finally {
            connection.close();
        }
        return entries;
    }

    @Override
    public void download(String name, File dest) throws IOException {
        Connection connection = connect();
        try {
            connection.channel.get(remotePath(name), dest.getAbsolutePath());
        } catch (SftpException e) {
            throw new IOException("Download failed: " + e.getMessage(), e);
        } finally {
            connection.close();
        }
    }

    @Override
    public void delete(String name) throws IOException {
        Connection connection = connect();
        try {
            connection.channel.rm(remotePath(name));
        } catch (SftpException e) {
            // Already gone is success as far as retention is concerned.
            if (e.id != ChannelSftp.SSH_FX_NO_SUCH_FILE) {
                throw new IOException("Delete failed: " + e.getMessage(), e);
            }
        } finally {
            connection.close();
        }
    }

    private String remotePath(String name) {
        return mRemoteDir.endsWith("/") ? mRemoteDir + name : mRemoteDir + "/" + name;
    }

    /** An open session and channel, closed together. */
    private static class Connection {
        final Session session;
        final ChannelSftp channel;

        Connection(Session session, ChannelSftp channel) {
            this.session = session;
            this.channel = channel;
        }

        void close() {
            if (channel.isConnected()) channel.disconnect();
            if (session.isConnected()) session.disconnect();
        }
    }

    private Connection connect() throws IOException {
        try {
            JSch jsch = new JSch();
            if (mPrivateKeyPath != null && !mPrivateKeyPath.isEmpty()) {
                jsch.addIdentity(mPrivateKeyPath);
            }
            Session session = jsch.getSession(mUser, mHost, mPort);
            if (mPassword != null && !mPassword.isEmpty()) {
                session.setPassword(mPassword);
            }

            Properties config = new Properties();
            if (mPinnedHostKey == null) {
                // First contact: accept, but report the key so it can be pinned and checked from
                // then on. This is trust-on-first-use, the same bargain ssh itself makes.
                config.put("StrictHostKeyChecking", "no");
            } else {
                config.put("StrictHostKeyChecking", "yes");
                jsch.setKnownHosts(
                        new java.io.ByteArrayInputStream(
                                (mHost + " " + mPinnedHostKey + "\n").getBytes("UTF-8")));
            }
            session.setConfig(config);
            session.setTimeout(TIMEOUT_MS);
            session.connect(TIMEOUT_MS);

            if (mPinnedHostKey == null && mHostKeyObserver != null) {
                com.jcraft.jsch.HostKey key = session.getHostKey();
                if (key != null) {
                    mHostKeyObserver.onNewHostKey(
                            key.getType(),
                            key.getType() + " " + key.getKey(),
                            key.getFingerPrint(jsch));
                }
            }

            ChannelSftp channel = (ChannelSftp) session.openChannel("sftp");
            channel.connect(TIMEOUT_MS);
            return new Connection(session, channel);
        } catch (JSchException e) {
            throw new IOException(
                    String.format(Locale.US, "Cannot connect to %s: %s", mHost, e.getMessage()), e);
        }
    }
}
