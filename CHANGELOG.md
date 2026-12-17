# Changelog

All notable changes to Rover-Suite are documented here. Releases follow
[Semantic Versioning](https://semver.org/).

## [Unreleased]

### Added

- **Unified multi-database storage (`com.rover.common.db`):** Switched default embedded persistence to SQLite (Admin WAL `./rover-logs/rover.db`; Gateway transactional route/receipt/isolation state `config/routes.overlay.json.state.db` with `DELETE` + `FULL` sync) with drop-in configuration for MySQL, PostgreSQL, and H2 (`DatabaseType`, `DatabaseConfig`, `RoverDataSource`, `SqlDialect`, `SqlSchemaHelper`).
- **Compressed Radix Tree routing (`RadixRouteTree`):** Upgraded Gateway route matching from linear scan to $O(L)$ multi-dimensional routing supporting `hosts`, `methods`, `priority`, `conditions` (headers/query/cookie), `:param`, `*wildcard`, and prefix matching, with YAML binding and overlay persistence.
- **Route-level plugin engine & 12 built-in plugins:** Added `RoutePluginFactory` SPI, immutable pre-compiled `CompiledPlugin[]` execution in `RoutePluginFilter`, reusable `pluginConfigs` templates, management endpoints (`/_manage/plugins`, `/_manage/routes/plugins`, `/_manage/plugin-configs`), and 12 built-in plugins: `mock-response`, `ip-restriction`, linear-time Aho-Corasick anti-ReDoS `waf`, `cors`, `fault-injection`, `key-auth`, `jwt-auth`, `ext-plugin-pre-req`, `rate-limit`, `header-rewrite`, `response-rewrite`, and `traffic-mirror`.
- **Polyglot external plugin runners (`ext-runners/`):** Added binary RPC protocol (`ExtPluginClient`, `ExtPluginTransportPool`) and zero-dependency Rust (`ext-runners/rust-runner/`) and Python (`ext-runners/python-runner/`) runners for `ext-plugin-pre-req`.
- **Zero-dependency Rust ops CLI (`roverctl/`):** Added offline-buildable single-binary CLI with `diff` (read-only route preview), `apply` (optimistic-locked idempotent rollout), `doctor` (cluster health diagnostics), and `bench` (multi-threaded HTTP/1.1 Keep-Alive benchmarking).
- **Native TLS/SNI, end-to-end HTTP/2 (`h2`/`h2c`), gRPC, and WSS:**
  - Inbound TLS termination with zero-downtime SNI certificate hot-reload (`SniCertRegistry`), ALPN `h2`/`http/1.1` negotiation (`GatewayAlpnHandler`), and automatic cleartext `h2c` detection (`Http2CleartextDetector`).
  - Native Netty outbound TLS/SNI (`OutboundTlsSupport`), WSS WebSocket relay, and multiplexed HTTP/2 & gRPC outbound proxying (`NettyHttp2UpstreamClient`, `NettyHttp2StreamHandler`) for `h2://`, `h2c://`, `grpc://`, and `grpcs://` with full trailers (`grpc-status` / `grpc-message`) and bidirectional streaming.
- **Active upstream health checking & Kubernetes probes:** Added `ActiveHealthChecker` + `InstanceHealthTracker` (supporting HTTPS probes with outbound TLS trust config) and unauthenticated `GET /healthz` and `GET /readyz` graceful-drain probes.
- **W3C Distributed Tracing & async OTLP export:** Added W3C `traceparent` / `tracestate` parsing, propagation (`W3cTraceContext`, `GatewayRequestTracer`, `ProxyHeaderSupport`), parent-sampled flag honoring, and non-blocking OTLP/HTTP JSON export (`OtlpTraceExporter`).
- **HTTP service discovery & zero-dependency polyglot SDKs (`clients/`):** Added `GET /v1/client/instances` on Nameserver HTTP listener (`8889`) with `ETag` / `If-None-Match` 304 caching and idle-timeout hardening, plus zero-dependency Python, Node.js, and Go SDKs (`clients/`) with bounded reads and Go heartbeat helpers.
- **Admin UI modernization, Workbench upgrades & security hardening:**
  - Redesigned Admin control panel with a framed-sheet design system, Radix route editor, visual 12-plugin orchestration & template center, SRE security posture banner, search/filter controls, live pause, and multi-language SDK integration guide.
  - Upgraded Ops Agent Workbench with modular frontend scripts (`pages/workbench/*`), tabbed Inspector, session search, dynamic prompts, real `storageType` display, and guarded session rename/delete endpoints (`PATCH`/`DELETE /api/agent/sessions/{sessionId}`).
  - Added Admin security response headers, login brute-force protection (`LoginRateLimiter`), default-password warnings (`usingDefaultPassword`), self-service password rotation (`POST /api/auth/password` with Session ID rotation), and Gateway security posture reporting.
- **Readability guardrails & documentation:** Added offline Maven Checkstyle enforcement (`config/checkstyle/checkstyle.xml`: `OneStatementPerLine`, `LineLength <= 135`, `FileLength <= 750`), `Checks` assertion utilities, package-level architecture javadocs, `CODEBASE_TOUR.zh-CN.md`, `ROUTE_PLUGINS.zh-CN.md`, `ROVERCTL.zh-CN.md`, and `PERFORMANCE_BENCHMARK.zh-CN.md`.
- **Earlier foundation additions:**
  - GitHub Actions CI: gateway/nameserver/agent tests, admin tests, and a documentation link guard.
  - Unified the project under Apache License 2.0 with third-party attribution (`NOTICE`) and Docker Compose local demo.
  - Added telemetry collection, record store, Agent historical-log query (`LOG_QUERY`) and operational-knowledge retrieval (`KNOWLEDGE_RETRIEVAL`), and human-approved controlled action `ADJUST_ROUTE_TARGET_WEIGHT` with deterministic execution, read-back verification, and compensation rollback.
  - Added full Admin metrics diagnostics (global P95/P99, routes, upstreams, version/instance observations, and cumulative reject/retry counters).

### Performance

- **Wave 1 + Wave 2 JFR-driven extreme data-plane optimization (8 commits, `f7cce32`..`f7bfebc`, 3-generation Docker 4C/4G + 2C/2G Epoll & Pass-3 JFR verified):**
  1. **Lock-free concurrency primitives (`f7cce32`):** Replaced global `Semaphore` with cache-line-striped `StripedPermitGate` (`AtomicLongArray`), switched `RequestIds` to Netty `FastThreadLocal` hex generation, and made rate limiters (`TokenBucketRateLimiter`, `SlidingWindowRateLimiter`, `RouteRateLimiter`), `FinalResponseWindow`, `MetricsTimeRing`, and `RouteInstanceIsolationStore` lock-free (lock contention down **98.4%–99.1%**).
  2. **Plugin hot-path acceleration (`9d435ba`):** Added bounded verified-signature cache + streaming `JsonParser` in `JwtAuthPluginFactory` (**-25×** CPU, **-150×** allocations), compact `char[]` DFA transition tables in `AhoCorasickMatcher`, and EventLoop-safe binary RPC framing in `ExtPluginTransportPool` / `ExtPluginFrameWriter`.
  3. **Streaming body pipe, socket/TLS tuning & keep-alive slot release (`63446a8`):** Moved `InboundBodyPipe` drain outside lock, added CAS keep-alive slot ownership and `channelReadComplete` flush coalescing in `GatewayHttpServerHandler`, and tuned socket/TLS paths.
  4. **Zero-allocation routing, upstream selection & W3C tracing (`8dcf6c7`):** Eliminated eager URL redaction and redundant `System.nanoTime()` calls in `ProxyForwardFilter`, and optimized `RadixRouteTree`, `UpstreamSelector`, `RoundRobinLoadBalancer`, and `W3cTraceContext`.
  5. **HTTP/2 & gRPC flow windows, shared codecs & cached bootstrap (`365a79b`):** Expanded H2 flow windows to 1 MiB/stream and 4 MiB/connection, shared `@Sharable` server codec, cached H2 `Bootstrap`, and coalesced single-flush frames (`h2c` alloc **-82.7%**).
  6. **Two-level `ParsedTarget` lock-free cache & precompiled `AsciiString` headers (`d11a95e`):** Added 2,048-slot URL + 512-slot authority direct-mapped caches in `ParsedTarget` and precompiled `AsciiString` values across rewrite/CORS plugins.
  7. **Direct outbound `Http2Frame` streaming & zero-alloc stream allocator (`d75556d`):** Bypassed outbound HTTP/1 codec and `HttpConversionUtil.toLowercaseMap` (**3.44 GB** eliminated) via direct `Http2HeadersFrame`/`Http2DataFrame` streaming and shared zero-alloc `RecvByteBufAllocator` (**-34×** allocator churn).
  8. **EventLoop-resident body dispatch, unvalidated trusted headers, `voidPromise()`, and typed context slots (`f7bfebc`):** Kept `GatewayHttpServerHandler` and streaming body chunks on native EventLoop even under `dispatchOnEventLoop=false` (eliminating **13,838 / 9,137** H2 pipeline teardown locks → **0** and cutting 4 MiB POST alloc **-78×** / locks **-1,365×** / **0 GC**), skipped redundant validation on trusted headers (`withValidation(false)`), adopted `ctx.voidPromise()`, and promoted 6 hot `GatewayRequestContext` attributes to typed fields.
  - **Verified Wave 2 (`f7bfebc`) 4C/4G & 2C/2G Epoll results:** **54/54 tiers × 3 rounds = 100.000% 2xx (0 errors)**; 15s steady 0-plugin **59,557 QPS** (**98.6%** of direct, 157.6% CPU), 7+1-plugin + W3C **50,867~54,430 QPS** (8 plugins `<1.6%` CPU), `h2c://` **55,392 QPS** (P99 1.59 ms), `grpc://` **49,822 QPS** (P99 1.70 ms), `mock-response` **65,461 QPS**, 1 MiB / 4 MiB GET **6.98 / 6.41 GB/s** (4 MiB CPU -47.2%), 4 MiB POST **4.52~4.98 GB/s (92.7%–98.8% direct, 0 GC)**, 2C/2G up to **49,523 QPS (7.3× legacy ~6.8k QPS)**, suite-wide GC count **-45.7% ~ -52.6%**. Pass-3 JFR `jdk.CPUTimeSample` confirms Rover business code consumes only **1.21%–8.04%** of total CPU (92%–99% in Linux kernel syscall + Netty + JDK).
- **Six-wave Gateway data-plane optimization & Docker 4C/4G + 2C/2G Epoll verification:**
  1. Embedded default `INFO` `logback.xml` in `rover-gateway-bootstrap` and `rover-nameserver-bootstrap` shaded JARs with `io.netty` and `com.zaxxer.hikari` set to `WARN` (+2.3×~2.5× QPS immediately).
  2. Made `FinalResponseWindow` lock-free on the hot path (per-second immutable `SecondBucket` + `LongAdder` + $O(1)$ bit-shift histogram buckets) and replaced `AtomicInteger` inflight counters with `LongAdder`.
  3. Eliminated per-request `ScheduledFuture` allocation in `InboundRequestStall` (per-channel reusable `Watch` slot + background sweeper), made `GatewayRequestContext` collections lazily allocated, and added configurable `rover.gateway.server.workerThreads` (default `0`, auto-clamped to `[2, 16]`).
  4. Introduced single-EventLoop lock-free `EventLoopChannelPool`, $O(1)$ `UpstreamTimeoutWheel` (`HashedWheelTimer`), regex-free `ParsedTarget`, and zero-copy single-allocation empty-body outbound fast path (`ProxyHeaderSupport.buildEmptyOutboundRequest` + `InboundBodyPipe.attachDiscard`).
  5. Fixed `FullHttpRequest` leak in `GatewayHttpServerHandler` and stabilized zero-copy streaming backpressure for 256 KiB / 1 MiB / 4 MiB payloads.
  6. Added `GatewayDataPlaneBenchmarkTest` and completed full-matrix **Docker 4C/4G Linux native Epoll** benchmarks: **55.8k QPS** (0-plugin), **56.7k QPS** (5-plugin), **50.4k QPS** (7-plugin WAF+JWT+W3C), **53.9k QPS** (1,000 Radix routes), **38.3k QPS** (inbound HTTPS/TLS), **37.4k QPS** (end-to-end `h2c://`), **33.9k QPS** (end-to-end `grpc://`), **64.3k QPS** (`mock-response`), **6.87 GB/s** (1 MiB streaming GET), and **37.9k~41.9k QPS** on **2C/2G `c=50`** (**5.6×~6.2×** over legacy ~6.8k QPS).

### Changed

- Refactored oversized classes across `rover-common`, `rover-gateway-core`, `rover-agent-runtime`, and `rover-admin` into cohesive domain handlers, repositories, and coordinators below the 750-line Checkstyle guardrail; eliminated implicit `System.setProperty` configuration backchannels in favor of immutable `GatewayOptions`.
- `/api/agent/actions/**` writes, including `resolve`, are covered by the write-stop gate.

### Fixed

- Gateway: made cross-thread shared fields (`route`, `chosenUpstream`, `routeTarget`, `targetUrl`, `statusCode`, etc.) in `GatewayRequestContext` `volatile` (`63446a8`) with `RequestContextConcurrencyVisibilityTest`, permanently eliminating the 0.015% ARM64 cross-thread visibility 404 edge on Tier 9 external Python TCP Runner (**60,000/60,000 = 100.000% 2xx** across Wave 1 and Wave 2).
- Gateway: fixed `FullHttpRequest` direct-memory release and handled-request consumption guard in `GatewayHttpServerHandler`.
- Gateway: persisted canonical `RouteMatcher` route order on apply to prevent state mismatch on subsequent writes; kept route-isolation composite primary key within MySQL `utf8mb4` 3072-byte index limit.
- Gateway: hardened `InboundRequestStall` sweeper loop and `EventLoopChannelPool` / abort teardown guards; applied outbound TLS trust config to `ActiveHealthChecker` HTTPS probes; honored W3C parent-sampled trace flag in `GatewayRequestTracer`.
- Gateway: fixed `RoutePluginFilter` rewritten-URI double-application, compile-time `regexUri` replacement validation, and `writeResponse` header validation / framing safety.
- Gateway: an enabled retry no longer writes a stray 502 after a successful response; responses without `Content-Length` use chunked framing; rate-limiter key table evicts idle keys at capacity; `least_connections` rotates scan start; request bodies flush upstream every 8 KiB with backpressure; WebSocket handshake uses its own timeout budget (`rover.gateway.proxy.websocketHandshakeTimeoutMillis`, default 10 s).
- Common: eliminated writer/flush race in `JdbcRecordStore`.
- Nameserver: `/_manage/events` keeps newest-first ordering after the 200-event ring buffer wraps.
- Agent: `incident` / `session` rows save with optimistic version predicates; failed task enqueue rolls back `SESSION_BUSY`; `markRunning()` rolls back thread-bound budget on exception; 30-call read-only tool budget applies in local mode too; weight-change proposal requires explicit user instruction; durable task events share one scheduler thread.
- Admin: eliminated routes table 1280px overflow; sorted events newest-first; hardened login redirect validation, `/api/agent/actions/{id}/resolve` (`APPROVE`), `/api/model` prefix guard, 16 KiB alert body cap, Actuator loopback management port, `spring-ai-deepseek` dependency, and `gateway.loadbalance.strategy` type detection.
- Build & Config: executable modules (`rover-gateway-bootstrap`, `rover-nameserver-bootstrap`, `rover-admin`) emit `target/app.jar` (`finalName`); shipped `application.yml` stores data under `./rover-logs` instead of a hard-coded absolute path; Compose smoke sign-in sends CSRF token and cookie.

### Removed

- Root-level `eval-*.txt` evaluation logs are no longer tracked (git-ignored).
- Documentation links that pointed into the ignored `artifacts/` tree were replaced with plain text so a fresh clone has zero dead links.

## Release process

Each release must have a Git tag matching the version, a dependency tree, a
checksum file, migration notes, and a tested upgrade path.
