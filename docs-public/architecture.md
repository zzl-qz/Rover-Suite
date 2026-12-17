# Rover-Suite Architecture

[简体中文](./architecture.zh-CN.md) · [Documentation index](./README.md) · [Codebase Tour (ZH)](./CODEBASE_TOUR.zh-CN.md)

> Companion to [README.zh-CN.md](../README.zh-CN.md) / [README.md](../README.md).  
> See [Service Registration](./service-registration.md) for the HTTP contract and client lifecycle,
> [Route Plugins Guide (ZH)](./ROUTE_PLUGINS.zh-CN.md) for the 18 built-in route plugins, and
> [Development Guide](./development-guide.md) for local build and extension workflows.

---

<p align="center">
  <img src="./assets/rover-suite-architecture.gif" alt="Rover-Suite animated system architecture" width="100%">
</p>

> Animated signals cover requests and discovery, full metrics diagnostics, and control-plane workflows. They illustrate dependencies and data direction, not live traffic. If GIF playback is unavailable, use the static preview or interactive diagram below.

<div align="center">

[Static preview](./assets/rover-suite-architecture.png) · [Open the interactive architecture diagram](./rover-suite-architecture-editorial.html)

</div>

The GIF, PNG, [SVG](./assets/rover-suite-architecture.svg), and interactive diagram share one [architecture specification](./assets/rover-suite-architecture.architecture.json).

## 1. Overview

Rover-Suite separates the high-throughput request data plane from the registration, discovery, and operations control plane:

```text
Clients (HTTP/1.1, HTTPS/TLS, h2, h2c, gRPC, SSE, WS/WSS)
  → Rover-Gateway  (Four-stage Netty data plane: Radix Routing → 18 Plugins → Upstream Select → Proxy)
      → Business Services (http / https / h2 / h2c / grpc / grpcs / ws / wss)

Business Services (Java Starter · Python / Node / Go SDKs · HTTP Registrars)
  → Rover-Nameserver       (registration, lease renewal, ETag HTTP discovery)

Rover-Nameserver
  → Rover-Gateway          (TCP instance snapshot push)

Rover-Gateway
  → Rover-Nameserver       (initial query and periodic reconciliation)

Admin / roverctl
  → Gateway & Nameserver   (/_manage/** control, telemetry, diff/apply/doctor/bench)
```

| Component | Responsibility |
| :--- | :--- |
| Nameserver | In-memory soft-state registry, lease expiry, TCP query/subscription/snapshot push, and HTTP+JSON registration & ETag discovery (`GET /v1/client/instances`) |
| Gateway | Native BoringSSL TLS/SNI/ALPN, inbound/outbound mTLS & `h2c` ingress, $O(L)$ Radix Tree routing, 18 compiled route plugins (+ Rust/Python external runners), shared Lettuce Redis, multi-node Redis/PG config sync, K8s `Ingress`/`HTTPRoute` watch adapter, active health checks & `/healthz`/`/readyz`, W3C `traceparent` + async OTLP export, local discovery cache, and multiplexed Netty HTTP/1.1, HTTPS, HTTP/2, gRPC, SSE & WS/WSS proxying |
| Java Client / Starter | TCP registration, heartbeat, reconnect, state replay, and Spring Boot lifecycle integration |
| Cross-language HTTP SDKs & Registrars | Zero-dependency Python, Node.js, and Go SDKs in [`clients/`](../clients/README.md) (registration, heartbeat, graceful unregister, and `ETag`/`If-None-Match` 304 discovery) plus minimal Registrar examples in [`examples/http-registration/`](../examples/http-registration/README.md) |
| External Plugin Runners (`ext-runners/`) | Zero-dependency Rust and Python binary-RPC runners invoked over Netty TCP/UDS by Gateway's `ext-plugin-pre-req` route plugin |
| Ops CLI (`roverctl/`) | Zero-dependency Rust single binary for declarative route `diff`, optimistic-locked `apply`, cluster `doctor`, and Keep-Alive `bench` |
| Admin | Optional lightweight framed-sheet console with live dashboard, full metrics diagnostics, visual Radix/18-plugin orchestration, live RBAC & security hardening, historical log queries (`/api/logs`), and DB-backed HA leader leases (`/api/cluster/lease`); off the proxy hot path |
| Unified multi-DB storage | `com.rover.common.db` defaults to embedded **SQLite** (Admin WAL `./rover-logs/rover.db`; Gateway transactional route/receipt/isolation store `config/routes.overlay.json.state.db` with `DELETE` + `FULL` sync) and supports drop-in switching to **MySQL**, **PostgreSQL**, or **H2**; strictly separate from Nameserver's in-memory registry |

The Nameserver supports two provider-side transports while keeping one registration domain model:

- Java applications use the custom Netty TCP client and Spring Boot Starter.
- Python, Node.js, Go, long-running PHP processes, and C++ applications use the HTTP+JSON Registration & Discovery API.

Both transports enter the same
[`RegistrationService`](../rover-nameserver-core/src/main/java/com/rover/nameserver/core/registration/RegistrationService.java)
and the same
[`InMemoryServiceRegistry`](../rover-nameserver-core/src/main/java/com/rover/nameserver/core/registry/InMemoryServiceRegistry.java).
Transport adapters do not maintain separate registration rules.

---

## 2. Deployment and ports

```mermaid
flowchart TB
    subgraph Traffic["Business traffic (Full-protocol Netty data plane)"]
        direction LR
        Client["Clients"] -->|"HTTP/1.1 · HTTPS/TLS · h2/h2c · gRPC · WS/WSS"| GW["Rover-Gateway"]
        GW -->|"http/https · h2/h2c · grpc/grpcs · ws/wss"| Service["Business services"]
        GW -.->|"ext-plugin-pre-req RPC"| Ext["ext-runners (Rust / Python)"]
    end

    subgraph Control["Registration, discovery and operations"]
        direction LR
        Java["Java · Starter"] -->|"TCP · 8888"| NS["Rover-Nameserver"]
        Other["Python / Node / Go SDKs & Registrars"] -->|"HTTP+JSON + ETag · 8889"| NS
        NS -->|"Snapshot push"| Cache["Gateway Discovery / local cache"]
        Cache -.->|"Initial + periodic query"| NS
        Nacos["Optional Nacos adapter"] -.->|"Event snapshots"| Cache
        Admin["Admin / roverctl"] -.->|"/_manage/** + SQLite/MySQL/PG/H2"| GW
    end

    Cache -.->|"Request-time local read"| GW

    classDef edge fill:#F8FAFC,stroke:#64748B,color:#0F172A,stroke-width:1.5px;
    classDef gateway fill:#EAF4FF,stroke:#2563EB,color:#172554,stroke-width:2px;
    classDef service fill:#ECFDF5,stroke:#10B981,color:#064E3B,stroke-width:1.5px;
    classDef registry fill:#F5F3FF,stroke:#7C3AED,color:#3B0764,stroke-width:2px;
    class Client,Java,Other,Cache,Nacos,Ext,Admin edge;
    class GW gateway;
    class Service service;
    class NS registry;
    style Traffic fill:#FFFFFF,stroke:#CBD5E1,stroke-width:1px;
    style Control fill:#FFFFFF,stroke:#CBD5E1,stroke-width:1px;
```

| Process or listener | Default port | Purpose |
| :--- | :--- | :--- |
| Nameserver TCP listener | `8888` | Java registration, query, subscribe, push, and protocol heartbeat |
| Nameserver HTTP listener | `8889` | `/_manage/**` and optional `/v1/client/**` Registration & Discovery API |
| Gateway | configured in `rover-gateway.yml` (default `80`, Docker `8080`) | Public traffic entry (HTTP/1.1, TLS/SNI, `h2`/`h2c`, gRPC, SSE, WS/WSS), `/healthz`, `/readyz`, and `/_manage/**` |
| `rover-demo` | `8081` | Example business service |
| Admin | `9090` | Optional lightweight management console JVM |

Ports `8888` and `8889` belong to the same Nameserver process. The HTTP client API does not add a
sidecar, daemon, separate server process, or separate deployment JAR. It is disabled by default and must be
enabled explicitly with `rover.nameserver.clientApiEnabled: true`. When a deployment crosses a trust boundary,
configure `rover.nameserver.token`, narrow the bind address, or add outer network/TLS controls.

---

### 2.1 Admin, HA Leader Lease, and Unified Multi-DB Storage

Admin reads Gateway and Nameserver through management APIs. The visible dashboard polls live once per second; visible diagnostics reads full snapshots about every 10 seconds. Global metrics show P99, route/instance metrics show P95, and a version reports the maximum instance P95. See the [Admin guide](./admin-guide.md) and [Admin API](./admin-api.md) for the metric semantics and control-plane endpoints.

For multi-replica deployments sharing MySQL or PostgreSQL, Admin runs `JdbcDistributedLeaseManager` (`rover.cluster.lease.*`) against the `rover_cluster_leases` table to coordinate active/standby leadership with a monotonic anti-split-brain `fencingToken`, exposed read-only at `GET /api/cluster/lease`.

**Unified storage layer (`com.rover.common.db`):** Both Admin and Gateway share `DatabaseType` (`SQLITE | MYSQL | POSTGRESQL | H2`), `DatabaseConfig`, `RoverDataSource` (HikariCP + automatic SQLite WAL/busy_timeout setup), `SqlDialect`, and `SqlSchemaHelper`:

- **Admin** defaults to embedded **SQLite WAL** (`./rover-logs/rover.db`, `rover.admin.storage.type=sqlite`), persisting sign-in accounts, audit logs, telemetry & diagnostic log history (`/api/logs`), and HA distributed leases (`rover_cluster_leases`).
- **Gateway** defaults to embedded **SQLite** single-file mode (`config/routes.overlay.json.state.db`, `DELETE` journal + `FULL` synchronous, `rover.gateway.storage.*`), committing route snapshots, idempotent operation receipts, route-generation instance isolations, and config actions transactionally.
- Both can switch cleanly to **MySQL**, **PostgreSQL**, or **H2** via configuration without code changes. The Nameserver online instance registry remains strictly in memory.

---

## 3. Provider registration and discovery plane

### 3.1 Java TCP path

```text
Spring Boot application ready
  → RoverNameserverLifecycle
  → NameserverClient
  → TCP REGISTER_REQUEST
  → RegisterListener
  → RegistrationService
  → InMemoryServiceRegistry
```

The Java client keeps a TCP connection, sends periodic heartbeats, reconnects at a fixed interval, and replays
its locally remembered registration after reconnection. Ephemeral registrations are bound to the owning TCP
channel, so a confirmed disconnect can remove them immediately; the lease expiry scan remains a fallback.

Relevant implementation:

- [`RoverNameserverLifecycle`](../rover-nameserver-starter/src/main/java/com/rover/nameserver/starter/autoconfigure/RoverNameserverLifecycle.java)
- [`NameserverClient`](../rover-nameserver-client/src/main/java/com/rover/nameserver/client/connection/NameserverClient.java)
- [`RegisterListener`](../rover-nameserver-core/src/main/java/com/rover/nameserver/core/event/listener/RegisterListener.java)
- [`ChannelInactiveListener`](../rover-nameserver-core/src/main/java/com/rover/nameserver/core/event/listener/ChannelInactiveListener.java)

Rover's Java Nameserver transport is a custom Netty TCP protocol with Protostuff serialization (separate from Gateway's end-to-end gRPC proxy support).

### 3.2 Cross-language HTTP path (Registration + ETag Discovery)

```text
Business endpoint ready
  → Zero-dependency SDK (clients/python, clients/node, clients/go) or HTTP Registrar
  → POST /v1/client/instances/register
  → POST /v1/client/instances/heartbeat on a fixed schedule
  → POST /v1/client/instances/unregister during graceful shutdown
  → GET  /v1/client/instances?serviceName=...&group=...  (supports ETag / If-None-Match → 304 Not Modified)
  → NameserverClientApi
  → RegistrationService / InMemoryServiceRegistry
```

In addition to provider registration, Nameserver's HTTP client API exposes lightweight service discovery via `GET /v1/client/instances` with `ETag` / `If-None-Match` (`304 Not Modified`) caching and idle-timeout hardening. Zero-dependency Python, Node.js, and Go SDKs live in [`clients/`](../clients/README.md), while minimal copyable Registrar scripts remain in [`examples/http-registration/`](../examples/http-registration/README.md).

HTTP registration uses a process-scoped UUID `sessionId` as logical ownership fencing because short HTTP
requests have no durable channel identity. The registry key remains `serviceName + instanceId`:

- Repeating the same registration with the same owner and unchanged public fields only renews the lease.
- Registering the same instance key with a new owner follows **last-register-wins** semantics and creates a new
  service revision.
- Heartbeat and deregistration from an older owner are rejected as `STALE_SESSION`.
- A new `sessionId` cannot determine which concurrent process is semantically newer. Concurrent replicas must
  therefore use unique `instanceId` values.

The default reference lifecycle is intentionally predictable: register immediately, retry transient failures
after a fixed 5-second delay, heartbeat every 5 seconds, and use a 3-second request timeout. HTTP instances
normally rely on graceful deregistration or lease expiry because there is no long-lived channel disconnect event.

Implementation and contract:

- [`NameserverClientApi`](../rover-nameserver-core/src/main/java/com/rover/nameserver/core/clientapi/NameserverClientApi.java)
- [OpenAPI v1 contract](../rover-nameserver-core/src/main/resources/openapi/rover-registration-v1.yaml)
- [Zero-dependency Client SDKs](../clients/README.md) · [Reference Registrars](../examples/http-registration/README.md)
- [Detailed registration guide](./service-registration.md)

### 3.3 One shared domain model

```mermaid
flowchart TB
    subgraph Adapter["Transport adapters"]
        direction LR
        TCP["TCP"]
        HTTP["HTTP+JSON"]
    end

    RS["RegistrationService"]

    subgraph Core["Registration core"]
        direction LR
        Registry["In-memory registry"]
        Push["Snapshot push"]
        Metrics["Metrics"]
    end

    Health["HealthChecker"]
    TCP --> RS
    HTTP --> RS
    RS --> Registry
    RS --> Push
    RS --> Metrics
    Health -.-> Registry
    Health -.-> Push

    classDef adapter fill:#F8FAFC,stroke:#64748B,color:#0F172A,stroke-width:1.5px;
    classDef domain fill:#EAF4FF,stroke:#2563EB,color:#172554,stroke-width:2px;
    classDef core fill:#F5F3FF,stroke:#7C3AED,color:#3B0764,stroke-width:1.5px;
    class TCP,HTTP,Health adapter;
    class RS domain;
    class Registry,Push,Metrics core;
    style Adapter fill:#FFFFFF,stroke:#CBD5E1,stroke-width:1px;
    style Core fill:#FFFFFF,stroke:#CBD5E1,stroke-width:1px;
```

The shared domain layer owns registration, heartbeat, deregistration, ownership checks, revision changes,
metrics, and change notification. The registry performs the atomic compare-and-update operations. Pushes are
emitted only when consumer-visible state changes; an ordinary heartbeat does not create a new revision.

Within one Nameserver `epoch`, each service has its own monotonic `revision`. A new instance, deregistration,
owner takeover, public instance field update, expiry, or health-state transition increments that service revision.
A same-owner retry against an already healthy and otherwise unchanged record does not. A restart creates a new
epoch and revisions start again, so consumers compare `epoch` before `revision`.

---

## 4. Soft-state leases and in-memory recovery

Online instances are **soft state**, not durable business data:

- The Nameserver registry exists only in process memory.
- Nameserver does not persist instance snapshots to a database, WAL, or configuration overlay.
- Every Nameserver process start creates a new `epoch` and an empty online registry.
- Live clients re-register after reconnect, `INSTANCE_NOT_FOUND`, or their next recovery cycle.
- A historical address is never restored merely because it was previously registered.

This is a safety decision, not an unfinished persistence feature. A past Pod IP or process port does not prove
that an endpoint is still alive. A short empty-registry window after restart is safer than routing traffic to a
stale endpoint that no active client has reaffirmed.

Nameserver's [`HealthChecker`](../rover-nameserver-core/src/main/java/com/rover/nameserver/core/health/HealthChecker.java)
only scans `lastHeartbeatMillis` in memory (active HTTP/HTTPS/TCP upstream probing belongs to Gateway's
[`ActiveHealthChecker`](../rover-gateway-core/src/main/java/com/rover/gateway/core/health/ActiveHealthChecker.java)).
By default, an HTTP ephemeral instance expires after 30 seconds without a successful renewal; with the default
5-second scan interval, removal normally occurs roughly 30–35 seconds after the last successful heartbeat.

---

## 5. Discovery plane: push plus pull reconciliation

Rover uses a hybrid discovery flow:

```text
Gateway startup
  → subscribe over TCP
  → query the current full snapshot

Registry change
  → Nameserver pushes a full snapshot with epoch + revision
  → Gateway updates its local cache

Periodic reconciliation or rejected push
  → Gateway queries the current snapshot again
  → service state is reconciled with the Nameserver
```

The four interaction patterns stay clearly separated:

| Direction | Mechanism | Semantics |
| :--- | :--- | :--- |
| Provider → Nameserver | TCP heartbeat or HTTP periodic renewal | Client-driven reporting / lease renewal |
| Nameserver → Gateway | TCP snapshot notification | Server push |
| Gateway → Nameserver | Initial query and periodic reconciliation | Client pull repair |
| Non-Java Consumer → Nameserver | `GET /v1/client/instances` + `If-None-Match` (`ETag`) | Lightweight HTTP conditional pull (`304 Not Modified`) |

Removing or expiring the last instance advances revision and pushes an empty list; Gateway clears the group when
it accepts the newer snapshot. Empty-push protection rejects only empty packets that are not newer than the local
cache. Missed pushes, disconnections, and failed initial subscriptions are repaired by periodic reconciliation
(default `reconcileIntervalMs=30000`).

`group` filters queries, subscriptions, and version routing without changing instance identity. Pushes and local
caches are keyed by `service+group`, with no fallback to another group when a specific group is empty. It
distinguishes versions or environments but supplies no tenant authentication; see
[Service Registration](./service-registration.md#23-current-group-boundary).

Relevant implementation:

- [`PushService`](../rover-nameserver-core/src/main/java/com/rover/nameserver/core/push/PushService.java)
- [`InstanceCache`](../rover-nameserver-client/src/main/java/com/rover/nameserver/client/cache/InstanceCache.java)
- [`NameserverServiceDiscovery`](../rover-gateway-core/src/main/java/com/rover/gateway/core/discovery/NameserverServiceDiscovery.java)

Gateway continues serving from its local instance cache during a temporary Nameserver outage. Periodic query
reconciliation repairs the cache after connectivity returns.

---

## 6. Lightweight trade-offs

The HTTP registration and discovery path is designed so small teams can onboard polyglot services with zero external SDK dependencies:

| Decision | Benefit | Accepted cost |
| :--- | :--- | :--- |
| Standard HTTP+JSON for non-Java providers & consumers | Easy to inspect with `curl`; zero third-party runtime dependencies in Python/Node/Go SDKs | More header/JSON parsing overhead than a compact binary protocol |
| Conditional `ETag` / `304` HTTP discovery instead of binary push SDKs | Simple polling with near-zero payload when unchanged; no cross-language binary state machine | Discovery latency bounded by caller poll interval |
| Reuse the existing Nameserver HTTP listener (`8889`) | No sidecar, agent, daemon, or extra deployment JAR | Registration/discovery and management APIs share port `8889` with separate token domains |
| All-interface listeners and empty tokens by default | Zero-config startup on a local or trusted network | Deployer configures bind restrictions, tokens, ACLs, VPN, or TLS across trust boundaries |
| Fixed retry interval | Predictable recovery behavior and simple state machines | Very large synchronized fleets may create a recovery spike |
| HTTP lease expiry in Nameserver + active probes in Gateway | Keeps Nameserver stateless and fan-out free while letting Gateway actively eject broken upstreams | Nameserver removal of dead HTTP providers takes ~30–35 s unless Gateway active probing triggers first |
| Pure in-memory online registry | No stale endpoint restoration and no Nameserver DB dependency | Clients re-register after a Nameserver restart |

---

## 7. Explicit non-goals (Nameserver core)

The Nameserver registration core intentionally does not provide:

- Nameserver-initiated active TCP/HTTP health probes against business endpoints (active upstream probing lives on the Gateway data plane via `ActiveHealthChecker`).
- Persistence or restoration of historical online instances.
- An external sidecar, mesh agent, or separate registration proxy.
- Heavy gRPC/Protobuf binary push SDKs for every language ecosystem.
- Embedded TLS termination or multi-tenant governance inside Nameserver itself (keep Nameserver TCP `8888` and HTTP `8889` on a trusted network/VPN or behind an outer TLS/ACL perimeter).

---

## 8. Gateway four-stage data-plane architecture

Rover-Gateway is a pure Netty asynchronous reverse proxy engineered for low-latency, lock-free execution on the hot path:

```mermaid
flowchart LR
    In["GatewayHttpServer\nTLS/SNI + ALPN h2/h1\nHttp2CleartextDetector\n/healthz & /readyz"] --> F1["Stage 1\nRouteMatchFilter\nRadixRouteTree O(L)"]
    F1 --> F2["Stage 2\nRoutePluginFilter (18 Compiled)\n+ ext-plugin-pre-req\n+ RateLimitFilter"]
    F2 --> F3["Stage 3\nUpstreamSelectFilter\nGray · Isolation · ActiveHealth\nCircuitBreaker · LB"]
    F3 --> F4["Stage 4\nProxyForwardFilter\nW3C traceparent + OTLP\nEventLoopChannelPool / H2 / WS"]
    F4 --> Up["Upstreams\nhttp/https · h2/h2c\ngrpc/grpcs · ws/wss"]

    classDef ingress fill:#F8FAFC,stroke:#64748B,color:#0F172A,stroke-width:1.5px;
    classDef stage fill:#EAF4FF,stroke:#2563EB,color:#172554,stroke-width:1.5px;
    classDef up fill:#ECFDF5,stroke:#10B981,color:#064E3B,stroke-width:1.5px;
    class In ingress;
    class F1,F2,F3,F4 stage;
    class Up up;
```

### 8.1 Ingress & protocol negotiation (`GatewayHttpServer`)

- **Transport & threading:** Inbound EventLoops and outbound Channels share the same Netty I/O family (`rover.gateway.server.ioTransport: auto` → Linux **Epoll**, macOS **KQueue**, fallback **NIO**). `rover.gateway.server.workerThreads` defaults to `0`, auto-clamping to `[2, 16]` for predictable container density.
- **Native TLS/SNI & ALPN:** When `rover.gateway.tls.enabled=true`, [`SniCertRegistry`](../rover-gateway-core/src/main/java/com/rover/gateway/core/tls/SniCertRegistry.java) supports multi-domain SNI selection and zero-downtime certificate hot-reload (`reloadTls`), while [`GatewayAlpnHandler`](../rover-gateway-core/src/main/java/com/rover/gateway/core/tls/GatewayAlpnHandler.java) negotiates `h2` or `http/1.1`.
- **Cleartext HTTP/2 (`h2c`):** On plaintext listeners, [`Http2CleartextDetector`](../rover-gateway-core/src/main/java/com/rover/gateway/core/server/Http2CleartextDetector.java) inspects connection prefaces to serve HTTP/1.1 and `h2c` (including cleartext gRPC) on the same port with zero extra overhead on HTTP/1.1.
- **Unauthenticated Kubernetes probes & stall protection:** `GatewayHttpServerHandler` serves `GET /healthz` and `GET /readyz` (flipping to `503 DRAINING` during graceful shutdown) before authentication and filter execution. Per-channel [`InboundRequestStall`](../rover-gateway-core/src/main/java/com/rover/gateway/core/server/InboundRequestStall.java) uses a reusable `Watch` slot + low-frequency background sweeper instead of allocating a per-request `ScheduledFuture`.

### 8.2 Four-stage filter pipeline

1. **Stage 1 — `RouteMatchFilter` (`MIN+250`):** Matches requests in $O(L)$ via compressed [`RadixRouteTree`](../rover-gateway-core/src/main/java/com/rover/gateway/core/route/RadixRouteTree.java) across `hosts`, `methods`, `priority`, `conditions` (headers/query/cookie), exact paths, `:param` parameters, `*wildcard`, and prefix rules. Unmatched requests short-circuit with `404`.
2. **Stage 2 — `RoutePluginFilter` (`MIN+275`) & `RateLimitFilter` (`MIN+300`):**
   - Executes immutable pre-compiled `CompiledPlugin[]` arrays built at route-apply time (zero JSON parsing on the hot path; zero-allocation pass-through when no plugin is mounted).
   - 18 built-in plugins: `access-log`, `mock-response`, `proxy-cache`, `ip-restriction`, `request-validation`, linear-time Aho-Corasick anti-ReDoS `waf`, `cors`, `circuit-breaker`, `fault-injection`, `key-auth`, `jwt-auth` (HS/RS256/ES256 + JWKS/OIDC), `ext-plugin-pre-req` (Netty TCP/UDS binary RPC to Rust/Python external runners), `rate-limit` (local GCRA + Redis cluster Lua, overrides global limiter when attached to a route), `grpc-transcode`, `header-rewrite`, `response-rewrite`, `response-compress` (`gzip`/`deflate`), and `traffic-mirror`. Reusable `pluginConfigs` templates can be referenced by ID across routes.
   - Global user SPI `Filter` plugins execute right after `RateLimitFilter`, with the matched `RouteConfig` and path parameters already populated in the lazily allocated `GatewayRequestContext`.
3. **Stage 3 — `UpstreamSelectFilter` (`MAX-100`):**
   - Reads the local discovery cache (never queries Nameserver synchronously on the hot path), selects weighted target versions (`WeightedTargetRouter`), filters out route-generation isolated instances, applies active upstream health state ([`ActiveHealthChecker`](../rover-gateway-core/src/main/java/com/rover/gateway/core/health/ActiveHealthChecker.java) + [`InstanceHealthTracker`](../rover-gateway-core/src/main/java/com/rover/gateway/core/health/InstanceHealthTracker.java)) and process-local circuit breaking, and invokes the configured `LoadBalancer`.
   - If every discovered instance is marked unhealthy, Gateway falls back to the full cached set (availability-first fail-open).
4. **Stage 4 — `ProxyForwardFilter` (`MAX`) & `HttpProxyClient`:**
   - Propagates W3C `traceparent` / `tracestate` headers ([`W3cTraceContext`](../rover-gateway-core/src/main/java/com/rover/gateway/core/trace/W3cTraceContext.java) + [`ProxyHeaderSupport`](../rover-gateway-core/src/main/java/com/rover/gateway/core/proxy/ProxyHeaderSupport.java)), emits sampled spans asynchronously to [`OtlpTraceExporter`](../rover-gateway-core/src/main/java/com/rover/gateway/core/trace/OtlpTraceExporter.java), performs connect-fail same-version retry when safe, and dispatches by protocol:
   - **HTTP/1.1, HTTPS & SSE → [`NettyUpstreamClient`](../rover-gateway-core/src/main/java/com/rover/gateway/core/proxy/NettyUpstreamClient.java):** Runs on the inbound EventLoop using lock-free per-EventLoop [`EventLoopChannelPool`](../rover-gateway-core/src/main/java/com/rover/gateway/core/proxy/EventLoopChannelPool.java), $O(1)$ [`UpstreamTimeoutWheel`](../rover-gateway-core/src/main/java/com/rover/gateway/core/proxy/UpstreamTimeoutWheel.java) (`HashedWheelTimer`), regex-free [`ParsedTarget`](../rover-gateway-core/src/main/java/com/rover/gateway/core/proxy/ParsedTarget.java), native outbound TLS/SNI (`OutboundTlsSupport`), single-allocation zero-copy empty-body fast path, and backpressured chunked streaming. SSE (`text/event-stream`) flushes per chunk under `proxy.streamIdleTimeoutSeconds`.
   - **HTTP/2 (`h2://`, `h2c://`) & gRPC (`grpc://`, `grpcs://`) → [`NettyHttp2UpstreamClient`](../rover-gateway-core/src/main/java/com/rover/gateway/core/proxy/NettyHttp2UpstreamClient.java) & [`NettyHttp2StreamHandler`](../rover-gateway-core/src/main/java/com/rover/gateway/core/proxy/NettyHttp2StreamHandler.java):** Maintains multiplexed HTTP/2 connections keyed by `(EventLoop, host, port, tls)` with ALPN `h2` or cleartext prior-knowledge, forwarding bidirectional streams, 5-byte gRPC frames, and trailing `HEADERS` (`grpc-status` / `grpc-message` and Trailers-Only responses).
   - **WebSocket (`ws://`, `wss://`) → [`WebSocketProxyClient`](../rover-gateway-core/src/main/java/com/rover/gateway/core/proxy/WebSocketProxyClient.java):** Upgrades on the same listener and relays frames bidirectionally over a dedicated non-pooled upstream connection (bounded per Gateway, native `wss://` TLS supported).
   - **Fallback (`proxy.outbound=jdk`):** Legacy JDK `HttpClient` path retained for rollback and comparison.

### 8.3 Lock-free metrics & hot-path efficiency

- **Lock-free metrics & hot-path efficiency:** [`FinalResponseWindow`](../rover-gateway-core/src/main/java/com/rover/gateway/core/metrics/FinalResponseWindow.java) replaces per-request `synchronized (slot)` locks with immutable per-second `SecondBucket` swaps, sharded `LongAdder` counters, and $O(1)$ bit-shift histogram indexing; [`MetricsRegistry`](../rover-gateway-core/src/main/java/com/rover/gateway/core/metrics/MetricsRegistry.java) tracks inflight concurrency via `LongAdder`.
- **Enterprise subsystems & cloud-native packaging:**
  - `com.rover.gateway.core.redis` (`SharedRedisClientRegistry`, `AsyncRedisClient`): pooled Lettuce `6.3.2.RELEASE` shared by distributed `rate-limit`, `proxy-cache`, and config sync (standalone / TLS `rediss://` / Sentinel / Cluster).
  - `com.rover.gateway.core.logging` (`AsyncAccessLogWriter`, `FileAccessLogSink`, `HttpAccessLogSink`): lock-free async structured JSONL/HTTP access logging (`access-log` plugin).
  - `com.rover.gateway.core.sync` (`RedisConfigSyncBus`, `PostgresConfigSyncBus`, `PollingConfigSyncBus`): `<100 ms` multi-node route & plugin hot-sync across Gateway replicas.
  - `com.rover.gateway.core.k8s` (`K8sGatewaySyncAdapter`, `K8sRouteTranslator`): zero-SDK Kubernetes `Ingress` & Gateway API `HTTPRoute` watch adapter.
  - `com.rover.gateway.core.plugin.jwt` (`JwksKeyProvider`, `JwtSignatureVerifier`, `JwtTokenCodec`): RS256/ES256 asymmetric verification with JWKS/OIDC automatic key rotation.
- Default `INFO` `logback.xml` is packaged inside shaded bootstrap JARs (`io.netty` and `com.zaxxer.hikari` at `WARN`). Verified Docker 4C/4G Linux Epoll results (Wave 2 & Phase 3: **59.6k QPS** 0-plugin, **54.4k** 7+1-plugin WAF+JWT+W3C, **45.9k** BoringSSL TLS 1.3, **55.4k** `h2c://`, **49.8k** `grpc://`, **6.50 GiB/s** 1 MiB GET vs Nginx) are documented in [`PERFORMANCE_BENCHMARK.zh-CN.md`](./PERFORMANCE_BENCHMARK.zh-CN.md).

---

## 9. Module dependency

The repository contains **10 Maven sub-modules** (11 `pom.xml` files including the root parent) plus standalone polyglot toolchains (`roverctl/`, `ext-runners/`, `clients/`). `A → B` means **B depends on A**.

```mermaid
flowchart TB
    CM["rover-common"]

    CM --> NC["rover-nameserver-client"]
    CM --> NK["rover-nameserver-core"]
    CM --> GC["rover-gateway-core"]

    NC --> ST["rover-nameserver-starter"]
    NC --> GC
    NK --> NS["rover-nameserver-bootstrap"]
    GC --> GB["rover-gateway-bootstrap"]
    GC --> NA["rover-gateway-adapter-nacos"]
    ST --> DM["rover-gateway-test/backend"]
    CM --> AD["rover-admin"]

    classDef shared fill:#F8FAFC,stroke:#64748B,color:#0F172A,stroke-width:2px;
    classDef core fill:#EAF4FF,stroke:#2563EB,color:#172554;stroke-width:1.5px;
    classDef app fill:#ECFDF5,stroke:#10B981,color:#064E3B;stroke-width:1.5px;
    classDef experimental fill:#FFF7ED,stroke:#F97316,color:#7C2D12;stroke-width:1.5px;
    class CM shared;
    class NC,NK,GC core;
    class ST,NS,GB,DM,AD app;
    class NA experimental;
```

Conventions:

- `rover-common` holds shared contracts, SPI interfaces (`RoutePluginFactory`, `Filter`, `LoadBalancer`), protocol primitives, unified multi-DB layer (`com.rover.common.db`), record store, and `Checks`.
- `*-core` modules hold core business logic; `*-bootstrap` modules and `rover-admin` package executable `target/app.jar` artifacts (`rover-admin/target/app.jar` slimmed to **53 MB**, `-61.3%`).
- `rover-admin` calls Gateway and Nameserver management APIs over HTTP; it does not compile against Nameserver or Gateway core modules, and owns its DB-backed HA leader lease (`com.rover.admin.cluster.JdbcDistributedLeaseManager`, `ClusterLeaseProperties`, `/api/cluster/lease`).
- Admin security: `AdminSecurityConfiguration` wires security headers and `SecurityFilterChain`, `LoginRateLimiter` protects against login brute-force before `UsernamePasswordAuthenticationFilter`, `AdminAuthController` handles auth state and self-service password rotation with session ID rotation, and `AdminSecurityFilters` / `AdminSecurityService` enforce live RBAC (`READ` / `MANAGE_SYSTEM`) and graceful-shutdown write gating.
- `rover-gateway-adapter-nacos` is an optional Nacos discovery adapter enabled via the `nacos` Maven profile.
- Companion non-Maven toolchains & ops packs: [`roverctl/`](./ROVERCTL.zh-CN.md) (Rust CLI), [`ext-runners/`](../ext-runners/README.md) (Rust & Python external route-plugin runners), [`clients/`](../clients/README.md) (Python, Node.js & Go zero-dependency SDKs), [`examples/http-registration/`](../examples/http-registration/README.md), [`deploy/helm/README.md`](../deploy/helm/README.md) (Kubernetes Helm v2 Chart), [`deploy/observability/README.md`](../deploy/observability/README.md) (Grafana + Prometheus pack), and [`site/index.html`](../site/index.html) (static landing page).

---

## 10. Extension points

| Extension | Scope & Mechanism |
| :--- | :--- |
| **`RoutePluginFactory` SPI (Recommended)** | Route-scoped plugin JAR (pre-compiled into `CompiledPlugin[]` on route apply; supports `pluginConfigs` templates and Admin UI orchestration). See [`ROUTE_PLUGINS.zh-CN.md`](./ROUTE_PLUGINS.zh-CN.md) |
| **External Plugin Runners (`ext-plugin-pre-req`)** | Out-of-process Rust / Python route plugins communicating over binary RPC ([`ext-runners/`](../ext-runners/README.md)) |
| **Global `Filter` plugin JAR** | Global request pipeline customization loaded when `FilterChain` is assembled |
| **`LoadBalancer` plugin JAR** | Custom upstream selection strategy invoked in `UpstreamSelectFilter` |
| **`ServiceDiscovery` source adapter** | External registry integration (e.g., `rover-gateway-adapter-nacos`) |
| **Registration transport adapter** | Add another wire protocol on Nameserver while retaining `RegistrationService` semantics |

There is no continuous plugin-directory watcher for Java JARs; rebuilding the relevant runtime object or restarting Gateway is required before a replaced JAR takes effect cleanly.

For extension boundaries and validation commands, see [Plugin Development](./plugin-development.md) and the [Development Guide](./development-guide.md).
