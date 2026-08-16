# Backup test rig

Local servers and a format checker for the profile backup feature. Everything
here runs on loopback and holds nothing worth keeping, so it can be torn down
and rebuilt at will.

The point of the rig is that `S3Target`, `WebDavTarget` and `SftpTarget` can be
exercised without a real account anywhere. It found four real bugs before any of
them reached a phone, including an S3 path bug that would have failed every
request.

## verify_backup.py

```bash
python3 verify_backup.py <file.szb> <password>
```

Reads an encrypted backup and prints what is inside it: the header, both key
wraps, the chunk count, and the largest files.

It is a **reimplementation of the format in Python**, deliberately. Checking an
archive with the same code that wrote it proves only self-consistency; this
proves the format is portable, which is the property that matters when the phone
is gone and all you have is the file and the password.

Use it as a negative control too — decrypting with the wrong password must fail
with `InvalidTag`. If it ever succeeds, the per-archive key derivation has
collapsed and every backup shares a key.

Needs `cryptography` and `zstandard`.

## webdav_server.py

```bash
python3 webdav_server.py                     # serves ./webdav-data on :8081
WEBDAV_ROOT=/tmp/wd python3 webdav_server.py  # or somewhere else
```

Supports the subset a backup client needs: PUT, GET, HEAD, DELETE, MKCOL and a
PROPFIND that lists a collection. Basic auth, `saulium` / `testpass`, bound to
loopback. Not a general-purpose WebDAV server and not meant to face a network.

## S3 (MinIO)

```bash
docker run -d --name saulium-minio \
  -p 127.0.0.1:9900:9000 \
  -e MINIO_ROOT_USER=sauliumtest \
  -e MINIO_ROOT_PASSWORD=sauliumtest123 \
  -v "$PWD/minio-data:/data" \
  minio/minio:latest server /data
```

Port 9900 rather than 9000 because 9000 was already taken on the machine this
was built on. Endpoint `http://127.0.0.1:9900`, path-style addressing, any
region — MinIO ignores it.

## SFTP

```bash
ssh-keygen -t ed25519 -N '' -f test_sftp_key    # not committed; see below
docker run -d --name saulium-sftp \
  -p 127.0.0.1:2222:22 \
  -v "$PWD/sftp-data:/home/backup/backups" \
  -v "$PWD/test_sftp_key.pub:/home/backup/.ssh/keys/id_ed25519.pub:ro" \
  atmoz/sftp:alpine backup::::backups
```

Only the **public** key is committed. The private half is regenerated with the
`ssh-keygen` line above and stays out of the repo: a private key in version
control is a bad habit even when the key guards nothing, because the repo may be
pushed later and secret scanners are right to complain.

## Testing targets without a device

`S3Target`, `WebDavTarget` and `SftpTarget` use no Android APIs beyond one
`Base64` call. Copy them out, strip the `org.chromium` imports and
`@NullMarked`, compile with `third_party/jdk/current/bin/javac` and run against
the servers above.

This cannot catch Keystore behaviour. Both crypto bugs found on this feature —
RSA-3072 being rejected outright, and AndroidKeyStore using MGF1-SHA1 whatever
you ask for — were device-only.

## Data directories

`webdav-data/`, `minio-data/` and `sftp-data/` are gitignored. They hold test
backups, not fixtures, and can be deleted whenever.
