#!/usr/bin/env python3
"""Unit tests for the zero-dependency Python 3 RVRP v1 runner."""

from __future__ import annotations

import json
import socket
import struct
import threading
import unittest

import example_plugins
from rover_runner import (
    HEADER_STRUCT,
    MAGIC,
    MAX_FRAME_BYTES,
    TYPE_ERROR,
    TYPE_PING,
    TYPE_PONG,
    TYPE_REQ_CALL,
    TYPE_RESP_CALL,
    VERSION_1,
    BufferedFrameReader,
    ProtocolError,
    read_frame,
    write_frame,
)


class PythonRunnerTest(unittest.TestCase):
    def test_ping_pong_and_example_plugins(self) -> None:
        msg_type, payload = example_plugins.runner.dispatch(TYPE_PING, b"")
        self.assertEqual(msg_type, TYPE_PONG)
        self.assertEqual(payload, b"")

        req = {
            "conf": [
                {
                    "name": "py-tag",
                    "value": {
                        "setHeaders": {"X-From-Py": "ok"},
                        "addHeaders": {"X-Trace": "py-1"},
                        "removeHeaders": ["X-Drop"],
                        "rewriteUri": "/v2/orders?a=1",
                        "setRespHeaders": {"X-Resp-Py": "yes"},
                    },
                }
            ],
            "method": "GET",
            "path": "/v1/orders",
            "uri": "/v1/orders?a=1",
            "clientIp": "127.0.0.1",
            "headers": {"X-Drop": "old"},
        }
        resp_type, resp_bytes = example_plugins.runner.dispatch(
            TYPE_REQ_CALL, json.dumps(req).encode("utf-8")
        )
        self.assertEqual(resp_type, TYPE_RESP_CALL)
        resp = json.loads(resp_bytes.decode("utf-8"))
        self.assertEqual(resp["action"], "continue")
        self.assertEqual(resp["setHeaders"]["X-From-Py"], "ok")
        self.assertEqual(resp["rewriteUri"], "/v2/orders?a=1")
        self.assertEqual(resp["setRespHeaders"]["X-Resp-Py"], "yes")

        # py-guard rejects missing/wrong token
        blocked_req = {
            "conf": [{"name": "py-guard", "value": {"header": "X-Api-Token", "token": "valid"}}],
            "method": "POST",
            "path": "/secret",
            "uri": "/secret",
            "clientIp": "10.0.0.5",
            "headers": {"X-Api-Token": "nope"},
        }
        stop_type, stop_bytes = example_plugins.runner.dispatch(
            TYPE_REQ_CALL, json.dumps(blocked_req).encode("utf-8")
        )
        self.assertEqual(stop_type, TYPE_RESP_CALL)
        stop = json.loads(stop_bytes.decode("utf-8"))
        self.assertEqual(stop["action"], "stop")
        self.assertEqual(stop["status"], 403)
        self.assertEqual(stop["headers"]["X-Blocked-By"], "py-guard")

        # unknown plugin returns TYPE_ERROR
        err_type, _ = example_plugins.runner.dispatch(
            TYPE_REQ_CALL,
            json.dumps({"conf": [{"name": "missing"}]}).encode("utf-8"),
        )
        self.assertEqual(err_type, TYPE_ERROR)

    def test_oversized_frame_rejected_before_reading_body(self) -> None:
        left, right = socket.socketpair()
        try:
            bad_header = HEADER_STRUCT.pack(MAGIC, VERSION_1, TYPE_REQ_CALL, MAX_FRAME_BYTES + 1)
            left.sendall(bad_header)
            with self.assertRaises(ProtocolError):
                read_frame(right)
        finally:
            left.close()
            right.close()

    def test_persistent_connection_frame_exchange(self) -> None:
        left, right = socket.socketpair()
        server = threading.Thread(
            target=example_plugins.runner._handle_connection, args=(right,), daemon=True
        )
        server.start()
        try:
            write_frame(left, TYPE_PING, b"")
            frame = read_frame(left)
            self.assertEqual(frame, (TYPE_PONG, b""))

            req = json.dumps(
                {
                    "conf": [
                        {"name": "py-guard", "value": {"header": "X-Key", "token": "k1"}},
                        {"name": "py-tag", "value": {"tag": "t1"}},
                    ],
                    "method": "GET",
                    "path": "/ok",
                    "uri": "/ok",
                    "clientIp": "127.0.0.1",
                    "headers": {"x-key": "k1"},
                }
            ).encode("utf-8")
            write_frame(left, TYPE_REQ_CALL, req)
            reply = read_frame(left)
            assert reply is not None
            self.assertEqual(reply[0], TYPE_RESP_CALL)
            body = json.loads(reply[1].decode("utf-8"))
            self.assertEqual(body["setHeaders"]["X-Py-Guard"], "passed")
            self.assertEqual(body["setHeaders"]["X-Py-Tag"], "t1")
            # Compact JSON omits spaces after ':' and ','
            self.assertNotIn(b": ", reply[1])
            self.assertNotIn(b", ", reply[1])
        finally:
            left.close()
            server.join(timeout=2)

    def test_buffered_frame_reader_coalesced_fragmented_and_large_frames(self) -> None:
        left, right = socket.socketpair()
        try:
            reader = BufferedFrameReader(right, buffer_size=64)

            # 1. Two frames coalesced in one write
            f1 = HEADER_STRUCT.pack(MAGIC, VERSION_1, TYPE_PING, 0)
            p2 = b'{"action":"continue"}'
            f2 = HEADER_STRUCT.pack(MAGIC, VERSION_1, TYPE_RESP_CALL, len(p2)) + p2
            left.sendall(f1 + f2)
            self.assertEqual(reader.read_frame(), (TYPE_PING, b""))
            self.assertEqual(reader.read_frame(), (TYPE_RESP_CALL, p2))

            # 2. Large frame exceeding internal buffer size sent in chunks
            large_payload = b"x" * 1024
            large_frame = (
                HEADER_STRUCT.pack(MAGIC, VERSION_1, TYPE_REQ_CALL, len(large_payload))
                + large_payload
            )

            def _drip() -> None:
                for i in range(0, len(large_frame), 17):
                    left.sendall(large_frame[i : i + 17])

            sender = threading.Thread(target=_drip, daemon=True)
            sender.start()
            self.assertEqual(reader.read_frame(), (TYPE_REQ_CALL, large_payload))
            sender.join(timeout=2)

            # 3. Clean EOF returns None
            left.close()
            self.assertIsNone(reader.read_frame())
        finally:
            left.close()
            right.close()


if __name__ == "__main__":
    unittest.main()
