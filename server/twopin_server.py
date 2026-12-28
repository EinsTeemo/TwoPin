#!/usr/bin/env python3
"""TwoPin relay. Holds the newest encrypted position of each phone, and encrypted
messages and photos until the other phone has stored them. All of it stays in RAM.

It never sees coordinates, texts or photos: the phones encrypt them before upload, and the
key never reaches this server. Nothing is written to disk and nothing is logged.

A phone that wants it is alerted through ntfy when it does not fetch a message
within seconds. ntfy only gets a random name and the words "New message".
"""
import hmac
import json
import os
import pathlib
import re
import secrets
import threading
import time
import urllib.request
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer

MAX_BODY = 4096
MAX_AGE = 24 * 3600
ROUTE = re.compile(r"^/v1/([ab])$")
MAIL_BODY = 8192  # setup-nginx.sh allows 8k too
MAIL_AGE = 7 * 24 * 3600
MAIL_COUNT = 500
MAX_WAIT = 50  # nginx gives up after 60 seconds
MAIL_ROUTE = re.compile(r"^/v1/mail/([ab])(?:/([0-9a-f]{32}))?(?:\?wait=(\d{1,2}))?$")
FILE_BODY = 8 * 1024 * 1024  # setup-nginx.sh allows a little more
FILE_TOTAL = 64 * 1024 * 1024  # for each phone; twopin.service sets the limit of the whole process
FILE_ROUTE = re.compile(r"^/v1/file/([ab])/([0-9a-f]{32})$")
NTFY = os.environ.get("TWOPIN_NTFY", "https://ntfy.sh")  # empty switches alerts off
NTFY_AFTER = 3
NTFY_RETRY = (5, 30)
TOPIC = re.compile(r"^twopin-[0-9a-f]{32}$")
BLOB = re.compile(r"^[A-Za-z0-9+/]+={0,2}$")

slots = {}
lock = threading.Lock()

# Waiting messages per receiving phone: {id: (blob, time, alerted)}, oldest first.
mail = {"a": {}, "b": {}}
# Waiting photos per receiving phone: {id: (bytes, time)}. Same lifetime as the message that belongs to it.
files = {"a": {}, "b": {}}
arrived = threading.Condition(lock)
# Changes with every start. It tells the phones that waiting messages were lost and must be sent again.
EPOCH = secrets.token_hex(8)


def waiting(box, store=mail):
    """Messages or photos for one phone, without expired ones. Call with the lock held."""
    old = time.monotonic() - MAIL_AGE
    for key in [k for k, entry in store[box].items() if entry[1] < old]:
        del store[box][key]
    return store[box]


def alert(name, topic):
    """Tells ntfy about messages that the phone has not fetched. One alert covers all of them."""
    with lock:
        box = waiting(name)
        new = [k for k, entry in box.items() if not entry[2]]
        for k in new:
            box[k] = (*box[k][:2], True)
    if not new:
        return
    request = urllib.request.Request(
        f"{NTFY}/{topic}", b"New message", {"Title": "TwoPin", "Click": "twopin://chat", "Cache": "no"}, method="POST")
    for pause in (*NTFY_RETRY, None):
        try:
            urllib.request.urlopen(request, timeout=10).close()
            return
        except OSError:
            if pause is None:
                return
            time.sleep(pause)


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
        raw = isinstance(data, bytes)
        body = data if raw else json.dumps(data if data is not None else {}).encode()
        self.send_response(code)
        self.send_header("Content-Type", "application/octet-stream" if raw else "application/json")
        self.send_header("Content-Length", str(len(body)))
        self.send_header("Cache-Control", "no-store")
        self.send_header("X-Accel-Buffering", "no")  # nginx must not park answers in a file
        if code >= 400:
            self.send_header("Connection", "close")
            self.close_connection = True
        self.end_headers()
        self.wfile.write(body)

    def match(self, route):
        """Returns the parts of the path, or None after sending an error."""
        given = self.headers.get("Authorization", "").encode("utf-8", "replace")
        if not hmac.compare_digest(given, ("Bearer " + self.token).encode()):
            self.reply(401)
            return None
        match = route.match(self.path)
        if not match:
            self.reply(404)
            return None
        return match.groups()

    def slot(self):
        parts = self.match(ROUTE)
        return parts and parts[0]

    def length(self, limit):
        """Returns the size of the upload, or None after sending an error."""
        try:
            length = int(self.headers.get("Content-Length", ""))
        except ValueError:
            return self.reply(411)
        if not 0 < length <= limit:
            return self.reply(413)
        return length

    def blob(self, limit):
        """Returns the uploaded text, or None after sending an error."""
        length = self.length(limit)
        if length is None:
            return None
        try:
            blob = json.loads(self.rfile.read(length))["d"]
            if not isinstance(blob, str) or not BLOB.match(blob):
                raise ValueError
            return blob
        except (ValueError, KeyError, TypeError):
            return self.reply(400)

    def is_mail(self):
        return self.path.startswith("/v1/mail/")

    def get_mail(self):
        """Answers at once if messages are waiting, otherwise after up to ?wait= seconds."""
        parts = self.match(MAIL_ROUTE)
        if parts is None:
            return
        box, key, wait = parts
        if key:
            return self.reply(404)
        with lock:
            arrived.wait_for(lambda: waiting(box), min(int(wait or 0), MAX_WAIT))
            found = [{"id": k, "d": entry[0], "p": entry[2]} for k, entry in waiting(box).items()]
        self.reply(200, {"e": EPOCH, "m": found})

    def put_mail(self):
        parts = self.match(MAIL_ROUTE)
        if parts is None:
            return
        name, key, _ = parts
        if not key:
            return self.reply(404)
        blob = self.blob(MAIL_BODY)
        if blob is None:
            return
        with lock:
            box = waiting(name)
            full = key not in box and len(box) >= MAIL_COUNT
            if not full:
                box[key] = (blob, time.monotonic(), key in box and box[key][2])
                arrived.notify_all()
        topic = self.headers.get("X-Notify", "")
        if NTFY and not full and TOPIC.match(topic):
            timer = threading.Timer(NTFY_AFTER, alert, (name, topic))
            timer.daemon = True
            timer.start()
        self.reply(507 if full else 200, {"e": EPOCH})

    def delete_mail(self):
        """Removes one message, or without an id the whole mailbox and its photos."""
        parts = self.match(MAIL_ROUTE)
        if parts is None:
            return
        box, key, _ = parts
        with lock:
            if key:
                mail[box].pop(key, None)
            else:
                mail[box].clear()
                files[box].clear()
        self.reply(200)

    def is_file(self):
        return self.path.startswith("/v1/file/")

    def get_file(self):
        parts = self.match(FILE_ROUTE)
        if parts is None:
            return
        with lock:
            entry = waiting(parts[0], files).get(parts[1])
        if entry:
            self.reply(200, entry[0])
        else:
            self.reply(404)

    def put_file(self):
        parts = self.match(FILE_ROUTE)
        if parts is None:
            return
        length = self.length(FILE_BODY)
        if length is None:
            return
        name, key = parts

        def full():
            return sum(len(entry[0]) for k, entry in waiting(name, files).items() if k != key) + length > FILE_TOTAL

        with lock:
            if full():
                return self.reply(507)
        data = self.rfile.read(length)
        if len(data) != length:
            return self.reply(400)
        with lock:
            late = full()
            if not late:
                files[name][key] = (data, time.monotonic())
        self.reply(507 if late else 200, {"e": EPOCH})

    def delete_file(self):
        parts = self.match(FILE_ROUTE)
        if parts is None:
            return
        with lock:
            files[parts[0]].pop(parts[1], None)
        self.reply(200)

    def do_GET(self):
        if self.path == "/health":
            return self.reply(200, {"ok": True})
        if self.is_mail():
            return self.get_mail()
        if self.is_file():
            return self.get_file()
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
        if self.is_mail():
            return self.put_mail()
        if self.is_file():
            return self.put_file()
        name = self.slot()
        if name is None:
            return
        blob = self.blob(MAX_BODY)
        if blob is None:
            return
        with lock:
            slots[name] = (blob, time.monotonic())
        self.reply(200)

    def do_DELETE(self):
        if self.is_mail():
            return self.delete_mail()
        if self.is_file():
            return self.delete_file()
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
