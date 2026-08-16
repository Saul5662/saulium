"""Minimal WebDAV server for testing the Saulium backup targets.

Supports the subset a backup client needs: PUT, GET, HEAD, DELETE, MKCOL and a
PROPFIND that lists a collection. Basic auth, bound to loopback, and it refuses
to serve anything outside its root.

Not a general-purpose WebDAV implementation and not meant to face a network.
"""

import base64
import html
import os
import re
from datetime import datetime, timezone
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
from urllib.parse import unquote, quote

# Serve whatever directory is asked for, defaulting to ./webdav-data beside this
# script. Hardcoding an absolute path made this unusable on any other machine.
ROOT = os.path.abspath(
    os.environ.get(
        "WEBDAV_ROOT", os.path.join(os.path.dirname(os.path.abspath(__file__)), "webdav-data")
    )
)
os.makedirs(ROOT, exist_ok=True)
USER = "saulium"
PASSWORD = "testpass"
PORT = 8081


def resolve(path: str):
    """Map a request path to a filesystem path, refusing escapes from ROOT."""
    rel = unquote(path).lstrip("/")
    full = os.path.abspath(os.path.join(ROOT, rel))
    if full != ROOT and not full.startswith(ROOT + os.sep):
        return None
    return full


class Handler(BaseHTTPRequestHandler):
    server_version = "SauliumTestDAV/1.0"

    def log_message(self, fmt, *args):
        print(f"{self.command} {self.path} -> {fmt % args}", flush=True)

    def authed(self) -> bool:
        header = self.headers.get("Authorization", "")
        if not header.startswith("Basic "):
            self.send_response(401)
            self.send_header("WWW-Authenticate", 'Basic realm="saulium"')
            self.end_headers()
            return False
        try:
            user, _, pw = base64.b64decode(header[6:]).decode().partition(":")
        except Exception:
            user, pw = "", ""
        if user != USER or pw != PASSWORD:
            self.send_response(403)
            self.end_headers()
            return False
        return True

    def do_PUT(self):
        if not self.authed():
            return
        full = resolve(self.path)
        if full is None:
            self.send_response(403)
            self.end_headers()
            return
        os.makedirs(os.path.dirname(full), exist_ok=True)
        length = int(self.headers.get("Content-Length", 0))
        remaining = length
        with open(full, "wb") as fh:
            while remaining > 0:
                chunk = self.rfile.read(min(1 << 20, remaining))
                if not chunk:
                    break
                fh.write(chunk)
                remaining -= len(chunk)
        self.send_response(201 if remaining == 0 else 500)
        self.end_headers()

    def do_GET(self, body=True):
        if not self.authed():
            return
        full = resolve(self.path)
        if full is None or not os.path.isfile(full):
            self.send_response(404)
            self.end_headers()
            return
        size = os.path.getsize(full)
        self.send_response(200)
        self.send_header("Content-Length", str(size))
        self.send_header("Content-Type", "application/octet-stream")
        self.end_headers()
        if body:
            with open(full, "rb") as fh:
                while chunk := fh.read(1 << 20):
                    self.wfile.write(chunk)

    def do_HEAD(self):
        self.do_GET(body=False)

    def do_DELETE(self):
        if not self.authed():
            return
        full = resolve(self.path)
        if full is None or not os.path.exists(full):
            self.send_response(404)
            self.end_headers()
            return
        os.remove(full)
        self.send_response(204)
        self.end_headers()

    def do_MKCOL(self):
        if not self.authed():
            return
        full = resolve(self.path)
        if full is None:
            self.send_response(403)
            self.end_headers()
            return
        os.makedirs(full, exist_ok=True)
        self.send_response(201)
        self.end_headers()

    def do_OPTIONS(self):
        self.send_response(200)
        self.send_header("DAV", "1,2")
        self.send_header("Allow", "OPTIONS,GET,HEAD,PUT,DELETE,MKCOL,PROPFIND")
        self.end_headers()

    def do_PROPFIND(self):
        if not self.authed():
            return
        full = resolve(self.path)
        if full is None or not os.path.exists(full):
            self.send_response(404)
            self.end_headers()
            return
        entries = [full]
        if os.path.isdir(full) and self.headers.get("Depth", "1") != "0":
            entries += [os.path.join(full, n) for n in sorted(os.listdir(full))]

        parts = ['<?xml version="1.0" encoding="utf-8"?>', '<D:multistatus xmlns:D="DAV:">']
        for path in entries:
            rel = os.path.relpath(path, ROOT)
            href = "/" if rel == "." else "/" + quote(rel)
            is_dir = os.path.isdir(path)
            stat = os.stat(path)
            mtime = datetime.fromtimestamp(stat.st_mtime, timezone.utc).strftime(
                "%a, %d %b %Y %H:%M:%S GMT"
            )
            parts.append(
                f"<D:response><D:href>{html.escape(href)}</D:href><D:propstat><D:prop>"
                f"<D:getlastmodified>{mtime}</D:getlastmodified>"
                + ("<D:resourcetype><D:collection/></D:resourcetype>" if is_dir else
                   f"<D:resourcetype/><D:getcontentlength>{stat.st_size}</D:getcontentlength>")
                + "</D:prop><D:status>HTTP/1.1 200 OK</D:status></D:propstat></D:response>"
            )
        parts.append("</D:multistatus>")
        payload = "".join(parts).encode()

        self.send_response(207)
        self.send_header("Content-Type", 'application/xml; charset="utf-8"')
        self.send_header("Content-Length", str(len(payload)))
        self.end_headers()
        self.wfile.write(payload)


if __name__ == "__main__":
    os.makedirs(ROOT, exist_ok=True)
    print(f"WebDAV test server on http://127.0.0.1:{PORT} root={ROOT}", flush=True)
    ThreadingHTTPServer(("127.0.0.1", PORT), Handler).serve_forever()
