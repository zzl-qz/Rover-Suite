# Service Registration

[简体中文](./service-registration.zh-CN.md) · [Documentation index](./README.md)

Rover-Suite offers two provider registration paths that share one Nameserver registry:

| Provider / Consumer | Recommended path | Capability |
| :--- | :--- | :--- |
| Spring Boot / Java | `rover-nameserver-starter` over TCP `8888` | Registration lifecycle plus full Java client query/subscription capabilities |
| Python, Node.js, Go | [`clients/` zero-dependency SDKs](../clients/README.md) over HTTP `8889` | Provider register, heartbeat, deregister + consumer discovery (`GET /v1/client/instances` with `ETag`/`If-None-Match` 304 caching) |
| Long-running PHP, C++, or minimal integration | [`examples/http-registration/`](../examples/http-registration/README.md) small HTTP Registrars over HTTP `8889` | Lightweight provider register/heartbeat/deregister state machine; can also call `GET /v1/client/instances` directly |

Choose the transport for the language. The Gateway discovers instances through the TCP query/subscription path;
business traffic supports HTTP/1.1, HTTPS, HTTP/2 (`h2`/`h2c`), gRPC, SSE, and WebSocket (`ws`/`wss`).

## 1. Nameserver prerequisites

Java registration works on the default TCP listener. HTTP registration is opt-in:

```yaml
rover:
  nameserver:
    port: 8888
    managePort: 8889
    manageBindHost: 10.0.0.10
    token: "replace-with-a-private-protocol-token"
    clientApiEnabled: true
```

`clientApiEnabled` is a startup setting, so restart Nameserver after changing it. The HTTP Registration API
(named Client API in internal configuration) and `/_manage/**` share port `8889`, but use different authorization
domains:

- `/v1/client/**`: `Authorization: Bearer <rover.nameserver.token>`
- `/_manage/**`: `X-Rover-Admin-Token: <rover.nameserver.adminToken>`

The bundled configuration intentionally leaves tokens empty for zero-config use on a local or trusted network.
HTTP registration does not force authentication. When a deployment crosses a trust boundary, configure a protocol
token, narrow the bind address, and restrict the port at the network layer as needed.

## 2. Java Spring Boot Starter

### 2.1 Install and add the dependency

The current `1.0.0-SNAPSHOT` is built from source. Install it locally first:

```bash
mvn clean install -DskipTests
```

Then add:

```xml
<dependency>
    <groupId>com.rover</groupId>
    <artifactId>rover-nameserver-starter</artifactId>
    <version>1.0.0-SNAPSHOT</version>
</dependency>
```

No annotation or startup-class code is required. Spring Boot discovers the auto-configuration from the Starter.

### 2.2 Configure the provider

```yaml
spring:
  application:
    name: order-service

server:
  port: 8081

rover:
  nameserver:
    enabled: true
    address: 10.0.0.10:8888
    token: "replace-with-the-same-protocol-token"
    host: 10.0.1.20
    instance-id: order-pod-7c9f
    weight: 100
    ephemeral: true
    heartbeat-interval-ms: 5000
```

`service-name` falls back to `spring.application.name`. `port` falls back to the actual Web Server port.
`instance-id` falls back to the resolved `host:port`, but a Pod UID or deployment-instance ID is safer when
addresses may be reused. `host` must be reachable from Gateway; do not use loopback across hosts or Pods.

Common options:

| Key under `rover.nameserver` | Default | Purpose |
| :--- | :--- | :--- |
| `enabled` | `true` | Enable Starter lifecycle |
| `address` | `127.0.0.1:8888` | Nameserver TCP address |
| `service-name` | `spring.application.name` | Registered service name |
| `instance-id` | resolved `host:port` | Unique instance key within a service |
| `host`, `port` | auto-detected | Address advertised to Gateway |
| `group`, `zone`, `metadata` | empty | Placement and custom metadata; for grouped routing, `group` must match the route target |
| `weight` | `100` | Load-balancing weight |
| `ephemeral` | `true` | Remove after disconnect/expiry |
| `token` | empty | Nameserver protocol token |
| `connect-timeout-ms`, `request-timeout-ms` | `3000` | TCP operation timeouts |
| `heartbeat-interval-ms` | `5000` | Heartbeat fixed delay |
| `auto-reconnect`, `reconnect-interval-ms` | `true`, `3000` | Connection recovery |
| `register-retry-interval-ms` | `5000` | Initial registration fixed retry delay |

The lifecycle registers after `ApplicationReadyEvent`, retries while Nameserver is unavailable, replays state
after reconnect, and performs best-effort deregistration during normal shutdown.

### 2.3 Current group boundary

Registry identity is always `serviceName + instanceId`; `group` is a query, subscription, and routing filter rather
than part of the instance key. `group` is a **general-purpose business group** (environments, tenants, data centres);
versioned routing merely reuses it as the gray dimension, so it is not itself a version field.

Multi-group snapshot pushes are now keyed by `service+group`, and the client cache never falls back to the
whole-service cache for a specific group, so several non-empty groups under one `serviceName` no longer leak
instances into each other. Two caveats remain: Gateway subscriptions and the local cache are per
`(serviceName, group)`, so a group with no snapshot yet answers `503` instead of borrowing another group (that is
deliberate); and `group` is only a filter dimension — do not treat it as a hard tenant boundary, since the
registration and query APIs do not authenticate tenants.

## 3. HTTP+JSON registration and discovery

The HTTP Client API (`/v1/client/**`) provides two capabilities for non-Java services:

1. **Ephemeral provider registration lifecycle**:

```text
business listener ready
  → POST /v1/client/instances/register (full instance payload)
  → POST /v1/client/instances/heartbeat (fixed-schedule lease renewal)
  → POST /v1/client/instances/unregister (one-shot graceful deregistration)
```

2. **Lightweight HTTP service discovery (with `ETag` 304 caching)**:

```text
GET /v1/client/instances?serviceName=<name>&group=<group>&healthyOnly=true
  ← 200 OK + ETag + { code, epoch, serviceName, group, healthyOnly, revision, serverTimeMillis, instances }
  → subsequent polls send If-None-Match: <ETag>; unchanged directory returns 304 Not Modified (empty body)
```

There is no Agent, sidecar, extra JAR, or server-side active probe. The Nameserver stores leases in memory and
removes an abnormally stopped instance after expiry. Discovery shares the same `Authorization: Bearer <token>`
authentication domain.

### 3.1 Zero-dependency SDKs and reference implementations

- **Recommended zero-dependency SDKs (register + heartbeat + deregister + `ETag` 304 discovery)**: see [`clients/README.md`](../clients/README.md)

| Language | Path | Capabilities |
| :--- | :--- | :--- |
| Python 3 | [`clients/python/rover_nameserver.py`](../clients/python/rover_nameserver.py) | Zero pip dependencies; context manager, background heartbeat, and `discover()` ETag 304 cache |
| Node.js 18+ | [`clients/node/rover-nameserver.mjs`](../clients/node/rover-nameserver.mjs) | Zero npm dependencies; pure ESM `fetch`, background heartbeat, and `discover()` ETag 304 cache |
| Go 1.21+ | [`clients/go/roverclient.go`](../clients/go/roverclient.go) | Zero external dependencies; stdlib `net/http`, `Register` / `StartHeartbeat` / `Unregister` / `Discover` ETag 304 cache |

- **Lightweight Registrar source references (provider-only state machine, including PHP and C++)**:

| Language | Implementation | Runtime note |
| :--- | :--- | :--- |
| Node.js | [Registrar](../examples/http-registration/node/rover_registrar.js) | Use one owner in cluster mode |
| Python | [Registrar](../examples/http-registration/python/rover_registrar.py) | Integrate with application lifespan |
| Go | [Registrar package](../examples/http-registration/go/README.md) | Standard library, Go 1.20+ |
| PHP | [Long-running process guide](../examples/http-registration/php/README.md) | CLI/Swoole/RoadRunner/Octane; not request-scoped PHP-FPM |
| C++ | [C++20/libcurl guide](../examples/http-registration/cpp/README.md) | C++20, libcurl, Threads |

The complete Registrar overview is in [`examples/http-registration/README.md`](../examples/http-registration/README.md).

### 3.2 Identity and ownership

- `serviceName`: route-facing service name.
- `instanceId`: unique reachable replica within that service; prefer Pod UID, container instance ID, or
  `host:port` when reuse is controlled.
- `sessionId`: UUID generated once per business process start and reused for all three operations.

The registry key is `serviceName + instanceId`. A new session registering the same key takes ownership
(last-register-wins). Heartbeat or deregistration from the old session receives `409 STALE_SESSION`. Session IDs
do not order concurrent starts, so every live replica must use a unique `instanceId`.

### 3.3 Lifecycle behavior

The supplied references use:

- Immediate register after the business port is ready.
- Fixed-delay register retry every 5 seconds; no exponential backoff.
- Fixed-delay heartbeat every 5 seconds.
- 3-second request timeout and at most one in-flight request.
- Network errors, `408`, `429`, and `5xx`: retry after the fixed delay.
- Only heartbeat `404` with exact code `INSTANCE_NOT_FOUND`: immediately submit the full register request.
- Other `4xx`, including generic `404 NOT_FOUND` and `409 STALE_SESSION`: stop and surface a permanent error.
- Graceful shutdown: stop scheduling and attempt deregistration once without blocking exit indefinitely.

Configurable reference implementations reject retry or heartbeat intervals above 8 seconds. With the default
30-second expiry and 5-second scan, an abnormal HTTP process exit is normally removed roughly 30–35 seconds after
its last accepted heartbeat.

### 3.4 Manual protocol smoke test

The commands below assume `rover.nameserver.token` is `rover-dev-token`. Use one UUID for the complete sequence
and start a real business listener before treating the registration as production traffic:

```bash
export ROVER_NAMESERVER_TOKEN='rover-dev-token'

curl -i -X POST http://127.0.0.1:8889/v1/client/instances/register \
  -H 'Content-Type: application/json' \
  -H "Authorization: Bearer ${ROVER_NAMESERVER_TOKEN}" \
  --data '{"serviceName":"http-demo","instanceId":"local-18080","sessionId":"11f1b8a4-f588-4a68-a74d-34354013ac4d","host":"127.0.0.1","port":18080,"weight":100,"metadata":{"language":"curl"}}'

curl -i -X POST http://127.0.0.1:8889/v1/client/instances/heartbeat \
  -H 'Content-Type: application/json' \
  -H "Authorization: Bearer ${ROVER_NAMESERVER_TOKEN}" \
  --data '{"serviceName":"http-demo","instanceId":"local-18080","sessionId":"11f1b8a4-f588-4a68-a74d-34354013ac4d"}'

# Discover healthy instances (first call returns 200 + ETag; re-polling with If-None-Match returns 304 when unchanged)
curl -i "http://127.0.0.1:8889/v1/client/instances?serviceName=http-demo&healthyOnly=true" \
  -H "Authorization: Bearer ${ROVER_NAMESERVER_TOKEN}"

curl -i "http://127.0.0.1:8889/v1/client/instances?serviceName=http-demo&healthyOnly=true" \
  -H "Authorization: Bearer ${ROVER_NAMESERVER_TOKEN}" \
  -H 'If-None-Match: "<replace-with-etag-from-previous-response>"'

curl -i -X POST http://127.0.0.1:8889/v1/client/instances/unregister \
  -H 'Content-Type: application/json' \
  -H "Authorization: Bearer ${ROVER_NAMESERVER_TOKEN}" \
  --data '{"serviceName":"http-demo","instanceId":"local-18080","sessionId":"11f1b8a4-f588-4a68-a74d-34354013ac4d"}'
```

Success requires HTTP `200` and JSON `code: "OK"` (or HTTP `304 Not Modified` on conditional discovery cache hits). The complete field constraints, response schema, and stable
machine codes are defined by the [OpenAPI v1 contract](../rover-nameserver-core/src/main/resources/openapi/rover-registration-v1.yaml).

### 3.5 Multi-worker rule

One externally reachable endpoint or Pod must have one Registrar owner. Node cluster, Gunicorn/uWSGI,
RoadRunner, Octane, and similar workers must not all register the same `serviceName + instanceId`. Run the
Registrar in the master/container lifecycle, or register workers separately only when each worker owns a unique,
directly reachable port and instance ID.

Ordinary PHP-FPM request lifecycle cannot maintain a background heartbeat. Use the PHP reference only in a
long-running process; its `run()` loop blocks, while an existing event loop can call `start()`, then `tick()`
every 50–100 ms, and `close()` during shutdown.

## 4. Recovery model

- Nameserver keeps online registrations only in memory.
- Nameserver restart produces an empty registry and a new diagnostic `epoch`.
- Java clients reconnect and replay their locally remembered registration.
- HTTP clients discover the missing lease through heartbeat `INSTANCE_NOT_FOUND` and immediately re-register.
- Nameserver never restores an old address merely because it was registered before restart.
- Nameserver does not actively call provider health endpoints; client reports and TTL determine liveness.
- Nameserver removes a deregistered instance immediately, bumps `revision`, and pushes an empty snapshot. Gateway
  accepts any empty push newer than its local cache and clears that group immediately (subsequent requests return
  `503 NO_UPSTREAM` right away); only missed pushes or stale out-of-order empty packets dropped by empty-push
  protection wait for periodic reconciliation, up to about 30 seconds by default.

This design accepts a short re-registration window to avoid restoring stale endpoints. See
[Architecture](./architecture.md#4-soft-state-leases-and-in-memory-recovery) for the trade-off.

## 5. Registration troubleshooting

| Result | Action |
| :--- | :--- |
| `401 UNAUTHORIZED` | Match the Bearer token to Nameserver `rover.nameserver.token`. |
| `404 NOT_FOUND` | Enable `clientApiEnabled`, confirm port/path, and restart Nameserver. Do not retry forever. |
| `404 INSTANCE_NOT_FOUND` on heartbeat | Re-register immediately with the same session and full instance data. |
| `409 STALE_SESSION` | Stop the old owner and fix duplicate `instanceId` usage. |
| Instance expires repeatedly | Keep heartbeat at the 5-second default, check request timeouts/connectivity, and avoid overlapping schedulers. |
| Gateway cannot reach the instance | Advertise a host and port reachable from the Gateway network. |

For implementation changes, see [Development Guide](./development-guide.md#6-registration-extensions).
