import http.client
import json
import threading
import unittest

import twopin_server as t

TOKEN = "x" * 43


class ServerTest(unittest.TestCase):
    def setUp(self):
        t.slots.clear()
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


if __name__ == "__main__":
    unittest.main()
