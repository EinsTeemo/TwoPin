import http.client
import http.server
import json
import threading
import time
import unittest

import twopin_server as t

TOKEN = "x" * 43


class ServerTest(unittest.TestCase):
    def setUp(self):
        t.slots.clear()
        for box in (*t.mail.values(), *t.files.values()):
            box.clear()
        self.srv = t.make_server(TOKEN, 0)
        threading.Thread(target=self.srv.serve_forever, daemon=True).start()

    def tearDown(self):
        self.srv.shutdown()
        self.srv.server_close()

    def call(self, method, path, body=None, token=TOKEN, topic=None):
        c = http.client.HTTPConnection("127.0.0.1", self.srv.server_port, timeout=5)
        c.request(method, path, body, {"Authorization": "Bearer " + token, **({"X-Notify": topic} if topic else {})})
        r = c.getresponse()
        out = r.status, json.loads(r.read())
        c.close()
        return out

    def test_round_trip_and_delete(self):
        self.assertEqual(self.call("GET", "/v1/a")[0], 404)
        self.assertEqual(self.call("PUT", "/v1/a", '{"d":"QUJD"}')[0], 200)
        self.assertEqual(self.call("GET", "/v1/a"), (200, {"d": "QUJD"}))
        self.assertEqual(self.call("GET", "/v1/b")[0], 404)
        self.assertEqual(self.call("PUT", "/v1/a", '{"d":"REVG"}')[0], 200)
        self.assertEqual(self.call("GET", "/v1/a")[1], {"d": "REVG"})
        self.assertEqual(self.call("DELETE", "/v1/a")[0], 200)
        self.assertEqual(self.call("GET", "/v1/a")[0], 404)

    def test_wrong_token(self):
        for m in ("GET", "PUT", "DELETE"):
            self.assertEqual(self.call(m, "/v1/a", token="nope")[0], 401)

    def test_bad_input(self):
        self.assertEqual(self.call("PUT", "/v1/a", "junk")[0], 400)
        self.assertEqual(self.call("PUT", "/v1/a", "[]")[0], 400)
        self.assertEqual(self.call("PUT", "/v1/a", '{"d":"<x>"}')[0], 400)
        self.assertEqual(self.call("PUT", "/v1/a", "x" * 5000)[0], 413)
        self.assertEqual(self.call("GET", "/v1/c")[0], 404)

    def test_expiry(self):
        t.slots["a"] = ("QUJD", t.time.monotonic() - t.MAX_AGE - 1)
        self.assertEqual(self.call("GET", "/v1/a")[0], 404)

    def test_mail(self):
        one, two = "1" * 32, "2" * 32
        self.assertEqual(self.call("GET", "/v1/mail/b"), (200, {"e": t.EPOCH, "m": []}))
        self.assertEqual(self.call("PUT", "/v1/mail/b/" + one, '{"d":"QUJD"}'), (200, {"e": t.EPOCH}))
        self.assertEqual(self.call("PUT", "/v1/mail/b/" + two, '{"d":"REVG"}')[0], 200)
        self.assertEqual(self.call("PUT", "/v1/mail/b/" + one, '{"d":"QUJD"}')[0], 200)  # repeated upload
        self.assertEqual(self.call("GET", "/v1/mail/b?wait=5")[1]["m"], [{"id": one, "d": "QUJD", "p": False}, {"id": two, "d": "REVG", "p": False}])
        self.assertEqual(self.call("GET", "/v1/mail/a")[1]["m"], [])
        self.assertEqual(self.call("DELETE", "/v1/mail/b/" + one)[0], 200)
        self.assertEqual([m["id"] for m in self.call("GET", "/v1/mail/b")[1]["m"]], [two])
        self.assertEqual(self.call("DELETE", "/v1/mail/b")[0], 200)
        self.assertEqual(t.mail["b"], {})

    def test_mail_wakes_waiting_phone(self):
        threading.Timer(0.3, self.call, ("PUT", "/v1/mail/a/" + "3" * 32, '{"d":"QUJD"}')).start()
        start = time.monotonic()
        self.assertEqual(len(self.call("GET", "/v1/mail/a?wait=4")[1]["m"]), 1)
        self.assertLess(time.monotonic() - start, 2)

    def test_mail_limits(self):
        key = "/v1/mail/a/" + "4" * 32
        for m in ("GET", "PUT", "DELETE"):
            self.assertEqual(self.call(m, key, token="nope")[0], 401)
        self.assertEqual(self.call("PUT", key, "x" * 9000)[0], 413)
        self.assertEqual(self.call("PUT", key, '{"d":"<x>"}')[0], 400)
        for path in ("/v1/mail/c", "/v1/mail/a/short", "/v1/mail/a?wait=-1"):
            self.assertEqual(self.call("GET", path)[0], 404)
        for i in range(t.MAIL_COUNT):
            t.mail["a"]["%032x" % i] = ("QUJD", time.monotonic(), False)
        self.assertEqual(self.call("PUT", key, '{"d":"QUJD"}')[0], 507)
        t.mail["a"]["0" * 32] = ("QUJD", time.monotonic() - t.MAIL_AGE - 1, False)
        self.assertEqual(self.call("PUT", key, '{"d":"QUJD"}')[0], 200)  # the expired one made room

    def raw(self, method, path, body=None, token=TOKEN):
        c = http.client.HTTPConnection("127.0.0.1", self.srv.server_port, timeout=5)
        c.request(method, path, body, {"Authorization": "Bearer " + token})
        r = c.getresponse()
        out = r.status, r.read()
        c.close()
        return out

    def test_files(self):
        path, data = "/v1/file/b/" + "1" * 32, bytes(range(256)) * 4000
        for m in ("GET", "PUT", "DELETE"):
            self.assertEqual(self.raw(m, path, token="nope")[0], 401)
        self.assertEqual(self.raw("GET", path)[0], 404)
        self.assertEqual(self.call("PUT", path, data), (200, {"e": t.EPOCH}))
        self.assertEqual(self.raw("GET", path), (200, data))
        self.assertEqual(self.raw("GET", path.replace("/b/", "/a/"))[0], 404)
        self.assertEqual(self.raw("DELETE", path)[0], 200)
        self.assertEqual(self.raw("GET", path)[0], 404)
        for bad in ("/v1/file/b", "/v1/file/b/", "/v1/file/c/" + "1" * 32, "/v1/file/b/../x"):
            self.assertEqual(self.raw("PUT", bad, b"x")[0], 404)
        self.raw("PUT", path, data)
        self.assertEqual(self.call("DELETE", "/v1/mail/b")[0], 200)
        self.assertEqual(t.files["b"], {})

    def test_file_limits(self):
        before = t.FILE_BODY, t.FILE_TOTAL
        t.FILE_BODY, t.FILE_TOTAL = 1000, 2500
        try:
            path = "/v1/file/a/%032x"
            self.assertEqual(self.raw("PUT", path % 1, b"x" * 1001)[0], 413)
            self.assertEqual(self.raw("PUT", path % 1, b"")[0], 413)
            self.assertEqual([self.raw("PUT", path % i, b"x" * 1000)[0] for i in (1, 2, 3, 2)], [200, 200, 507, 200])
            t.files["a"]["%032x" % 1] = (b"x" * 1000, time.monotonic() - t.MAIL_AGE - 1)
            self.assertEqual(self.raw("GET", path % 1)[0], 404)
            self.assertEqual(self.raw("PUT", path % 3, b"x" * 1000)[0], 200)  # the expired one made room
        finally:
            t.FILE_BODY, t.FILE_TOTAL = before

    def test_alert_through_ntfy(self):
        calls = []

        class Ntfy(http.server.BaseHTTPRequestHandler):
            def do_POST(self):
                body = self.rfile.read(int(self.headers["Content-Length"]))
                calls.append((self.path, body, self.headers["Click"], self.headers["Cache"]))
                self.send_response(500 if len(calls) == 1 else 200)
                self.end_headers()

            def log_message(self, *args):
                pass

        ntfy = http.server.HTTPServer(("127.0.0.1", 0), Ntfy)
        threading.Thread(target=ntfy.serve_forever, daemon=True).start()
        before = t.NTFY, t.NTFY_AFTER, t.NTFY_RETRY
        t.NTFY, t.NTFY_AFTER, t.NTFY_RETRY = f"http://127.0.0.1:{ntfy.server_port}", 0.2, (0.1,)
        try:
            topic = "twopin-" + "a" * 32
            box = "/v1/mail/b/"
            self.call("PUT", box + "1" * 32, '{"d":"QUJD"}', topic="../evil")
            self.call("PUT", box + "2" * 32, '{"d":"QUJD"}', topic=topic)
            self.call("DELETE", box[:-1])  # fetched in time
            time.sleep(0.4)
            self.assertEqual(calls, [])
            self.call("PUT", box + "3" * 32, '{"d":"QUJD"}', topic=topic)
            self.call("PUT", box + "4" * 32, '{"d":"QUJD"}', topic=topic)
            time.sleep(0.8)
            self.assertEqual(calls, [("/" + topic, b"New message", "twopin://chat", "no")] * 2)  # a failure and its repeat
            self.assertEqual([m["p"] for m in self.call("GET", "/v1/mail/b")[1]["m"]], [True, True])
            self.call("PUT", box + "3" * 32, '{"d":"QUJD"}', topic=topic)  # repeated upload
            time.sleep(0.4)
            self.assertEqual(len(calls), 2)
        finally:
            t.NTFY, t.NTFY_AFTER, t.NTFY_RETRY = before
            ntfy.shutdown()
            ntfy.server_close()


if __name__ == "__main__":
    unittest.main()
