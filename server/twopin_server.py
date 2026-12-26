#!/usr/bin/env python3
"""TwoPin relay. Holds the newest encrypted position of each phone in RAM only.

It never sees coordinates: the phones encrypt them before upload, and the key
never reaches this server. Nothing is written to disk and nothing is logged.
"""
import hmac
import json
import os
import pathlib
import re
import threading
import time
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer

MAX_BODY = 4096
MAX_AGE = 24 * 3600
ROUTE = re.compile(r"^/v1/([ab])$")
BLOB = re.compile(r"^[A-Za-z0-9+/]+={0,2}$")

slots = {}
lock = threading.Lock()


def load_token():
    folder = os.environ.get("CREDENTIALS_DIRECTORY")
    token = (pathlib.Path(folder) / "token").read_text() if folder else os.environ.get("TWOPIN_TOKEN", "")
    token = token.strip()
    if len(token) < 32:
        raise SystemExit("TwoPin: access token missing or shorter than 32 characters")
    return token


class Handler(BaseHTTPRequestHandler):
    protocol_version = "HTTP/1.1"
    server_version = "TwoPin"
    sys_version = ""
    timeout = 20
    token = ""

    def log_message(self, *args):
        pass

    def reply(self, code, data=None):
        body = json.dumps(data if data is not None else {}).encode()
        self.send_response(code)
        self.send_header("Content-Type", "application/json")
        self.send_header("Content-Length", str(len(body)))
        self.send_header("Cache-Control", "no-store")
        if code >= 400:
            self.send_header("Connection", "close")
            self.close_connection = True
        self.end_headers()
        self.wfile.write(body)

    def slot(self):
        """Returns the slot name, or None after sending an error."""
        given = self.headers.get("Authorization", "").encode("utf-8", "replace")
        if not hmac.compare_digest(given, ("Bearer " + self.token).encode()):
            self.reply(401)
            return None
        match = ROUTE.match(self.path)
        if not match:
            self.reply(404)
            return None
        return match.group(1)

    def do_GET(self):
        if self.path == "/health":
            return self.reply(200, {"ok": True})
        name = self.slot()
        if name is None:
            return
        with lock:
            entry = slots.get(name)
            if entry and time.monotonic() - entry[1] > MAX_AGE:
                del slots[name]
                entry = None
        if entry:
            self.reply(200, {"d": entry[0]})
        else:
            self.reply(404)

    def do_PUT(self):
        name = self.slot()
        if name is None:
            return
        try:
            length = int(self.headers.get("Content-Length", ""))
        except ValueError:
            return self.reply(411)
        if not 0 < length <= MAX_BODY:
            return self.reply(413)
        try:
            blob = json.loads(self.rfile.read(length))["d"]
            if not isinstance(blob, str) or not BLOB.match(blob):
                raise ValueError
        except (ValueError, KeyError, TypeError):
            return self.reply(400)
        with lock:
            slots[name] = (blob, time.monotonic())
        self.reply(200)

    def do_DELETE(self):
        name = self.slot()
        if name is None:
            return
        with lock:
            slots.pop(name, None)
        self.reply(200)


def make_server(token, port):
    handler = type("BoundHandler", (Handler,), {"token": token})
    server = ThreadingHTTPServer(("127.0.0.1", port), handler)
    server.daemon_threads = True
    return server


if __name__ == "__main__":
    make_server(load_token(), int(os.environ.get("TWOPIN_PORT", "8787"))).serve_forever()
