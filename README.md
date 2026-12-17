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

- **Full-protocol Netty data plane:** Native inbound HTTPS/TLS termination with SNI hot-reload and ALPN (`h2` / `http/1.1`), automatic cleartext `h2c` detection, SSE streaming, WebSocket (`ws://` / `wss://`), and multiplexed outbound `http://`, `https://`, `h2://`, `h2c://`, `grpc://`, and `grpcs://` (full trailers & bidirectional streaming).
- **Compressed Radix Tree routing & 12 route-level plugins:** $O(L)$ multi-dimensional routing (`hosts`, `methods`, `priority`, `conditions`, `:param`, `*wildcard`) paired with 12 compiled-state built-in plugins (`mock-response`, `ip-restriction`, Aho-Corasick anti-ReDoS `waf`, `cors`, `fault-injection`, `key-auth`, `jwt-auth`, `ext-plugin-pre-req`, `rate-limit`, `header-rewrite`, `response-rewrite`, `traffic-mirror`) plus reusable `pluginConfigs` templates.
- **Polyglot external plugin runners & zero-dependency SDKs:** Write route plugins in Rust or Python via [`ext-runners/`](ext-runners/README.md) (`ext-plugin-pre-req` binary RPC), register and discover services from Java (`rover-nameserver-starter`) or Python / Node.js / Go via zero-dependency HTTP SDKs in [`clients/`](clients/README.md) (including `GET /v1/client/instances` with ETag 304 caching).
- **Production resilience & observability:** Active upstream health checking with Kubernetes `/healthz` and `/readyz` graceful-drain probes, W3C `traceparent`/`tracestate` propagation with async OTLP/HTTP trace export, lock-free `FinalResponseWindow` + `LongAdder` metrics, and optimistic-locked route commits with durable receipts.
- **Zero-dependency Rust CLI (`roverctl`):** Offline-buildable single binary covering declarative route `diff`, optimistic-locked `apply`, cluster `doctor`, and HTTP/1.1 Keep-Alive `bench` (see [`docs-public/ROVERCTL.zh-CN.md`](docs-public/ROVERCTL.zh-CN.md)).
- **Unified multi-database storage:** Embedded SQLite by default (Admin WAL `./rover-logs/rover.db`; Gateway transactional state `config/routes.overlay.json.state.db`), with drop-in switching to MySQL, PostgreSQL, or H2.
- **Modern Admin console & security hardening:** Framed-sheet control panel with visual Radix route editor, 12-plugin orchestration center, SRE security posture banner, security headers, login brute-force protection, self-service password rotation, and tabbed Ops Agent Workbench (session search, rename, delete, and human-approved gray-release weight changes; see [Rover Ops Agent](docs-public/ops-agent.md)).

## Performance Highlights

Measured in isolated **Docker 4C/4G & 2C/2G Linux native Epoll** containers (`maven:3.9-eclipse-temurin-25`, Wave 2 `f7bfebc`, **54/54 tiers × 3 rounds = 100.000% 2xx / 0 errors** + 15s steady-state JFR audit; Rover business code accounts for only **1.2%–8.0%** of total CPU; full methodology, 3-generation comparison, Pass-3 JFR CPU ceiling proof, and code diffs in [`PERFORMANCE_BENCHMARK.zh-CN.md`](docs-public/PERFORMANCE_BENCHMARK.zh-CN.md) and [Performance Report](docs-public/performance-report.md)):

| Scenario (4C/4G Linux Epoll unless noted) | Concurrency | Wave 2 QPS / Throughput | Latency / Efficiency |
| :--- | :---: | :---: | :---: |
| 0-Plugin Pass-Through (15s steady, `EL=true`) | `c=64` | **59,557 QPS** (**98.6%** of direct upstream) | GW CPU 157.6% · 7 locks (0.55 ms) |
| 5-Plugin Production Chain (`EL=false` / `EL=true`) | `c=32` | **51,121 / 50,862 QPS** (`EL=true` **+75.5%**) | P50 0.54–0.55 ms · P99 1.83–1.89 ms |
| 7+1-Plugin Security Chain (`waf` + `jwt-auth` + W3C, 15s steady) | `c=32` | **50,867 ~ 54,430 QPS** | GW CPU 163.7% · all 8 plugins `<1.6%` CPU |
| 1,000 Radix Routes (hitting #1000 `:id` param route, `EL=true`) | `c=32` | **50,840 QPS** | P50 0.50 ms · P99 1.81 ms |
| End-to-End `h2c://` Multiplexing (15s steady, `EL=true` / `false`) | `c=32` | **55,392 / 54,030 QPS** | P99 **1.57–1.59 ms** · Pipeline locks 13,838→0 |
| End-to-End `grpc://` (`grpc-status:0` trailers, 15s steady) | `c=32` | **49,822 / 48,388 QPS** | P99 **1.70–1.85 ms** · Pipeline locks 9,137→0 |
| `mock-response` Short-Circuit (`EL=false`) | `c=64` | **65,461 QPS** | P50 0.49 ms · P99 1.71 ms |
| 1 MiB / 4 MiB Streaming GET (`EL=false`) | `c=20` | **6.98 / 6.41 GB/s** (4 MiB CPU **-47.2%**) | 1 MiB P50 2.30 ms · 4 MiB CPU 179% |
| 4 MiB Streaming POST (15s steady, `EL=false` / `EL=true`) | `c=20` | **4.52 ~ 4.98 GB/s** (**92.7%–98.8%** of direct) | Alloc **-78×** · Locks **-1,365×** · **0 GC** |
| **2C/2G** 0-Plugin (`c=50`, vs legacy ~6.8k QPS) | `c=50` | Up to **49,523 QPS** (**7.3×**; `hey` 15s 35.6k @ 105% CPU) | P50 0.61–0.80 ms · GC **-45.7%** (70→38) |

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

- Current version: `1.0.0-SNAPSHOT` single-node preview.
- Nameserver is an in-memory soft-state registry; live clients re-register after a Nameserver restart, and discovery recovers through push + periodic query reconciliation. Multi-node Nameserver cluster HA is not yet implemented.
- Group-aware discovery and weighted version routing are supported through `targets`; `group` is a routing filter, not a tenant security boundary.
- Gateway natively supports inbound TLS/SNI/ALPN (`h2` / `http/1.1`), cleartext `h2c`, SSE, WebSocket (`ws://` / `wss://`), and multiplexed outbound `http` / `https` / `h2` / `h2c` / `grpc` / `grpcs`. Nameserver's custom TCP port (`8888`) and HTTP management/registration port (`8889`) still rely on trusted networks, tokens, or an outer TLS/VPN perimeter across trust boundaries.
- Gateway rate limiting and circuit breaking are process-local per Gateway node (no cluster-wide distributed counter store yet).
- SDK and executable artifacts (`rover-gateway-bootstrap/target/app.jar`, `rover-nameserver-bootstrap/target/app.jar`, `rover-admin/target/app.jar`) are built from source until the first Maven Central release.

## Integration paths

| Scenario | Entry point |
| :--- | :--- |
| Java Spring Boot service | [Service Registration](docs-public/service-registration.md) · `rover-nameserver-starter` |
| Python / Node.js / Go services (register + ETag discovery) | [Zero-dependency Client SDKs](clients/README.md) · [HTTP+JSON Registrar examples](examples/http-registration/README.md) |
| Multi-dimensional Radix routes & 12 built-in plugins | [Route Plugins Guide (ZH)](docs-public/ROUTE_PLUGINS.zh-CN.md) · [User Guide](docs-public/user-guide.md) |
| External route plugins in Rust or Python | [External Plugin Runners](ext-runners/README.md) |
| Declarative CLI ops (`diff` / `apply` / `doctor` / `bench`) | [`roverctl` Guide (ZH)](docs-public/ROVERCTL.zh-CN.md) |
| Runtime configuration, metrics & Ops Agent | [Admin User Guide](docs-public/admin-guide.md) · [Admin API](docs-public/admin-api.md) |
| Custom Java SPI (`RoutePluginFactory` / `Filter` / `LoadBalancer`) | [Plugin Development](docs-public/plugin-development.md) |

## Documentation map

| Goal | Recommended reading |
| :--- | :--- |
| Run the first end-to-end request | [Quick Start](docs-public/quick-start.md) |
| Understand runtime configuration and boundaries | [User Guide](docs-public/user-guide.md) · [Configuration Reference](docs-public/configuration-reference.md) |
| Configure Radix routes, 12 plugins & templates | [Route Plugins Guide (ZH)](docs-public/ROUTE_PLUGINS.zh-CN.md) · [External Runners](ext-runners/README.md) |
| Operate routes and benchmarks via CLI | [`roverctl` Guide (ZH)](docs-public/ROVERCTL.zh-CN.md) |
| Understand the system design & tour the codebase | [Architecture](docs-public/architecture.md) · [Codebase Tour (ZH)](docs-public/CODEBASE_TOUR.zh-CN.md) |
| Deploy, harden, and go live | [Production Deployment](docs-public/production-deployment.md) · [Small-team go-live](docs-public/small-team-go-live.md) · [Docker Compose](deploy/docker/README.md) · [Production Templates](deploy/production/README.md) |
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
| `rover-gateway-*` (3 modules) | `core`, `bootstrap` (`target/app.jar`), and optional `adapter-nacos` — Netty HTTP/HTTPS/HTTP2/gRPC/SSE/WS data plane, Radix routing, 12 built-in plugins, active health checks, W3C/OTLP tracing |
| `rover-admin` | Optional runtime management console (`target/app.jar`), framed-sheet UI, RBAC & security hardening, telemetry collector, model gateway |
| `rover-agent-core` | Pure-Java Ops Agent domain & ports (no Spring / Jackson) |
| `rover-agent-runtime` | Ops Agent runtime: Spring AI tool loop, investigation lifecycle, controlled weight/config action state machines, multi-DB JDBC store |
| `rover-gateway-test/backend` | Demo backend (`rover-demo`) and verification frontend/stream-lab |
| `roverctl/` | Zero-dependency Rust ops & benchmark CLI (`diff` / `apply` / `doctor` / `bench`) |
| `ext-runners/` | Zero-dependency Rust & Python external route-plugin runners (`ext-plugin-pre-req`) |
| `clients/` | Zero-dependency Python, Node.js, and Go Nameserver HTTP registration & ETag discovery SDKs |
| `deploy/` | Docker Compose, systemd, and production configuration templates |
| `docs-public/` | Public English/Chinese documentation shipped with the source |

## Roadmap

- Nameserver cluster high availability while retaining lease-based soft state.
- Distributed rate limiting and cross-node quota coordination (Redis / shared store option).
- Public Maven Central SDK & GitHub Release binary distribution for `roverctl` and `ext-runners`.
- Expanded Ops Agent controlled runbooks with multi-step verification and automated rollback guardrails.

## Feedback and license

- Issues and pull requests: [report a bug, request a feature, or contribute on GitHub](https://github.com/zzl-qz/Rover-Suite/issues)
- Read the [Contribution Guide](CONTRIBUTING.md) and [Security Policy](SECURITY.md) before contributing.
- Rover-Suite is licensed under the [Apache License 2.0](LICENSE); third-party dependencies retain their own licenses (see [NOTICE](NOTICE)).
