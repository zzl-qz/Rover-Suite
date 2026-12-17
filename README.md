<div align="center">

![Rover-Suite](img/rover-logo.svg)

<br/>

[English](README.md) · [简体中文](README.zh-CN.md) · [Documentation](docs-public/README.md) · [Architecture](docs-public/architecture.md) · [Changelog](CHANGELOG.md)

<br/>

![GitHub stars](https://img.shields.io/github/stars/zzl-qz/Rover-Suite?style=flat-square)
![GitHub forks](https://img.shields.io/github/forks/zzl-qz/Rover-Suite?style=flat-square)
![GitHub issues](https://img.shields.io/github/issues/zzl-qz/Rover-Suite?style=flat-square)
![GitHub release](https://img.shields.io/github/v/release/zzl-qz/Rover-Suite?include_prereleases&style=flat-square)
![GitHub license](https://img.shields.io/github/license/zzl-qz/Rover-Suite?style=flat-square)

<br/>

![Java](https://img.shields.io/badge/Java-17+-orange?style=flat-square)
![Netty](https://img.shields.io/badge/Netty-4.1-blue?style=flat-square)
![Spring Boot](https://img.shields.io/badge/Spring%20Boot-3.2%20%7C%204.1-green?style=flat-square)
![Maven](https://img.shields.io/badge/build-Maven-brightgreen?style=flat-square)
![Rust](https://img.shields.io/badge/CLI%20%26%20Runners-Rust%20%7C%20Python%20%7C%20Go%20%7C%20Node-0f172a?style=flat-square)
![Status](https://img.shields.io/badge/status-preview-0ea5e9?style=flat-square)

<br/>

[Quick Start](#quick-start) · [Highlights](#highlights) · [Performance](#performance-highlights) · [Screenshots](#screenshots) · [Integration](#integration-paths) · [Roadmap](#roadmap)

</div>

> Lightweight, high-throughput microservice infrastructure combining a Netty-based API Gateway, service registry & discovery, runtime Admin console, zero-dependency Rust ops CLI, and an approval-gated Ops Agent — built so small teams never have to hardcode backend addresses across Nginx or frontend configs.

## Quick Start

The fastest local demo uses Docker Compose. It starts Nameserver, Gateway, Admin, and a demo backend:

```bash
git clone https://github.com/zzl-qz/Rover-Suite.git roverSuite
cd roverSuite/deploy/docker
docker compose up --build
```

Verify the request path:

```bash
curl -i http://127.0.0.1:8080/api/hello
```

Open Admin at <http://127.0.0.1:9090>. See the [Docker Compose demo](deploy/docker/README.md) for cleanup, smoke tests, and production safety notes.

## Highlights

- **Full-protocol Netty data plane + native BoringSSL & mTLS:** Bundled `netty-tcnative-boringssl-static` (`+87.1%` fresh TLS 1.3 handshakes), inbound TLS 1.3/1.2 with SNI hot-reload, ALPN (`h2` / `http/1.1`), inbound/outbound **mTLS** with anti-spoofing verified cert headers (`X-Client-Cert-CN` / SHA-256 fingerprint), `SO_REUSEPORT` / `TCP_FASTOPEN`, automatic cleartext `h2c`, SSE, WebSocket (`ws://` / `wss://`), and multiplexed outbound `http://`, `https://`, `h2://`, `h2c://`, `grpc://`, and `grpcs://`.
- **Compressed Radix Tree routing & 18 built-in route plugins:** $O(L)$ multi-dimensional routing (`hosts`, `methods`, `priority`, `conditions`, `:param`, `*wildcard`) paired with **18 compiled-state built-in plugins** — `access-log` (lock-free async JSONL/OTLP), `mock-response`, `proxy-cache` (memory / Redis), `ip-restriction`, `request-validation` (JSON Schema), Aho-Corasick anti-ReDoS `waf` (`inspectBody` + `customRules`), `cors`, `circuit-breaker`, `fault-injection`, `key-auth`, `jwt-auth` (HS/RS256/ES256 + JWKS/OIDC auto-rotation), `ext-plugin-pre-req`, `rate-limit` (local GCRA + Redis cluster Lua with auto local fallback), `grpc-transcode`, `header-rewrite`, `response-rewrite`, `response-compress` (`gzip`/`deflate` streaming only), `traffic-mirror` — plus reusable `pluginConfigs` templates.
- **Shared Lettuce Redis, multi-node config sync & Admin HA lease:** Distributed `rate-limit`, `proxy-cache`, and config sync share pooled `io.lettuce:lettuce-core:6.3.2.RELEASE` (standalone, TLS `rediss://`, Sentinel, Cluster). Multi-node Gateway replicas sync route changes in `<100 ms` via Redis Pub/Sub (`57.8 ms` verified) or PostgreSQL `LISTEN/NOTIFY` (`88.3 ms` verified); multi-replica Admin coordinates active/standby leadership via SQL-backed `JdbcDistributedLeaseManager` (`rover.cluster.lease.*`, `GET /api/cluster/lease`) with anti-split-brain `fencingToken`.
- **Polyglot Netty UDS plugin runners & zero-dependency SDKs:** `ext-plugin-pre-req` runs on a Netty EventLoop non-blocking TCP & native UDS (`EpollDomainSocketChannel` / `KQueueDomainSocketChannel`) pool for Rust & Python runners in [`ext-runners/`](ext-runners/README.md); register/discover services from Java (`rover-nameserver-starter`) or zero-dependency Python / Node.js / Go SDKs in [`clients/`](clients/README.md).
- **Cloud-native K8s, Helm Chart & Observability pack:** Includes a zero-SDK Kubernetes `Ingress` / Gateway API `HTTPRoute` watch adapter (`K8sGatewaySyncAdapter`), production Helm Chart ([`deploy/helm/rover-suite/`](deploy/helm/README.md)), Grafana v10+ dashboard & Prometheus alert rules ([`deploy/observability/`](deploy/observability/README.md)), `/healthz` + `/readyz` probes, and W3C `traceparent` + async OTLP/HTTP tracing.
- **Zero-dependency Rust CLI (`roverctl`):** Offline-buildable single binary covering declarative route `diff`, optimistic-locked `apply`, cluster `doctor` (verifying `SSL Provider: OPENSSL (BoringSSL)`, `IO Transport`, `gcCollectors`, and `18 registered` plugins), and HTTP/1.1 Keep-Alive `bench` (see [`docs-public/ROVERCTL.zh-CN.md`](docs-public/ROVERCTL.zh-CN.md)).
- **Unified multi-database storage & modern Admin console:** Embedded SQLite by default with drop-in MySQL / PostgreSQL / H2 switching; framed-sheet Admin UI with Radix route editor, 18-plugin orchestration center, security hardening, and tabbed Ops Agent Workbench (see [Rover Ops Agent](docs-public/ops-agent.md)).

## Performance Highlights

Measured serially in exclusive zero-noise **Docker 4C/4G & 2C/2G Linux native Epoll** containers (`maven:3.9-eclipse-temurin-25`, Phase 3 `5471275` & Wave 2 `f7bfebc`, **0 errors across all 54 Wave 2 tiers + 30 Phase 3 scenarios**, 3-round medians; full methodology, Pass-3 JFR ceiling proof, Stage 3A real multi-container E2E, and raw rounds in [`PERFORMANCE_BENCHMARK.zh-CN.md`](docs-public/PERFORMANCE_BENCHMARK.zh-CN.md) and [Performance Report](docs-public/performance-report.md)):

| Scenario (**Docker 4C/4G Linux Epoll** unless explicitly marked) | Concurrency | Median QPS / Throughput | Latency / Efficiency & Honest Notes |
| :--- | :---: | :---: | :--- |
| **Native BoringSSL** Fresh TLS 1.3 Handshake (0% resumption) | `c=16` | **4,247.5 hs/s** (**+87.1%** vs JDK `2.27k`) | P99 **8.34 ms** (`-63.6%`), CPU **-23.9%** (`sslProvider=OPENSSL`) |
| **Native BoringSSL** TLS 1.3 Keep-Alive (`EL=true`, 15s) | `c=32` | **43,128 – 45,961 QPS** | P50 `0.59–0.61 ms` · P99 `2.06–2.31 ms` |
| 0-Plugin Pass-Through (Wave 2 15s steady, `EL=true`) | `c=64` | **59,557 QPS** (**98.6%** of direct) | GW CPU `157.6%` · Rover code only `6.1%` CPU |
| 7+1-Plugin Security Chain (`waf` + `jwt-auth` + W3C, 15s) | `c=32` | **50,867 – 54,430 QPS** | GW CPU `163.7%` · all 8 plugins `<1.6%` CPU |
| End-to-End `h2c://` & `grpc://` Multiplexing (15s steady) | `c=32` | `h2c`: **55,392** / `grpc`: **49,822 QPS** | P99 **1.57–1.85 ms** · Pipeline locks `13,838→0` |
| Enterprise Plugins (15s steady): Redis Lua / Cache / Gzip / Log | `c=32` | Lua **33.8k** · Cache **44.5k** mem / **39.5k** Redis · Gzip **30.4k** (`9.42×`) · Log **40.1k** (`0` drop) | `response-compress` is `gzip`/`deflate` only; Redis uses Lettuce `6.3.2.RELEASE` |
| `jwt-auth` RS256 Honest Dual-Metric (15s steady) | `c=32` | Hot (100% cache): **43,132 QPS**<br>Cold (0% hit, 20k tokens RSA-2048): **36,405 QPS** | Pure RSA-2048 ceiling `36.4k/s` (`0` errors, P99 `2.86 ms`) |
| Generational ZGC vs G1GC (`20 ms` slow upstream, `-Xlog:gc*`) | `c=256` | ZGC **10,762** vs G1 **10,827 QPS** | ZGC max STW **`0.040 ms` (40 µs)** vs G1 `6.788 ms` (**170× shorter**, total STW `-97.4%`) |
| `ext-plugin-pre-req` *(Strictly separated environments)* | `c=32` | **Docker 4C/4G Python TCP**: **27,955 QPS**<br>**macOS Host Native Rust UDS**: **54,889 QPS** | Docker Python `+19.9%` vs old client; host native `KQueueDomainSocketChannel` UDS `+71.3%` vs Rust TCP (`32.0k`), **not Docker** |
| **2C/2G** 0-Plugin (`c=50`, vs legacy ~6.8k QPS) | `c=50` | Up to **49,523 QPS** (**7.3×**; `hey` 15s 35.6k @ 105% CPU) | P50 `0.61–0.80 ms` · GC **-45.7%** (70→38) |

### Same-Machine Docker 4C/4G 1v1 Showdown: Rover Gateway vs Nginx (`nginx/1.31.11`)

Identical `--cpus=4 --memory=4g`, network, upstream, TLS cert, and clients (Nginx with 4 Epoll workers, `keepalive 128`, `access_log off`, `proxy_buffering off`):

| Workload (Docker 4C/4G Epoll) | Rover Gateway (Netty Epoll + BoringSSL) | Nginx 1.31.11 (4 Workers + OpenSSL) | Honest Verdict |
| :--- | :--- | :--- | :--- |
| **HTTP/1.1 Pass-Through (`c=64`, 15s)** | **50,788 QPS** · P99 **`2.82 ms`** · CPU `224.1%` · RSS `1,176 MiB` | 46,822 QPS · P99 `3.36 ms` · CPU **`136.5%`** · RSS **`15.6 MiB`** | **Rover wins QPS (`+8.5%`) & P99 (`-16.1%`)**; **Nginx wins CPU & RSS (`75×` smaller)** |
| **HTTPS/TLS 1.3 Proxy (`c=32`, 15s)** | 45,961 QPS · P99 **`2.06 ms`** · CPU `216.2%` · RSS `1,183 MiB` | **47,360 QPS** · P99 `2.11 ms` · CPU **`145.3%`** · RSS **`14.2 MiB`** | **Nginx wins QPS (`+3.1%`), CPU & RSS (`83×` smaller)**; **Rover hits `97.0%` of Nginx TLS QPS** |
| **1 MB Streaming GET (`c=20`, 12s)** | **6,660 QPS (6.50 GiB/s)** · P99 **`6.70 ms`** · CPU **`228.3%`** · RSS `1,197 MiB` | 3,501 QPS (3.42 GiB/s) · P99 `14.60 ms` · CPU `340.4%` · RSS **`13.2 MiB`** | **Rover wins bandwidth (`+90.3%`), P99 (`-54.1%`) & CPU (`-32.9%`)**; **Nginx wins RSS (`90×` smaller)** |

## What It Solves

Rover-Suite is built for small teams running multiple monoliths, side services, or mixed-language apps that outgrow hardcoded upstream addresses. Providers register with Nameserver, Gateway routes to healthy instances with rich Layer-7 governance, and teams operate routes via Admin or `roverctl`.

- Gateway route changes commit route snapshots and operation receipts in the same database transaction (default SQLite; configurable MySQL / PostgreSQL / H2), survive restart, and reject reused `operationId`s with mismatched payloads. See [receipt retention and recovery boundaries](docs-public/gateway-operation-receipts.zh-CN.md).
- Resource identity, live RBAC authorization, machine ingress tokens, durable jobs/budgets (default SQLite WAL; configurable MySQL / PostgreSQL / H2), audit/event replay, write-stop gates, and backups are documented in the [single Admin foundation guide (Chinese)](docs-public/agent-single-admin-foundation.zh-CN.md); the Ops Agent remains a single-node preview.

## Screenshots

<p align="center">
  <img src="docs-public/assets/rover-suite-architecture.gif" alt="Rover-Suite animated system architecture" width="100%">
</p>

<p align="center">
  <img src="docs-public/images/admin/01-dashboard-overview.jpg" alt="Rover-Admin dashboard overview" width="100%">
</p>

Screenshots use real local processes and simulated HTTP traffic.

<p align="center">
  <img src="docs-public/images/admin/11-metrics-global.jpg" alt="Rover-Admin full metrics diagnostics" width="100%">
</p>

<div align="center">

[View the static architecture preview](./docs-public/assets/rover-suite-architecture.png) · [Open the interactive architecture diagram](./docs-public/rover-suite-architecture-editorial.html) · [Read the architecture and trade-offs](./docs-public/architecture.md)

</div>

## Current Runtime Boundaries

- Current version: `1.0.0-SNAPSHOT` preview.
- Nameserver is an in-memory soft-state registry; live clients re-register after a Nameserver restart, and discovery recovers through push + periodic query reconciliation. Multi-node Nameserver cluster HA is not yet implemented.
- Group-aware discovery and weighted version routing are supported through `targets`; `group` is a routing filter, not a tenant security boundary.
- Gateway natively supports BoringSSL TLS/SNI/ALPN (`h2` / `http/1.1`), inbound/outbound mTLS, cleartext `h2c`, SSE, WebSocket (`ws://` / `wss://`), and multiplexed outbound `http` / `https` / `h2` / `h2c` / `grpc` / `grpcs`. Nameserver's custom TCP port (`8888`) and HTTP management/registration port (`8889`) still rely on trusted networks, tokens, or an outer TLS/VPN perimeter across trust boundaries.
- Distributed cluster rate limiting (`rate-limit` `policy: redis`), shared `proxy-cache` (`store: redis`), multi-node Gateway config sync (`rover.gateway.sync.*`), and DB-backed Admin HA leader leases (`rover.cluster.lease.*`) are supported; global `rover.gateway.circuitBreaker` remains process-local per node, and `response-compress` supports `gzip` / `deflate` only (no `brotli`/`zstd`).
- SDK and executable artifacts (`rover-gateway-bootstrap/target/app.jar`, `rover-nameserver-bootstrap/target/app.jar`, `rover-admin/target/app.jar`) are built from source until the first Maven Central release.

## Integration paths

| Scenario | Entry point |
| :--- | :--- |
| Java Spring Boot service | [Service Registration](docs-public/service-registration.md) · `rover-nameserver-starter` |
| Python / Node.js / Go services (register + ETag discovery) | [Zero-dependency Client SDKs](clients/README.md) · [HTTP+JSON Registrar examples](examples/http-registration/README.md) |
| Multi-dimensional Radix routes & 18 built-in plugins | [Route Plugins Guide (ZH)](docs-public/ROUTE_PLUGINS.zh-CN.md) · [User Guide](docs-public/user-guide.md) |
| External route plugins in Rust or Python (TCP / native UDS) | [External Plugin Runners](ext-runners/README.md) |
| Declarative CLI ops (`diff` / `apply` / `doctor` / `bench`) | [`roverctl` Guide (ZH)](docs-public/ROVERCTL.zh-CN.md) |
| Kubernetes Helm Chart & Grafana/Prometheus pack | [Helm Chart](deploy/helm/README.md) · [Observability Pack](deploy/observability/README.md) |
| Runtime configuration, metrics & Ops Agent | [Admin User Guide](docs-public/admin-guide.md) · [Admin API](docs-public/admin-api.md) |
| Custom Java SPI (`RoutePluginFactory` / `Filter` / `LoadBalancer`) | [Plugin Development](docs-public/plugin-development.md) |

## Documentation map

| Goal | Recommended reading |
| :--- | :--- |
| Run the first end-to-end request | [Quick Start](docs-public/quick-start.md) |
| Understand runtime configuration and boundaries | [User Guide](docs-public/user-guide.md) · [Configuration Reference](docs-public/configuration-reference.md) |
| Configure Radix routes, 18 plugins & templates | [Route Plugins Guide (ZH)](docs-public/ROUTE_PLUGINS.zh-CN.md) · [External Runners](ext-runners/README.md) |
| Operate routes and benchmarks via CLI | [`roverctl` Guide (ZH)](docs-public/ROVERCTL.zh-CN.md) |
| Understand the system design & tour the codebase | [Architecture](docs-public/architecture.md) · [Codebase Tour (ZH)](docs-public/CODEBASE_TOUR.zh-CN.md) |
| Deploy, harden, and observe in production / K8s | [Production Deployment](docs-public/production-deployment.md) · [Helm Chart](deploy/helm/README.md) · [Observability Pack](deploy/observability/README.md) · [Small-team go-live](docs-public/small-team-go-live.md) · [Production Templates](deploy/production/README.md) |
| Troubleshoot and benchmark | [Troubleshooting](docs-public/troubleshooting.md) · [Benchmark Guide](docs-public/benchmark-guide.md) · [Performance Report](docs-public/performance-report.md) · [Data-Plane Benchmark (ZH)](docs-public/PERFORMANCE_BENCHMARK.zh-CN.md) |
| Change source code or maintain docs | [Development Guide](docs-public/development-guide.md) · [Release Checklist](docs-public/release-checklist.md) |
| Understand the ops agent positioning | [Rover Ops Agent](docs-public/ops-agent.md) |

See [docs-public/README.md](docs-public/README.md) for the complete English/Chinese index.

## Project structure

The repository contains **12 Maven sub-modules** (13 `pom.xml` files including the root parent) plus standalone polyglot toolchains:

| Directory | Responsibility |
| :--- | :--- |
| `rover-common` | Protocol frames, SPI interfaces (`RoutePluginFactory` / `Filter` / `LoadBalancer`), unified multi-DB layer (`com.rover.common.db`), record store, and `Checks` |
| `rover-nameserver-*` (4 modules) | `core`, `bootstrap` (`target/app.jar`), `client`, and `starter` — in-memory registry, TCP + HTTP registration & discovery, lease expiry, snapshot push |
| `rover-gateway-*` (3 modules) | `core`, `bootstrap` (`target/app.jar`), and optional `adapter-nacos` — Netty BoringSSL/mTLS/HTTP2/gRPC/SSE/WS data plane, Radix routing, 18 built-in plugins, Lettuce Redis, K8s `Ingress`/`HTTPRoute` watch adapter, Redis/PG sync bus, W3C/OTLP tracing |
| `rover-admin` | Optional runtime management console (`target/app.jar`), framed-sheet UI, RBAC & security hardening, HA leader lease (`/api/cluster/lease`), telemetry collector, model gateway |
| `rover-agent-core` | Pure-Java Ops Agent domain & ports (no Spring / Jackson) |
| `rover-agent-runtime` | Ops Agent runtime: Spring AI tool loop, investigation lifecycle, controlled weight/config action state machines, multi-DB JDBC store & `JdbcDistributedLeaseManager` |
| `rover-gateway-test/backend` | Demo backend (`rover-demo`) and verification frontend/stream-lab |
| `roverctl/` | Zero-dependency Rust ops & benchmark CLI (`diff` / `apply` / `doctor` / `bench`) |
| `ext-runners/` | Zero-dependency Rust & Python external route-plugin runners (`ext-plugin-pre-req`) |
| `clients/` | Zero-dependency Python, Node.js, and Go Nameserver HTTP registration & ETag discovery SDKs |
| `deploy/helm/` | Production Kubernetes Helm v2 Chart ([`deploy/helm/rover-suite/`](deploy/helm/README.md)) with HPA, PDB, TLS/mTLS, ZGC & K8s Watch RBAC |
| `deploy/observability/` | Grafana v10+ dashboard & Prometheus alert rules ([`deploy/observability/`](deploy/observability/README.md)) aligned with `/_manage/prometheus` |
| `deploy/` | Docker Compose, systemd, scripts, and production configuration templates |
| `docs-public/` | Public English/Chinese documentation shipped with the source |

## Roadmap

- Nameserver cluster high availability while retaining lease-based soft state.
- Public Maven Central SDK & GitHub Release binary distribution for `roverctl` and `ext-runners`.
- Expanded Ops Agent controlled runbooks with multi-step verification and automated rollback guardrails.

## Feedback and license

- Issues and pull requests: [report a bug, request a feature, or contribute on GitHub](https://github.com/zzl-qz/Rover-Suite/issues)
- Read the [Contribution Guide](CONTRIBUTING.md) and [Security Policy](SECURITY.md) before contributing.
- Rover-Suite is licensed under the [Apache License 2.0](LICENSE); third-party dependencies retain their own licenses (see [NOTICE](NOTICE)).
