#!/usr/bin/env python3
"""Serves the probe CRX with the content-type Ultimatum requires for install."""
import http.server
import os
import socketserver

ROOT = os.path.join(os.path.dirname(os.path.abspath(__file__)), 'serve')
PORT = 8099

INDEX = b'''<!doctype html><meta name="viewport" content="width=device-width,initial-scale=1">
<title>Ultimatum probe host</title>
<style>body{font:17px system-ui;padding:24px;background:#16181c;color:#e7e9ee}
a{display:block;margin:18px 0;padding:14px;background:#2b6cb0;color:#fff;
text-decoration:none;border-radius:8px;text-align:center}</style>
<h2>Ultimatum API probe</h2>
<a href="/apiprobe.crx">Install API Probe extension (.crx)</a>
<p>Served with Content-Type: application/x-chrome-extension</p>
'''


class Handler(http.server.SimpleHTTPRequestHandler):
    def __init__(self, *a, **kw):
        super().__init__(*a, directory=ROOT, **kw)

    def do_GET(self):
        if self.path in ('/', '/index.html'):
            self.send_response(200)
            self.send_header('Content-Type', 'text/html; charset=utf-8')
            self.send_header('Content-Length', str(len(INDEX)))
            self.end_headers()
            self.wfile.write(INDEX)
            return
        super().do_GET()

    def do_POST(self):
        length = int(self.headers.get('Content-Length', 0))
        body = self.rfile.read(length)
        base = os.path.dirname(ROOT)
        with open(os.path.join(base, 'results.json'), 'wb') as fh:
            fh.write(body)
        self._seq = getattr(Handler, '_counter', 0) + 1
        Handler._counter = self._seq
        with open(os.path.join(base, f'results-{self._seq}.json'), 'wb') as fh:
            fh.write(body)
        self.send_response(200)
        self.send_header('Content-Type', 'text/plain')
        self.send_header('Access-Control-Allow-Origin', '*')
        self.send_header('Content-Length', '2')
        self.end_headers()
        self.wfile.write(b'ok')
        print(f'received {length} bytes of results', flush=True)

    def do_OPTIONS(self):
        self.send_response(204)
        self.send_header('Access-Control-Allow-Origin', '*')
        self.send_header('Access-Control-Allow-Headers', 'Content-Type')
        self.end_headers()

    def guess_type(self, path):
        if path.endswith('.crx'):
            return 'application/x-chrome-extension'
        return super().guess_type(path)

    def log_message(self, fmt, *args):
        print('%s - %s' % (self.client_address[0], fmt % args), flush=True)


socketserver.TCPServer.allow_reuse_address = True
with socketserver.TCPServer(('0.0.0.0', PORT), Handler) as httpd:
    print(f'serving {ROOT} on 0.0.0.0:{PORT}', flush=True)
    httpd.serve_forever()
