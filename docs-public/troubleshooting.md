# Troubleshooting

[简体中文](./troubleshooting.zh-CN.md) · [ROVERCTL CLI (zh-CN)](./ROVERCTL.zh-CN.md) · [Route Plugins (zh-CN)](./ROUTE_PLUGINS.zh-CN.md) · [Documentation index](./README.md)

Use this guide to diagnose common Rover-Suite runtime issues. Start with `roverctl doctor` for an all-in-one check or look up your symptom below, then inspect component logs.

## 1. Symptom table

| Symptom | First checks |
| --- | --- |
| Gateway cannot find an instance | Nameserver TCP address, protocol token, service name and heartbeat interval |
| Admin reports a component offline | Gateway/Nameserver management URL, token and port ACL |
| Configuration update fails | Field type, enum value, hot-reload flag and component logs (note `gateway.loadbalance.strategy` is not hot-updatable) |
| Route returns 404 | `businessPrefix`, `hosts`, `methods`, `conditions`, `stripPrefix`, discovery mode and instance health |
| Route returns 401 / 403 / 429 | Check route-level plugins (`key-auth` / `jwt-auth` / `ip-restriction` / `waf` / `rate-limit` / `ext-plugin-pre-req`) or global rate limiting |
| Route returns 502 | Upstream reachability, TLS certificate verification, HTTP/2 or gRPC scheme, connect timeout and registration state |
| Route returns 503 | Read `X-Rover-Reject-Reason`: `NO_UPSTREAM` (including active health-check eviction), `INFLIGHT_LIMIT`, or `CIRCUIT_OPEN`. Rate limiting is `429` |
| HTTP registration or discovery returns 401 | `Authorization: Bearer` must match the Nameserver protocol token |
| Management API returns 401 | `X-Rover-Admin-Token` must match the target component admin token (`/healthz` and `/readyz` do not require auth) |
| Instances are evicted repeatedly | Heartbeat timeout, network jitter, registered host/port reachability, or overly aggressive active health checks |
| Log volume grows quickly | Access log level and `filters.accessLog` |
| Inbound HTTPS or outbound TLS handshake fails | `rover.gateway.tls.*` PEM cert/key paths, `sniCerts` hostnames, outbound CA trust; see section 4.1 |
| HTTP/2 / gRPC errors or missing trailers | Upstream scheme (`h2://` / `h2c://` / `grpc://` / `grpcs://`), `tls.http2Enabled`, `streamIdleTimeoutSeconds`; see section 4.3 |
| Confirm the current outbound or I/O implementation | Read `outbound=` (default `netty`) and `ioTransport=` (`auto` is usually `epoll` in Linux containers) in the startup log |

## 2. Check component health first (`roverctl doctor` & K8s probes)

### 2.1 One-command cluster diagnostics (`roverctl doctor`)

If you have built [`roverctl`](./ROVERCTL.zh-CN.md), run a single command to inspect Gateway status, route revision, registered plugins, instance isolation store, metrics self-check, and Nameserver status:

```bash
roverctl doctor \
  --gateway http://127.0.0.1:80 \
  --nameserver http://127.0.0.1:8889 \
  --token "<admin-token>"

# Skip Nameserver check in static routing mode
roverctl doctor --gateway http://127.0.0.1:80 --skip-nameserver
```

`roverctl doctor` reports any failed check, unhealthy isolation store, or metrics self-check mismatch and exits with status `1`.

### 2.2 Direct probe and management health endpoints

Gateway exposes unauthenticated K8s/LB probes `/healthz` (liveness) and `/readyz` (readiness; flips to `503` immediately during graceful shutdown), alongside the management health endpoint `/_manage/health` on both Gateway and Nameserver (include `X-Rover-Admin-Token` when configured):

```bash
# K8s liveness / readiness probes (no auth required)
curl -i http://127.0.0.1:80/healthz
curl -i http://127.0.0.1:80/readyz

# Management health endpoints
curl -H "X-Rover-Admin-Token: <gateway-admin-token>" \
  http://127.0.0.1:80/_manage/health

curl -H "X-Rover-Admin-Token: <nameserver-admin-token>" \
  http://127.0.0.1:8889/_manage/health
```

If health checks fail, verify bind address, port mapping, firewall rules and tokens.

## 3. Gateway cannot find an instance

Check these items in order:

1. Nameserver is running at the address configured by Gateway.
2. The selected route target's `serviceName` and `group` match the provider.
3. Java Starter, [`clients/`](../clients/README.md) SDK, or HTTP Registrar registered successfully.
4. Protocol tokens match.
5. The registered `host:port` is reachable from the Gateway process.
6. If active health checks are enabled (`rover.gateway.healthCheck.enabled: true`), verify instances have not been marked unhealthy by probes (see section 4.4).

If Gateway starts before Nameserver, discovery may be completed by the next reconciliation round. The default delay can be about 30 seconds.

## 4. Route returns 404 and protocol/plugin/probe diagnostics

404 usually means route matching or path rewriting did not match the request.

| Field | Check |
| --- | --- |
| `businessPrefix` | The request path matches this prefix (or `:param` / `*wildcard` pattern) |
| `hosts` / `methods` / `conditions` / `priority` | Radix multi-dimensional route constraints match the request's `Host`, HTTP method, headers, or query parameters |
| `stripPrefix` | The upstream path is rewritten as expected |
| `targets[].serviceName` / `group` | Nameserver has healthy instances for this service and group |
| `targetUrl/targetUrls` | Static upstreams and schemes (`http://`, `https://`, `h2://`, `h2c://`, `grpc://`, `grpcs://`) are reachable |

Routes managed via Admin or `roverctl` are stored in the Gateway route transaction store (default embedded SQLite file `config/routes.overlay.json.state.db`, or `mysql` / `postgresql` / legacy `h2` via `rover.gateway.storage.type`) and override YAML (legacy `routes.overlay.json` is only a one-time migration input). Do not delete the database or witness to unlock writes; see [recovery rules](gateway-operation-receipts.zh-CN.md).

### 4.1 Native TLS / SNI certificates and outbound HTTPS / WSS

Gateway natively supports **inbound TLS / SNI / ALPN (`h2` / `http/1.1`)**, and the default `outbound=netty` client natively forwards `http://`, `https://`, `ws://`, `wss://`, HTTP/2, and gRPC. You **no longer** need to switch `proxy.outbound` to `jdk` for HTTPS upstreams (`rover.gateway.proxy.outbound: jdk` is kept solely as a legacy HTTP/1.1+HTTPS rollback/comparison path and does not support HTTP/2 or gRPC multiplexing).

Check in order when TLS handshakes or certificates fail:

1. **Inbound cert & key**: when `rover.gateway.tls.enabled: true`, both `certPath` and `keyPath` are required and must point to readable PEM cert chain and PKCS#8 private key files (provide `keyPassword` if encrypted).
2. **SNI hostname matching**: confirm the client TLS ClientHello SNI hostname matches a key in `rover.gateway.tls.sniCerts` (unmatched hosts fall back to the default `certPath` / `keyPath`).
3. **TLS protocol versions**: defaults to `TLSv1.3` and `TLSv1.2` (`rover.gateway.tls.protocols`); upgrade legacy clients rather than downgrading protocol security.
4. **Outbound HTTPS / WSS certificate verification failure (502)**: for self-signed or private-CA upstreams, configure `rover.gateway.tls.outboundTrustCertPath` with your CA PEM bundle; reserve `outboundInsecureSkipVerify: true` strictly for local/dev troubleshooting.

### 4.2 WAF and route-level plugin rejections

When requests return `401` / `403` / `429` / custom statuses before reaching the upstream, or headers/paths are rewritten, inspect route-level plugins (see [ROUTE_PLUGINS.zh-CN.md](./ROUTE_PLUGINS.zh-CN.md)):

1. **Inspect active plugins & templates**: call `GET /_manage/plugins` (with `X-Rover-Admin-Token`) to verify registered plugins, `pluginConfigs` templates, and per-route attachments.
2. **Check common short-circuit plugins**:
   - `waf`: returns `403` in `block` mode when `sqli` / `xss` / `path-traversal` / `cmd-injection` / `ssrf` / `scanner` or `customKeywords` rules match; use `mode: log` first during rollout to detect false positives (default `maxInspectChars` is `4096`).
   - `ip-restriction`: blacklist takes precedence over whitelist; behind a reverse proxy (Nginx / SLB), verify client IP extraction.
   - `key-auth` / `jwt-auth`: verify header name (default `X-API-Key` / `Authorization: Bearer `), HMAC algorithm (`HS256`/`HS384`/`HS512`; `alg: none` is always rejected), `issuer` / `audience` / `exp`, and `clockSkewSeconds`.
   - `rate-limit`: route-level `rate-limit` returns `429` (and automatically bypasses global `RateLimitFilter`); check `key` (`route`/`ip`/`path`/`header:<Name>`) and quota limits.
   - `ext-plugin-pre-req`: verify the external Rust/Python runner ([`ext-runners/`](../ext-runners/README.md)) is listening on the configured `socket` (`unix://...` or `tcp://...`), check `timeoutMillis`, and decide whether `allowDegradation: true` should fail open when the runner is unreachable.
3. **Emergency kill switch & rollback**: without restarting Gateway, push `"_disabled": true` via `PUT /_manage/routes/plugins` to disable a misbehaving plugin atomically, or call `POST /_manage/routes/rollback` to restore the previous `revision`.

### 4.3 HTTP/2 (`h2` / `h2c`) and gRPC bidirectional streaming / trailers

On TLS listeners Gateway negotiates `h2` / `http/1.1` via ALPN (`rover.gateway.tls.http2Enabled` defaults to `true`), and on cleartext listeners `Http2CleartextDetector` auto-detects HTTP/2 Prior Knowledge (`h2c` / cleartext gRPC). Outbound HTTP/2 and gRPC traffic is multiplexed by `NettyHttp2UpstreamClient`.

Checklist:

1. **Verify upstream scheme**: use `h2c://host:port` or `grpc://host:port` for cleartext HTTP/2/gRPC upstreams, and `h2://host:port` or `grpcs://host:port` for TLS upstreams. Ensure `rover.gateway.proxy.outbound` stays on default `netty` (`jdk` does not multiplex HTTP/2 or gRPC).
2. **Verify gRPC detection & trailers**: Gateway identifies gRPC via the `Content-Type: application/grpc` prefix and preserves unary, server-streaming, client-streaming, and bidirectional streams along with trailing `grpc-status` / `grpc-message` headers. Make sure any front proxy does not rewrite `Content-Type` or downgrade the connection to HTTP/1.1.
3. **Investigate stream resets or `DEADLINE_EXCEEDED`**: for long-lived streaming RPCs, check per-route `requestTimeoutMillis` and `streamIdleTimeoutSeconds` (plus inbound `idleTimeoutSeconds`). Upstream connect failures or timeouts on HTTP/2 gRPC channels are automatically mapped to the corresponding `grpc-status` (e.g., `DEADLINE_EXCEEDED`).

### 4.4 Active health checks and `/healthz` / `/readyz` probes

1. **Upstreams unexpectedly evicted (`503 NO_UPSTREAM`)**: inspect `rover.gateway.healthCheck`—for `type: http`, check `httpPath` (default `/health`), `expectedStatuses` (default `200..299`), `timeoutMillis` (default `1500`), and `unhealthyThreshold` (default `3`); if upstreams only expose a TCP port without an HTTP health route, use `type: tcp`. Active health checking is disabled by default (`enabled: false`) and requires a Gateway restart to enable or change.
2. **`/readyz` returns `503`**: `/healthz` checks process liveness only, whereas `/readyz` immediately returns `503` before startup completes or once graceful shutdown begins so K8s/LB stops routing new traffic. If `/readyz` stays `503` during steady state, inspect startup logs for bind, route-loading, or state-store initialization errors.

## 5. Route returns 502 or 503

502 usually points to upstream connection or response failures. 503 usually means no healthy instance, resource pressure or plugin rejection.

Check Gateway logs for the matched route and selected upstream. Then verify upstream process state, port reachability, Nameserver health and custom Filter behavior.

Select the route in Admin's metrics diagnostics to compare version requests, 5xx, connect failures, timeouts, and
instance P95. No-upstream/all-circuit-open rejects are cumulative; combine them with window samples. Empty instance
rows may simply mean no traffic and do not prove health.

## 6. Configuration changes do not take effect

Configuration precedence:

```text
classpath default YAML
  ↓
external config/rover-*.yml
  ↓
Admin runtime overlay
```

When `rover.gateway.adminEnabled: true`, runtime values saved by Admin are written to `config/gateway-runtime.overlay.json`. They override matching YAML fields on the next startup.

## 7. Debug logging

```xml
<logger name="com.rover.gateway.core.filter" level="DEBUG"/>
<logger name="com.rover.nameserver.core.server.NameserverServerHandler" level="DEBUG"/>
```

Restore the default level after diagnosis to avoid long-term disk and I/O overhead.

## 8. Investigate latency and capacity

Start with the live Admin dashboard for traffic and process resources, then open metrics diagnostics for global P99,
route versions, and upstream instances. Use request tracing for individual slow requests. See the
[Admin guide](./admin-guide.md) for metric semantics and the [Performance Report](./performance-report.md) for capacity
tests, reproducible commands, and their limits.
