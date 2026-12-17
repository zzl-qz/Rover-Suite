#!/usr/bin/env python3
"""Zero-dependency Python 3 external plugin runner for Rover Gateway (RVRP v1).

Wire protocol (10-byte big-endian header + UTF-8 JSON payload):
    [0..3]  4B magic: b"RVRP"
    [4]     1B version: 1
    [5]     1B type: 1=REQ_CALL, 2=RESP_CALL, 3=PING, 4=PONG, 255=ERROR
    [6..9]  4B uint32 payload_length (<= MAX_FRAME_BYTES = 1 MiB)
    [10..]  UTF-8 JSON payload
"""

from __future__ import annotations

import argparse
import json
import os
import signal
import socket
import struct
import threading
from typing import Any, Callable, Dict, List, Optional, Tuple

MAGIC = b"RVRP"
VERSION_1 = 1
HEADER_STRUCT = struct.Struct(">4sBBI")
HEADER_BYTES = HEADER_STRUCT.size
MAX_FRAME_BYTES = 1024 * 1024
READ_BUFFER_BYTES = 4096
COMPACT_SEPARATORS = (",", ":")

TYPE_REQ_CALL = 1
TYPE_RESP_CALL = 2
TYPE_PING = 3
TYPE_PONG = 4
TYPE_ERROR = 255


class ProtocolError(ValueError):
    """Raised when an incoming or outgoing RVRP frame violates protocol constraints."""


class StopResponse:
    """Short-circuit HTTP response returned by a plugin to terminate the gateway chain."""

    def __init__(
        self,
        status: int = 403,
        body: str = "",
        content_type: str = "application/json; charset=UTF-8",
        headers: Optional[Dict[str, str]] = None,
    ) -> None:
        self.status = int(status)
        self.body = body
        self.content_type = content_type
        self.headers = dict(headers) if headers else {}

    def to_dict(self) -> Dict[str, Any]:
        payload: Dict[str, Any] = {
            "action": "stop",
            "status": self.status,
            "contentType": self.content_type,
            "body": self.body,
        }
        if self.headers:
            payload["headers"] = self.headers
        return payload


class RequestContext:
    """Request metadata and mutation builder passed into each Python plugin handler."""

    def __init__(self, raw: Dict[str, Any]) -> None:
        self.method: str = str(raw.get("method", ""))
        self.path: str = str(raw.get("path", ""))
        self.uri: str = str(raw.get("uri", self.path))
        self.client_ip: str = str(raw.get("clientIp", ""))
        raw_headers = raw.get("headers") or {}
        self.headers: Dict[str, str] = {
            str(k): str(v) for k, v in raw_headers.items() if isinstance(k, str)
        }
        self._set_headers: Dict[str, str] = {}
        self._add_headers: Dict[str, str] = {}
        self._remove_headers: List[str] = []
        self._rewrite_uri: Optional[str] = None
        self._set_resp_headers: Dict[str, str] = {}
        self._add_resp_headers: Dict[str, str] = {}
        self._remove_resp_headers: List[str] = []
        self._stop_response: Optional[StopResponse] = None

    def header(self, name: str) -> Optional[str]:
        """Case-insensitive request header lookup reflecting mutations by prior plugins."""
        target = name.lower()
        for k, v in reversed(self._set_headers.items()):
            if k.lower() == target:
                return v
        if any(removed.lower() == target for removed in self._remove_headers):
            return None
        for k, v in reversed(self.headers.items()):
            if k.lower() == target:
                return v
        return None

    def set_header(self, name: str, value: str) -> None:
        self._set_headers[name] = value

    def add_header(self, name: str, value: str) -> None:
        self._add_headers[name] = value

    def remove_header(self, name: str) -> None:
        self._remove_headers.append(name)

    def rewrite_uri(self, uri: str) -> None:
        self._rewrite_uri = uri

    def set_resp_header(self, name: str, value: str) -> None:
        self._set_resp_headers[name] = value

    def add_resp_header(self, name: str, value: str) -> None:
        self._add_resp_headers[name] = value

    def remove_resp_header(self, name: str) -> None:
        self._remove_resp_headers.append(name)

    def stop(
        self,
        status: int = 403,
        body: str = "",
        content_type: str = "application/json; charset=UTF-8",
        headers: Optional[Dict[str, str]] = None,
    ) -> StopResponse:
        resp = StopResponse(
            status=status,
            body=body,
            content_type=content_type,
            headers=headers,
        )
        self._stop_response = resp
        return resp

    @property
    def stopped(self) -> Optional[StopResponse]:
        return self._stop_response

    def to_continue_dict(self) -> Dict[str, Any]:
        payload: Dict[str, Any] = {"action": "continue"}
        if self._set_headers:
            payload["setHeaders"] = self._set_headers
        if self._add_headers:
            payload["addHeaders"] = self._add_headers
        if self._remove_headers:
            payload["removeHeaders"] = self._remove_headers
        if self._rewrite_uri is not None:
            payload["rewriteUri"] = self._rewrite_uri
        if self._set_resp_headers:
            payload["setRespHeaders"] = self._set_resp_headers
        if self._add_resp_headers:
            payload["addRespHeaders"] = self._add_resp_headers
        if self._remove_resp_headers:
            payload["removeRespHeaders"] = self._remove_resp_headers
        return payload


PluginFunc = Callable[[RequestContext, Any], Optional[StopResponse]]


class BufferedFrameReader:
    """Persistent buffered RVRP v1 frame reader using recv_into to coalesce header+body reads."""

    def __init__(self, conn: socket.socket, buffer_size: int = READ_BUFFER_BYTES) -> None:
        self._conn = conn
        self._buf = bytearray(max(buffer_size, HEADER_BYTES))
        self._view = memoryview(self._buf)
        self._pos = 0
        self._end = 0

    def _fill_at_least(self, required: int, allow_clean_eof: bool = False) -> bool:
        while self._end - self._pos < required:
            if self._pos > 0:
                remaining = self._end - self._pos
                if remaining > 0:
                    self._buf[:remaining] = self._buf[self._pos : self._end]
                self._pos = 0
                self._end = remaining
            nread = self._conn.recv_into(self._view[self._end :])
            if nread == 0:
                if allow_clean_eof and self._end == 0:
                    return False
                raise EOFError("unexpected EOF while reading RVRP frame")
            self._end += nread
        return True

    def read_frame(self) -> Optional[Tuple[int, bytes]]:
        """Read one RVRP v1 frame from the buffered stream. Returns None on clean EOF."""
        if not self._fill_at_least(HEADER_BYTES, allow_clean_eof=True):
            return None
        magic, version, msg_type, payload_len = HEADER_STRUCT.unpack_from(self._buf, self._pos)
        self._pos += HEADER_BYTES
        if magic != MAGIC:
            raise ProtocolError("invalid RVRP magic bytes")
        if version != VERSION_1:
            raise ProtocolError(f"unsupported RVRP version: {version}")
        if payload_len > MAX_FRAME_BYTES:
            raise ProtocolError(
                f"RVRP payload length {payload_len} exceeds max {MAX_FRAME_BYTES}"
            )
        if payload_len == 0:
            if self._pos == self._end:
                self._pos = 0
                self._end = 0
            return msg_type, b""

        if payload_len <= len(self._buf):
            self._fill_at_least(payload_len, allow_clean_eof=False)
            payload = bytes(self._view[self._pos : self._pos + payload_len])
            self._pos += payload_len
            if self._pos == self._end:
                self._pos = 0
                self._end = 0
            return msg_type, payload

        out = bytearray(payload_len)
        out_view = memoryview(out)
        avail = self._end - self._pos
        offset = 0
        if avail > 0:
            take = min(avail, payload_len)
            out_view[:take] = self._view[self._pos : self._pos + take]
            self._pos += take
            offset = take
            if self._pos == self._end:
                self._pos = 0
                self._end = 0
        while offset < payload_len:
            nread = self._conn.recv_into(out_view[offset:])
            if nread == 0:
                raise EOFError("unexpected EOF while reading RVRP frame")
            offset += nread
        return msg_type, bytes(out)


def recv_exact(conn: socket.socket, size: int, allow_clean_eof: bool = False) -> Optional[bytes]:
    """Read exact `size` bytes from a blocking socket using recv_into; handles partial reads cleanly."""
    if size == 0:
        return b""
    buf = bytearray(size)
    view = memoryview(buf)
    received = 0
    while received < size:
        nread = conn.recv_into(view[received:])
        if nread == 0:
            if allow_clean_eof and received == 0:
                return None
            raise EOFError("unexpected EOF while reading RVRP frame")
        received += nread
    return bytes(buf)


def read_frame(conn: socket.socket) -> Optional[Tuple[int, bytes]]:
    """Read one RVRP v1 frame. Returns None on clean EOF before the header."""
    header = recv_exact(conn, HEADER_BYTES, allow_clean_eof=True)
    if header is None:
        return None
    magic, version, msg_type, payload_len = HEADER_STRUCT.unpack(header)
    if magic != MAGIC:
        raise ProtocolError("invalid RVRP magic bytes")
    if version != VERSION_1:
        raise ProtocolError(f"unsupported RVRP version: {version}")
    if payload_len > MAX_FRAME_BYTES:
        raise ProtocolError(
            f"RVRP payload length {payload_len} exceeds max {MAX_FRAME_BYTES}"
        )
    payload = recv_exact(conn, payload_len, allow_clean_eof=False)
    assert payload is not None
    return msg_type, payload


def write_frame(conn: socket.socket, msg_type: int, payload: bytes) -> None:
    """Write one RVRP v1 frame atomically via sendall."""
    if len(payload) > MAX_FRAME_BYTES:
        raise ProtocolError(
            f"RVRP payload length {len(payload)} exceeds max {MAX_FRAME_BYTES}"
        )
    header = HEADER_STRUCT.pack(MAGIC, VERSION_1, msg_type, len(payload))
    conn.sendall(header + payload if payload else header)


def parse_socket_uri(socket_uri: str) -> Tuple[str, Any]:
    raw = socket_uri.strip()
    if raw.startswith("unix://"):
        path = raw[len("unix://") :]
        if not path.startswith("/") or len(path) <= 1:
            raise ValueError(f"Unix socket must be absolute (unix:///...): {socket_uri}")
        return "unix", path
    if raw.startswith("tcp://"):
        authority = raw[len("tcp://") :]
        if ":" not in authority:
            raise ValueError(f"TCP socket must be tcp://host:port: {socket_uri}")
        host, port_text = authority.rsplit(":", 1)
        port = int(port_text)
        if port < 0 or port > 65535:
            raise ValueError(f"TCP port out of range: {port}")
        return "tcp", (host, port)
    raise ValueError(f"socket must start with unix:/// or tcp://: {socket_uri}")


class RoverRunner:
    """Multi-threaded RVRP v1 server with a clean `@runner.plugin("name")` registration API."""

    def __init__(self) -> None:
        self._plugins: Dict[str, PluginFunc] = {}

    def plugin(self, name: str) -> Callable[[PluginFunc], PluginFunc]:
        """Decorator registering a Python function as a Rover external plugin."""
        plugin_name = name.strip()
        if not plugin_name:
            raise ValueError("plugin name must not be blank")

        def decorator(fn: PluginFunc) -> PluginFunc:
            self._plugins[plugin_name] = fn
            return fn

        return decorator

    def dispatch(self, msg_type: int, payload: bytes) -> Tuple[int, bytes]:
        if msg_type == TYPE_PING:
            return TYPE_PONG, b""
        if msg_type != TYPE_REQ_CALL:
            return TYPE_ERROR, self._encode_error(f"unsupported message type: {msg_type}")
        try:
            req = json.loads(payload)
            if not isinstance(req, dict):
                raise ValueError("REQ_CALL payload must be a JSON object")
            conf_list = req.get("conf")
            if not isinstance(conf_list, list):
                raise ValueError("REQ_CALL missing 'conf' array")
            ctx = RequestContext(req)
            for item in conf_list:
                if not isinstance(item, dict) or not isinstance(item.get("name"), str):
                    raise ValueError("each conf entry must contain string 'name'")
                plugin_name = item["name"]
                handler = self._plugins.get(plugin_name)
                if handler is None:
                    raise ValueError(f"unknown python plugin: {plugin_name}")
                conf_val = item.get("value")
                if conf_val is None:
                    conf_val = {}
                returned = handler(ctx, conf_val)
                stop_resp = returned if isinstance(returned, StopResponse) else ctx.stopped
                if stop_resp is not None:
                    body = json.dumps(
                        stop_resp.to_dict(),
                        ensure_ascii=False,
                        separators=COMPACT_SEPARATORS,
                    ).encode("utf-8")
                    return TYPE_RESP_CALL, body
            body = json.dumps(
                ctx.to_continue_dict(),
                ensure_ascii=False,
                separators=COMPACT_SEPARATORS,
            ).encode("utf-8")
            return TYPE_RESP_CALL, body
        except Exception as exc:
            return TYPE_ERROR, self._encode_error(str(exc))

    def _handle_connection(self, conn: socket.socket) -> None:
        reader = BufferedFrameReader(conn)
        try:
            while True:
                frame = reader.read_frame()
                if frame is None:
                    return
                msg_type, payload = frame
                reply_type, reply_payload = self.dispatch(msg_type, payload)
                write_frame(conn, reply_type, reply_payload)
        except (EOFError, BrokenPipeError, ConnectionResetError, OSError, ProtocolError):
            return
        finally:
            try:
                conn.close()
            except OSError:
                pass

    def serve(self, socket_uri: str) -> None:
        kind, target = parse_socket_uri(socket_uri)
        unix_path: Optional[str] = None
        if kind == "unix":
            unix_path = str(target)
            parent = os.path.dirname(unix_path)
            if parent:
                os.makedirs(parent, exist_ok=True)
            if os.path.exists(unix_path):
                os.unlink(unix_path)
            server = socket.socket(socket.AF_UNIX, socket.SOCK_STREAM)
            server.bind(unix_path)
            server.listen(128)
            ready_uri = f"unix://{unix_path}"
        else:
            host, port = target
            server = socket.socket(socket.AF_INET, socket.SOCK_STREAM)
            server.setsockopt(socket.SOL_SOCKET, socket.SO_REUSEADDR, 1)
            server.bind((host, port))
            server.listen(128)
            bound_host, bound_port = server.getsockname()
            ready_uri = f"tcp://{bound_host}:{bound_port}"

        stop_event = threading.Event()

        def _handle_signal(_signum: int, _frame: Any) -> None:
            stop_event.set()
            try:
                server.close()
            except OSError:
                pass

        for sig in (signal.SIGINT, signal.SIGTERM):
            try:
                signal.signal(sig, _handle_signal)
            except ValueError:
                pass

        print(f"READY {ready_uri}", flush=True)
        try:
            while not stop_event.is_set():
                try:
                    conn, _ = server.accept()
                except OSError:
                    break
                if kind == "tcp":
                    try:
                        conn.setsockopt(socket.IPPROTO_TCP, socket.TCP_NODELAY, 1)
                    except OSError:
                        pass
                worker = threading.Thread(
                    target=self._handle_connection,
                    args=(conn,),
                    daemon=True,
                )
                worker.start()
        finally:
            try:
                server.close()
            except OSError:
                pass
            if unix_path and os.path.exists(unix_path):
                try:
                    os.unlink(unix_path)
                except OSError:
                    pass

    @staticmethod
    def _encode_error(message: str) -> bytes:
        return json.dumps(
            {"message": message},
            ensure_ascii=False,
            separators=COMPACT_SEPARATORS,
        ).encode("utf-8")


def build_arg_parser(default_socket: str = "unix:///tmp/rover-py.sock") -> argparse.ArgumentParser:
    parser = argparse.ArgumentParser(
        description="Rover Gateway Python 3 external plugin runner (RVRP v1)"
    )
    parser.add_argument(
        "--socket",
        "-s",
        default=os.environ.get("ROVER_EXT_SOCKET", default_socket),
        help="Listen socket URI (unix:///path/to/runner.sock or tcp://127.0.0.1:19901)",
    )
    return parser
