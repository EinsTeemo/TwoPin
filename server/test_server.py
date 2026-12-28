import http.client
import json
import threading
import time
import unittest

import twopin_server as t

TOKEN = "x" * 43


class ServerTest(unittest.TestCase):
    def setUp(self):
        t.slots.clear()
        for box in t.mail.values():
            box.clear()
        self.srv = t.make_server(TOKEN, 0)
        threading.Thread(target=self.srv.serve_forever, daemon=True).start()

    def tearDown(self):
        self.srv.shutdown()
        self.srv.server_close()

    def call(self, method, path, body=None, token=TOKEN):
        c = http.client.HTTPConnection("127.0.0.1", self.srv.server_port, timeout=5)
        c.request(method, path, body, {"Authorization": "Bearer " + token})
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
        self.assertEqual(self.call("GET", "/v1/mail/b?wait=5")[1]["m"], [{"id": one, "d": "QUJD"}, {"id": two, "d": "REVG"}])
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
            t.mail["a"]["%032x" % i] = ("QUJD", time.monotonic())
        self.assertEqual(self.call("PUT", key, '{"d":"QUJD"}')[0], 507)
        t.mail["a"]["0" * 32] = ("QUJD", time.monotonic() - t.MAIL_AGE - 1)
        self.assertEqual(self.call("PUT", key, '{"d":"QUJD"}')[0], 200)  # the expired one made room


if __name__ == "__main__":
    unittest.main()
