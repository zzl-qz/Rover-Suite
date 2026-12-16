"""Unit tests for the zero-dependency Python Rover Nameserver HTTP client."""

import http.server
import json
import sys
import threading
import unittest
import urllib.parse
from pathlib import Path

sys.path.insert(0, str(Path(__file__).resolve().parent))
from rover_nameserver import RoverNameserverClient, RoverNameserverError


class _MockNameserverHandler(http.server.BaseHTTPRequestHandler):
    store = {}
    token = "secret-token"
    revision = 0

    def log_message(self, format, *args):
        return

    def _authorized(self):
        return self.headers.get("Authorization") == f"Bearer {self.token}"

    def _send_json(self, status, payload, extra_headers=None):
        raw = json.dumps(payload).encode("utf-8")
        self.send_response(status)
        self.send_header("Content-Type", "application/json; charset=utf-8")
        self.send_header("Content-Length", str(len(raw)))
        if extra_headers:
            for k, v in extra_headers.items():
                self.send_header(k, v)
        self.end_headers()
        self.wfile.write(raw)

    def do_POST(self):
        if not self._authorized():
            self._send_json(401, {"code": "UNAUTHORIZED", "message": "bad token"})
            return
        length = int(self.headers.get("Content-Length", "0"))
        body = json.loads(self.rfile.read(length).decode("utf-8"))
        if self.path == "/v1/client/instances/register":
            type(self).revision += 1
            key = (body["serviceName"], body["instanceId"])
            self.store[key] = body
            self._send_json(200, {"code": "OK", "revision": self.revision, "heartbeatIntervalMs": 5000})
            return
        if self.path == "/v1/client/instances/heartbeat":
            key = (body["serviceName"], body["instanceId"])
            if key not in self.store:
                self._send_json(404, {"code": "INSTANCE_NOT_FOUND", "message": "missing"})
                return
            self._send_json(200, {"code": "OK", "revision": self.revision})
            return
        if self.path == "/v1/client/instances/unregister":
            key = (body["serviceName"], body["instanceId"])
            self.store.pop(key, None)
            type(self).revision += 1
            self._send_json(200, {"code": "OK", "revision": self.revision})
            return
        self._send_json(404, {"code": "NOT_FOUND", "message": "unknown"})

    def do_GET(self):
        if not self._authorized():
            self._send_json(401, {"code": "UNAUTHORIZED", "message": "bad token"})
            return
        parsed = urllib.parse.urlparse(self.path)
        if parsed.path != "/v1/client/instances":
            self._send_json(404, {"code": "NOT_FOUND", "message": "unknown"})
            return
        qs = urllib.parse.parse_qs(parsed.query)
        svc = (qs.get("serviceName") or [""])[0]
        group = (qs.get("group") or [None])[0]
        etag = f'"epoch-1:{self.revision}:{group or ""}"'
        if self.headers.get("If-None-Match") == etag:
            self.send_response(304)
            self.send_header("ETag", etag)
            self.send_header("Content-Length", "0")
            self.end_headers()
            return
        items = [
            v for (s, _), v in self.store.items()
            if s == svc and (group is None or v.get("group") == group)
        ]
        self._send_json(
            200,
            {"code": "OK", "serviceName": svc, "revision": self.revision, "instances": items},
            extra_headers={"ETag": etag},
        )


class RoverNameserverClientTest(unittest.TestCase):
    def setUp(self):
        _MockNameserverHandler.store = {}
        _MockNameserverHandler.revision = 0
        self.server = http.server.ThreadingHTTPServer(("127.0.0.1", 0), _MockNameserverHandler)
        self.port = self.server.server_address[1]
        self.thread = threading.Thread(target=self.server.serve_forever, daemon=True)
        self.thread.start()

    def tearDown(self):
        self.server.shutdown()
        self.server.server_close()

    def test_register_discover_heartbeat_and_unregister(self):
        base = f"http://127.0.0.1:{self.port}"
        with RoverNameserverClient(base, token="secret-token") as client:
            reg = client.register("py-svc", "10.0.0.8", 8000, group="v1", auto_heartbeat=False)
            self.assertEqual("OK", reg["code"])
            found = client.discover("py-svc", group="v1")
            self.assertEqual(1, len(found))
            self.assertEqual("10.0.0.8", found[0]["host"])
            cached = client.discover("py-svc", group="v1")
            self.assertEqual(1, len(cached))
            self.assertEqual("10.0.0.8", cached[0]["host"])
            hb = client.heartbeat()
            self.assertEqual("OK", hb["code"])
        self.assertEqual([], RoverNameserverClient(base, token="secret-token").discover("py-svc"))

    def test_unauthorized_raises_typed_error(self):
        client = RoverNameserverClient(f"http://127.0.0.1:{self.port}", token="wrong")
        with self.assertRaises(RoverNameserverError) as ctx:
            client.discover("py-svc")
        self.assertEqual(401, ctx.exception.status)


if __name__ == "__main__":
    unittest.main()
