"""Decrypts a Saulium .szb backup off-device, using only the password.

The point of the password wrap is that a backup survives the phone. This proves it
independently of any Android code: it reimplements the container format from the
spec rather than calling into the app, so a mismatch shows up as a failure here
rather than years later when someone actually needs a restore.

Usage: verify_backup.py <file.szb> <password>
"""

import hashlib
import struct
import subprocess
import sys
import tempfile

from cryptography.hazmat.primitives.ciphers.aead import AESGCM

MAGIC = b"SLBK"
NONCE_PREFIX_LEN = 4
SALT_LEN = 16
GCM_NONCE_LEN = 12


def read_exact(stream, count):
    data = stream.read(count)
    if len(data) != count:
        raise SystemExit(f"truncated: wanted {count} bytes, got {len(data)}")
    return data


def main():
    if len(sys.argv) != 3:
        raise SystemExit(__doc__)
    path, password = sys.argv[1], sys.argv[2]

    with open(path, "rb") as fh:
        if read_exact(fh, 4) != MAGIC:
            raise SystemExit("not a Saulium backup")
        version = struct.unpack(">i", read_exact(fh, 4))[0]
        chunk_size = struct.unpack(">i", read_exact(fh, 4))[0]
        nonce_prefix = read_exact(fh, NONCE_PREFIX_LEN)
        iterations = struct.unpack(">i", read_exact(fh, 4))[0]
        salt = read_exact(fh, SALT_LEN)
        pw_wrapped = read_exact(fh, struct.unpack(">i", read_exact(fh, 4))[0])
        key_wrapped_len = struct.unpack(">i", read_exact(fh, 4))[0]
        key_wrapped = read_exact(fh, key_wrapped_len) if key_wrapped_len else b""

        print(f"version={version} chunk_size={chunk_size >> 20} MiB")
        print(f"pbkdf2 iterations={iterations}")
        print(f"password wrap={len(pw_wrapped)} bytes")
        print(f"device (biometric) wrap={len(key_wrapped)} bytes"
              + ("  <-- absent, password-only backup" if not key_wrapped else ""))

        kek = hashlib.pbkdf2_hmac("sha256", password.encode(), salt, iterations, 32)
        data_key = AESGCM(kek).decrypt(
            pw_wrapped[:GCM_NONCE_LEN], pw_wrapped[GCM_NONCE_LEN:], None
        )
        print(f"data key unwrapped: {len(data_key) * 8} bits")

        aes = AESGCM(data_key)
        compressed = bytearray()
        counter = 0
        while True:
            length = struct.unpack(">i", read_exact(fh, 4))[0]
            if length == -1:
                break
            nonce = nonce_prefix + counter.to_bytes(8, "big")
            compressed += aes.decrypt(nonce, read_exact(fh, length), None)
            counter += 1
        print(f"decrypted {counter} chunks -> {len(compressed) / 1e6:.1f} MB compressed")

    with tempfile.NamedTemporaryFile(suffix=".zst", delete=False) as tmp:
        tmp.write(compressed)
        zst_path = tmp.name
    packed = subprocess.run(
        ["zstd", "-dc", "--long=27", zst_path], capture_output=True, check=True
    ).stdout
    print(f"decompressed -> {len(packed) / 1e6:.1f} MB")

    # Entry format: int path length (-1 ends), path, long size, bytes.
    offset = 0
    files = []
    while offset < len(packed):
        (path_len,) = struct.unpack_from(">i", packed, offset)
        offset += 4
        if path_len == -1:
            break
        name = packed[offset : offset + path_len].decode()
        offset += path_len
        (size,) = struct.unpack_from(">q", packed, offset)
        offset += 8 + size
        files.append((name, size))

    print(f"\n{len(files)} files in archive; 10 largest:")
    for name, size in sorted(files, key=lambda f: -f[1])[:10]:
        print(f"  {size / 1e6:9.2f} MB  {name}")

    excluded = [f for f, _ in files if "chrome-extension_nkmejhihgbhanpgjkbffdcbghohgkifp" in f]
    print(f"\nentries for the origin excluded in settings: {len(excluded)} (expect 0)")


if __name__ == "__main__":
    main()
