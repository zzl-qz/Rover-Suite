"""Zero-dependency Python 3 client for Rover Nameserver HTTP Client API (/v1/client/*)."""

from __future__ import annotations

import json
import threading
import urllib.error
import urllib.parse
import urllib.request
import uuid
from typing import Any, Dict, List, Optional


class RoverNameserverError(RuntimeError):
    """Raised when Nameserver returns a non-2xx HTTP response."""

    def __init__(self, status: int, code: str, message: str, payload: Optional[Dict[str, Any]] = None):
        super().__init__(f"HTTP {status} ({code}): {message}")
        self.status = status
        self.code = code
        self.payload = payload or {}


class RoverNameserverClient:
    """Lightweight HTTP registration, auto-heartbeat, and service discovery client."""

    MAX_RESPONSE_BYTES = 4 * 1024 * 1024

    def __init__(self, base_url: str, token: Optional[str] = None, timeout_seconds: float = 5.0):
        self.base_url = base_url.rstrip("/")
        self.token = token
        self.timeout_seconds = timeout_seconds
        self.session_id = str(uuid.uuid4())
        self._registration: Optional[Dict[str, Any]] = None
        self._stop_event = threading.Event()
        self._heartbeat_thread: Optional[threading.Thread] = None
        self._etag_cache: Dict[str, tuple[str, List[Dict[str, Any]]]] = {}

    def register(
        self,
        service_name: str,
        host: str,
        port: int,
        instance_id: Optional[str] = None,
        weight: int = 100,
        group: Optional[str] = None,
        zone: Optional[str] = None,
        metadata: Optional[Dict[str, str]] = None,
        auto_heartbeat: bool = True,
    ) -> Dict[str, Any]:
        """Register an ephemeral service instance and optionally start background heartbeats."""
        payload: Dict[str, Any] = {
            "serviceName": service_name,
            "instanceId": instance_id or f"{service_name}-{host}:{port}",
            "sessionId": self.session_id,
            "host": host,
            "port": int(port),
            "weight": int(weight),
            "group": group,
            "zone": zone,
            "metadata": metadata or {},
        }
        result = self._post("/v1/client/instances/register", payload)
        self._registration = payload
        if auto_heartbeat:
            interval_ms = int(result.get("heartbeatIntervalMs") or 5000)
            self._start_heartbeat(max(0.5, interval_ms / 1000.0))
        return result

    def heartbeat(self, service_name: Optional[str] = None, instance_id: Optional[str] = None) -> Dict[str, Any]:
        """Send a single heartbeat for the registered instance."""
        svc = service_name or (self._registration["serviceName"] if self._registration else None)
        inst = instance_id or (self._registration["instanceId"] if self._registration else None)
        if not svc or not inst:
            raise ValueError("service_name and instance_id are required before heartbeat")
        return self._post(
            "/v1/client/instances/heartbeat",
            {"serviceName": svc, "instanceId": inst, "sessionId": self.session_id},
        )

    def unregister(self, service_name: Optional[str] = None, instance_id: Optional[str] = None) -> Dict[str, Any]:
        """Stop heartbeats and unregister the instance from Nameserver."""
        self._stop_heartbeat()
        svc = service_name or (self._registration["serviceName"] if self._registration else None)
        inst = instance_id or (self._registration["instanceId"] if self._registration else None)
        if not svc or not inst:
            return {"code": "SKIPPED"}
        try:
            return self._post(
                "/v1/client/instances/unregister",
                {"serviceName": svc, "instanceId": inst, "sessionId": self.session_id},
            )
        finally:
            self._registration = None

    def discover(
        self,
        service_name: str,
        group: Optional[str] = None,
        healthy_only: bool = True,
    ) -> List[Dict[str, Any]]:
        """Query live instances for a service via GET /v1/client/instances (supports ETag 304)."""
        params: Dict[str, str] = {
            "serviceName": service_name,
            "healthyOnly": "true" if healthy_only else "false",
        }
        if group:
            params["group"] = group
        query = urllib.parse.urlencode(params)
        path = f"/v1/client/instances?{query}"
        headers = self._headers(False)
        cached = self._etag_cache.get(path)
        if cached:
            headers["If-None-Match"] = cached[0]
        req = urllib.request.Request(self.base_url + path, headers=headers, method="GET")
        try:
            with urllib.request.urlopen(req, timeout=self.timeout_seconds) as resp:
                raw = resp.read(self.MAX_RESPONSE_BYTES).decode("utf-8")
                data = json.loads(raw) if raw else {}
                instances = list(data.get("instances") or [])
                etag = resp.headers.get("ETag")
                if etag:
                    self._etag_cache[path] = (etag, instances)
                return list(instances)
        except urllib.error.HTTPError as err:
            if err.code == 304 and cached is not None:
                return list(cached[1])
            raise self._http_error(err) from err

    def close(self) -> None:
        """Gracefully stop background heartbeats and unregister if registered."""
        if self._registration is not None:
            try:
                self.unregister()
            except RoverNameserverError:
                pass
        else:
            self._stop_heartbeat()

    def __enter__(self) -> "RoverNameserverClient":
        return self

    def __exit__(self, exc_type: Any, exc: Any, tb: Any) -> None:
        self.close()

    def _start_heartbeat(self, interval_seconds: float) -> None:
        self._stop_heartbeat()
        self._stop_event.clear()

        def _loop() -> None:
            while not self._stop_event.wait(interval_seconds):
                reg = self._registration
                if not reg:
                    break
                try:
                    self.heartbeat(reg["serviceName"], reg["instanceId"])
                except RoverNameserverError as err:
                    if err.status in (404, 409):
                        try:
                            self._post("/v1/client/instances/register", reg)
                        except Exception:
                            pass
                except Exception:
                    pass

        self._heartbeat_thread = threading.Thread(
            target=_loop, name="rover-nameserver-heartbeat", daemon=True
        )
        self._heartbeat_thread.start()

    def _stop_heartbeat(self) -> None:
        self._stop_event.set()
        if self._heartbeat_thread and self._heartbeat_thread.is_alive():
            self._heartbeat_thread.join(timeout=2.0)
        self._heartbeat_thread = None

    def _headers(self, has_body: bool) -> Dict[str, str]:
        headers: Dict[str, str] = {"Accept": "application/json"}
        if has_body:
            headers["Content-Type"] = "application/json; charset=utf-8"
        if self.token:
            headers["Authorization"] = f"Bearer {self.token}"
        return headers

    def _post(self, path: str, payload: Dict[str, Any]) -> Dict[str, Any]:
        body = json.dumps(payload).encode("utf-8")
        req = urllib.request.Request(
            self.base_url + path, data=body, headers=self._headers(True), method="POST"
        )
        return self._send(req)

    def _get(self, path: str) -> Dict[str, Any]:
        req = urllib.request.Request(
            self.base_url + path, headers=self._headers(False), method="GET"
        )
        return self._send(req)

    def _send(self, req: urllib.request.Request) -> Dict[str, Any]:
        try:
            with urllib.request.urlopen(req, timeout=self.timeout_seconds) as resp:
                raw = resp.read(self.MAX_RESPONSE_BYTES).decode("utf-8")
                return json.loads(raw) if raw else {}
        except urllib.error.HTTPError as err:
            raise self._http_error(err) from err

    def _http_error(self, err: urllib.error.HTTPError) -> RoverNameserverError:
        raw = err.read(self.MAX_RESPONSE_BYTES).decode("utf-8", errors="replace")
        try:
            parsed = json.loads(raw) if raw else {}
        except json.JSONDecodeError:
            parsed = {"code": "HTTP_ERROR", "message": raw}
        return RoverNameserverError(
            err.code,
            str(parsed.get("code") or "HTTP_ERROR"),
            str(parsed.get("message") or err.reason),
            parsed,
        )
