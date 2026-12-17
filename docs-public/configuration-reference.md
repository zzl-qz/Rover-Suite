# Configuration Reference

External files under `config/` take precedence over classpath defaults. Startup configuration normally requires a restart. Admin runtime changes are written to the corresponding `*-runtime.overlay.json`; the component decides whether they can be applied immediately. The authoritative list of current values, defaults, and `hotReloadable` flags is returned by `GET /api/configs`.

## Process-level security, logging, and health probes (not YAML)

| Switch | Meaning |
| --- | --- |
| Env `ROVER_STRICT_SECURITY=true` | Blank `adminToken` / Nameserver protocol `token` **refuse to start** (unset locally → WARN only) |
| JVM `-Drover.strictSecurity=true` | Same |
| JVM `-Drover.log.level=INFO` | Root log level for Gateway / Nameserver built-in `logback.xml`; defaults to `INFO` (`io.netty` and `com.zaxxer.hikari` pinned to `WARN`). Raise to `DEBUG` only while troubleshooting |

Health probes:

| Endpoint | Auth | Purpose & response |
| --- | --- | --- |
| `GET /healthz` (Gateway) | Unauthenticated | Kubernetes `livenessProbe`: `200 {"status":"UP"}` while live, `503 {"status":"DOWN"}` on shutdown terminal state; does not consume business in-flight permits |
| `GET /readyz` (Gateway) | Unauthenticated | Kubernetes `readinessProbe`: `200 {"status":"READY"}` when accepting traffic, immediately flips to `503 {"status":"DRAINING"}` on graceful drain; does not consume business in-flight permits |
| `GET /_manage/health` (Gateway / Nameserver) | Management token | Management-plane probe: `{"status":"UP","component":"..."}` (uses the same `X-Rover-Admin-Token` rule as other `/_manage/**` APIs) |

See [`deploy/production/`](../deploy/production/) for copy-ready production templates.

## Admin startup configuration

Agent external telemetry uses `rover.agent.telemetry.sources` (empty by default) and `rover.agent.telemetry.limits` (restart to apply); see [telemetry connector notes](agent-telemetry-connectors.zh-CN.md) and [`agent-telemetry.example.yml`](../deploy/production/agent-telemetry.example.yml). Model task isolation uses `rover.agent.llm.isolation.failure-threshold` (`3`), `cooldown-seconds` (`30`), and `max-concurrent` (`4`); see [model resilience notes](agent-model-resilience.zh-CN.md).

| Key | Default | Description | Apply |
| --- | --- | --- | --- |
| `server.port` | `9090` | Admin HTTP port | Restart |
| `rover.admin.gateway-url` | `http://127.0.0.1:80` | Gateway management base URL | Restart |
| `rover.admin.nameserver-manage-url` | `http://127.0.0.1:8889` | Nameserver management base URL | Restart |
| `rover.admin.admin-token` | empty | `X-Rover-Admin-Token` sent to downstream components; unrelated to console sign-in | Restart |
| `rover.admin.bootstrap-password` | empty | Initial password for the seeded `admin` console account on first database creation (env `ROVER_ADMIN_BOOTSTRAP_PASSWORD`). When blank in non-production mode, seeds `admin` / `admin` and displays a warning banner in the UI; forbidden when `rover.agent.production-mode=true` (must be set explicitly). Never overwrites existing users; passwords can be rotated anytime via the console or `POST /api/auth/password` | First DB init |
| `rover.admin.storage.type` | `sqlite` | Persistence backend: `sqlite` (default embedded single-file WAL, zero setup), `mysql`, `postgresql` (alias `pg`), or `h2` (legacy compatibility); env `ROVER_ADMIN_STORAGE_TYPE` | Restart |
| `rover.admin.storage.path` | empty (inherits `log-store-path`) | Embedded DB file path (`sqlite` / `h2`); falls back to `rover.admin.log-store-path` when blank (SQLite appends `.db`, default `./rover-logs/rover.db`); env `ROVER_ADMIN_STORAGE_PATH` | Restart |
| `rover.admin.storage.url` | empty | Full JDBC URL for external `mysql` / `postgresql` databases (enables multi-node shared storage); env `ROVER_ADMIN_STORAGE_URL` | Restart |
| `rover.admin.storage.username` | empty | External DB username (defaults to `sa` for H2); env `ROVER_ADMIN_STORAGE_USERNAME` | Restart |
| `rover.admin.storage.password` | empty | External DB password; env `ROVER_ADMIN_STORAGE_PASSWORD` | Restart |
| `rover.admin.storage.max-pool-size` | `0` (auto) | Connection pool size; `<=0` selects defaults (`4` for embedded, `10` for MySQL/PostgreSQL); env `ROVER_ADMIN_STORAGE_MAX_POOL_SIZE` | Restart |
| `rover.admin.log-store-path` | `./rover-logs/rover` | Legacy compatibility path used when both `storage.path` and `storage.url` are blank (default SQLite file `./rover-logs/rover.db`; H2 file `<path>.mv.db`); env `ROVER_ADMIN_LOG_STORE_PATH`. One database holds operational evidence (`records`), console accounts (`admin_user`), Agent sessions/investigations, checkpoints (`agent_checkpoint`), and resource notes (`resource_note`) | Restart |
| `rover.admin.log-retention-days` | `30` | Retention for diagnostic evidence (config change / rollback / error / instance health flip); purged when older | Restart |
| `rover.admin.log-telemetry-retention-days` | `3` | Retention for high-volume telemetry (metric samples / slow and 5xx traces) | Restart |
| `rover.admin.log-collect-interval-seconds` | `30` | Telemetry collection interval in seconds (minimum 5; first round delayed by one cycle) | Restart |
| `rover.admin.log-queue-capacity` | `8192` | Normal (telemetry) queue capacity; best-effort — dropped when full, never blocks requests | Restart |
| `rover.admin.log-critical-capacity` | `16384` | Critical (diagnostic evidence) queue capacity; waits briefly when full instead of dropping | Restart |
| `rover.admin.model.config-file` | empty = `config/admin-model.properties` | Model config file path (UTF-8 properties holding `api-key-enc` ciphertext); auto-created when missing, `config/` is gitignored; env `ROVER_ADMIN_MODEL_CONFIG_FILE` | Restart |
| `rover.admin.model.master-key` | empty | Base64 decoding to 32 bytes is used directly as the AES key; otherwise derived via PBKDF2-HMAC-SHA256 (65536 rounds); env `ROVER_ADMIN_MASTER_KEY` | Restart |
| `rover.admin.model.master-key-file` | empty = `master.key` next to config file | Master key file; a 32-byte random master key is generated and persisted on first encryption; env `ROVER_ADMIN_MASTER_KEY_FILE` | Restart |
| `server.servlet.session.timeout` | `30m` | Console session timeout | Restart |
| `server.servlet.session.cookie.name` | `ROVERADMIN_SESSION` | Session cookie name | Restart |
| `server.servlet.session.cookie.http-only` | `true` | Session cookie is HTTP-only | Restart |
| `server.servlet.session.cookie.same-site` | `strict` | Session cookie SameSite policy | Restart |
| `management.server.address` | `127.0.0.1` | Dedicated Actuator bind address (env `ROVER_ADMIN_MANAGEMENT_ADDRESS`) so `/actuator/**` stays off port `9090` | Restart |
| `management.server.port` | `9091` | Dedicated Actuator management port (env `ROVER_ADMIN_MANAGEMENT_PORT`) | Restart |
| `rover.cluster.lease.enabled` | `true` | Enable DB-backed Admin HA distributed leader lease (`JdbcDistributedLeaseManager`, SQL table `rover_cluster_leases`); automatically runs in standalone mode when DB is unavailable or disabled | Restart |
| `rover.cluster.lease.node-id` | empty (auto `<hostname>-<uuid>`) | Unique Admin replica identity written to `rover_cluster_leases` and returned by `GET /api/cluster/lease` | Restart |
| `rover.cluster.lease.name` | `rover-admin-leader` | Distributed leader lease name | Restart |
| `rover.cluster.lease.ttl-seconds` | `15` | Lease TTL in seconds; standby Admin nodes automatically acquire leadership with an incremented `fencingToken` after expiry | Restart |
| `rover.cluster.lease.renew-interval-seconds` | `5` | Leader heartbeat renewal interval in seconds (must be shorter than `ttl-seconds`) | Restart |

`rover.admin.admin-token` is only sent as `X-Rover-Admin-Token` when Admin calls Gateway/Nameserver; it is unrelated to console sign-in.

Console pages and all `/api/*` endpoints require sign-in: unauthenticated page requests redirect (`302`) to `/login.html` and `/api/*` returns `401`. Accounts live in the `admin_user` table. If `ROVER_ADMIN_BOOTSTRAP_PASSWORD` is not set during first DB initialization, `admin` / `admin` is seeded (disallowed under `rover.agent.production-mode=true`). Sign-in includes built-in brute-force rate limiting per `(client IP + username)` (10 failures within 5 minutes locks further attempts), and password changes via the UI or `POST /api/auth/password` rotate the session ID automatically. The session cookie is `ROVERADMIN_SESSION` (`HttpOnly`, `SameSite=Strict`).

### Master key isolation and the startup warning

How strong `api-key-enc` really is depends on whether the master key is stored apart from the configuration: by default `master.key` sits next to `admin-model.properties`, so copying the directory also copies the key — equivalent to no encryption. In that case startup logs one `[SECURITY WARNING]` (it does not block startup). For production, either set `ROVER_ADMIN_MASTER_KEY` (or `rover.admin.model.master-key`), or point `rover.admin.model.master-key-file` at a separate directory or mounted volume. Keys, plaintext passwords, and ciphertext never appear in logs or responses.

### Persistence & record store (`rover.admin.storage.*` & `rover.admin.log-*`)

Admin stores operational evidence, telemetry samples, console accounts, security policies, and Agent sessions/tasks/checkpoints in one database engine:

- **Default SQLite WAL (`storage.type=sqlite`)**: initializes `./rover-logs/rover.db` automatically (`journal_mode=WAL`, `synchronous=FULL`, `busy_timeout=5000`) with zero external setup — ideal for single-node Admin. Because `rover-logs/` is local (and gitignored), stop Admin or use SQLite online backup before copying the database file.
- **Centralized MySQL / PostgreSQL (`storage.type=mysql|postgresql`)**: configure `url`, `username`, and `password` to use HikariCP with automatic schema initialization and share state across multiple Admin replicas.
- **Legacy H2 (`storage.type=h2`)**: retained for compatibility with existing `<path>.mv.db` files.

Writes are asynchronous and dual-queued (diagnostic evidence first, telemetry best-effort), and a purge task runs every 60 minutes per retention window. See [Rover Ops Agent §6.3](./ops-agent.md#63-record-store-and-telemetry-collection) for what gets written and how the Agent queries it.

## Agent Workbench configuration

| Configuration | Default | Description | Applied |
| --- | --- | --- | --- |
| `rover.agent.production-mode` | `false` | Production mode switch (env `ROVER_AGENT_PRODUCTION_MODE`); forbids default `admin/admin` password and enforces production approval guardrails | Restart |
| `rover.agent.start-writes-stopped` | `false` | Start with all Agent write actions halted (env `ROVER_AGENT_START_WRITES_STOPPED`) | Restart |
| `rover.agent.limits.task-timeout-seconds` | `300` | End-to-end task timeout in seconds (counted from worker start; streaming output does not extend it) | Restart |
| `rover.agent.limits.max-model-calls` | `20` | Shared model-call budget per task across target resolution, retries, planning, and tool loops | Restart |
| `rover.agent.limits.max-output-tokens` | `4096` | Max output tokens per model call | Restart |
| `rover.agent.limits.max-total-tokens` | `100000` | Cumulative token budget per task (input + output + reasoning; estimated locally when provider omits usage) | Restart |
| `rover.agent.limits.max-repeated-tool-results` | `3` | Cutoff for consecutive identical tool results to prevent loops | Restart |
| `rover.agent.execution.worker-threads` | `2` | Investigation worker threads (1–32); blocking model and read-port calls use only these threads, never Servlet threads | Restart |
| `rover.agent.execution.queue-capacity` | `16` | Execution queue capacity (1–1000); full queue rejects with `429` (never unbounded) | Restart |
| `rover.agent.execution.task-capacity` | `200` | Task registration capacity (1–10000); finished tasks may be evicted, running tasks never are | Restart |
| `rover.agent.context.recent-message-limit` | `8` | Recent messages carried into a follow-up (env `ROVER_AGENT_CONTEXT_MESSAGE_LIMIT`) | Restart |
| `rover.agent.alerts.owner-user-id` | empty | Handler account for new alerts; empty uses the authenticated caller (env `ROVER_AGENT_ALERT_OWNER`, affects new sessions only) | Restart |
| `rover.agent.planning.max-rounds` | `3` | Maximum planning rounds per dynamic investigation (>0) | Restart |
| `rover.agent.planning.max-tool-calls` | `10` | Maximum read-only capability calls per investigation (>0) | Restart |
| `rover.agent.planning.max-plan-steps` | `6` | Maximum steps in a single round's plan (>0) | Restart |
| `rover.agent.llm.target-timeout-seconds` | `10` | Wait cap for cheap fallback calls such as target resolution/planning (seconds; falls back to `rover.agent.llm.quick-timeout-seconds`, env `ROVER_AGENT_TARGET_TIMEOUT_SECONDS`) | Restart |
| `rover.agent.llm.report-timeout-seconds` | `30` | Timeout cap for report generation in seconds (env `ROVER_AGENT_REPORT_TIMEOUT_SECONDS`) | Restart |
| `rover.agent.metrics.enabled` | `true` | Master switch for Agent runtime metrics; `false` registers no meters without altering behavior | Restart |
| `management.metrics.export.prometheus.enabled` | `false` | External metrics export switch: when `true`, switches registry to `PrometheusMeterRegistry` exposed at `/actuator/prometheus` (metric names/tags `rover.agent.*` unchanged). Also add `prometheus` to `management.endpoints.web.exposure.include` | Restart |
| `management.endpoints.web.exposure.include` | `health,info` | Exposed Actuator endpoints; include `prometheus` to enable scraping | Restart |
| `spring.ai.tools.limits.max-total-tool-calls` | `30` | Total tool-call budget for one conversation task (keep aligned with `OpsTools.MAX_CALLS`) | Restart |
| `spring.ai.tools.limits.max-calls-per-tool-default` | `10` | Per-tool call limit within that budget | Restart |
| `spring.ai.openai.fast-base-url` / `fast-model` / `fast-api-key` | empty | Optional small model for cheap structured calls (target resolution / planning); falls back to the main model with thinking off when unset | Restart |

Out-of-range execution parameters or planning limits fail startup immediately so configuration mistakes never surface silently at runtime.

Metric names (prefix `rover.agent.`, written to the host process's `MeterRegistry`): `task.submitted` / `task.completed` / `task.failed` / `task.rejected` are counters; `task.active` / `task.queue.size` / `sse.connections` are gauges; `task.duration` (`status`), `model.duration` (`model`, `scene`), `model.calls` (`model`, `scene`, `outcome`), and `model.tokens` (`model`, `scene`, `kind`: `prompt`/`completion`) track latency, calls, and token usage. The legacy `model.error` metric was replaced by the `outcome` tag (`ok` / `not_configured` / `unavailable` / `timeout` / `error` / `empty` / `rejected`). Tags are bounded to `status`, `reason`, `model`, `scene`, `outcome`, and `kind` to avoid cardinality explosion.

## Gateway startup configuration

### Listener, threading, and connection limits

| Key | Default | Description | Apply |
| --- | --- | --- | --- |
| `rover.gateway.port` | `80` | Business listener port (serves HTTPS/WSS/h2 when TLS is enabled, or HTTP/1.1 + auto-detected `h2c` in plaintext mode) | Restart |
| `rover.gateway.adminEnabled` | `true` | Enables `/_manage/**`, route transaction store, and runtime config overlays | Restart |
| `rover.gateway.adminToken` | empty | `/_manage/**` token; blank = no auth (startup WARN). Prefer non-empty or `ROVER_STRICT_SECURITY=true` | Restart |
| `rover.gateway.server.bindHost` | `0.0.0.0` | Business listener address | Restart |
| `rover.gateway.server.workerThreads` | `0` (auto-clamped `[2, 16]`) | Netty Worker EventLoop thread count. `0` auto-converges to `min(max(2, CPU), 16)` (avoids oversubscription on high-core hosts); allowed range `0..256` | Restart; or `-Drover.gateway.workerThreads` |
| `rover.gateway.server.reusePort` | `false` | Enable kernel `SO_REUSEPORT` (active on Linux Epoll / macOS KQueue native transports) | Restart; or `-Drover.gateway.server.reusePort` |
| `rover.gateway.server.tcpFastOpen` | `0` (off) | `TCP_FASTOPEN` listen queue length; positive value (e.g. `256`) enables TFO on supported native Epoll/KQueue transports | Restart; or `-Drover.gateway.server.tcpFastOpen` |
| `rover.gateway.server.dispatchOnEventLoop` | `false` | Run the business handler directly on the EventLoop (event-loop execution). Default `false` uses the business thread pool to isolate I/O; set `true` only when the entire filter/plugin chain is non-blocking | Restart; or `-Drover.gateway.dispatchOnEventLoop` |
| `rover.gateway.server.ioTransport` | `auto` | Shared I/O transport for inbound EventLoops and outbound Channels. `auto` picks Epoll on Linux (standard in Docker Linux containers), KQueue on macOS, and NIO if natives are unavailable. Can pin `nio` / `epoll` / `kqueue` | Restart; or `-Drover.gateway.ioTransport` |
| `rover.gateway.server.maxContentLengthBytes` | `1048576` | Streaming request body limit in bytes (returns `413`, closes connection, tears down upstream immediately; no `HttpObjectAggregator`) | Restart |
| `rover.gateway.server.maxInflight` | `max(64, CPU×8)` | Global in-flight gate. Omit or `0` uses the default. Excess gets `503` with `INFLIGHT_LIMIT` | Restart; or `-Drover.gateway.maxInflight`. Positive YAML value wins |
| `rover.gateway.server.idleTimeoutSeconds` | `60` | Inbound Keep-Alive reader-idle timeout (seconds). Closes only when idle with no active request; no `408` | Restart; or `-Drover.gateway.server.idleTimeoutSeconds` |
| `rover.gateway.server.requestIdleTimeoutSeconds` | `30` | Partial-request idle timeout (seconds) while request body chunks are arriving; each chunk resets the timer | Restart; or `-Drover.gateway.server.requestIdleTimeoutSeconds` |
| `rover.gateway.server.maxWebSocketConnections` | `max(64, CPU×8)` | Maximum active WebSocket sessions per Gateway; excess upgrades get `503` | Restart; or `-Drover.gateway.server.maxWebSocketConnections` |
| `rover.gateway.server.maxSseConnections` | `max(1024, CPU×128)` | Maximum active SSE streams per Gateway (counted separately from `maxInflight`); excess gets `503` + `Retry-After` | Restart; or `-Drover.gateway.server.maxSseConnections` |
| `rover.gateway.server.maxStreamsPerIp` | `256` | Maximum concurrent SSE + WebSocket connections per client IP; excess gets `429` with jittered `Retry-After` | Restart; or `-Drover.gateway.server.maxStreamsPerIp` |
| `rover.gateway.server.streamConnectRatePerSecond` | `0` (unlimited) | Global token-bucket limit on SSE / WebSocket setup per second; excess rejected with `429` before touching upstreams | Restart; or `-Drover.gateway.server.streamConnectRatePerSecond` |
| `rover.gateway.server.streamConnectBurst` | `2 × rate` | Burst capacity of the stream connect bucket | Restart; or `-Drover.gateway.server.streamConnectBurst` |
| `rover.gateway.server.trustedProxies` | empty | Trusted proxy IPs / CIDRs. `X-Forwarded-For` is trusted only when the direct peer matches; empty means direct peer IP only | Restart; or `-Drover.gateway.server.trustedProxies=10.0.0.0/8,192.168.1.5` |

### Outbound proxy & connection pools (`rover.gateway.proxy.*`)

| Key | Default | Description | Apply |
| --- | --- | --- | --- |
| `rover.gateway.proxy.outbound` | `netty` | Upstream proxy engine. Default `netty` natively supports `http://`, `https://`, `ws://`, `wss://`, `h2://`, `h2c://`, `grpc://`, and `grpcs://` (with outbound TLS/SNI verification and lock-free per-EventLoop pools). `jdk` is the legacy HTTP/1.1 `HttpClient` (`http://`/`https://` only; no HTTP/2 or gRPC), kept strictly for rollback/comparison | Restart; or `-Drover.gateway.proxy.outbound` |
| `rover.gateway.proxy.connectTimeoutMillis` | `3000` | Upstream connect timeout (ms) | Restart |
| `rover.gateway.proxy.requestTimeoutMillis` | `30000` | Startup default for upstream request timeout (ms); runtime-updatable via `gateway.request.timeoutMillis`, and overridable per route via `requestTimeoutMillis` | Restart |
| `rover.gateway.proxy.maxConnectionsPerEventLoop` | `64` | Max pooled connections per EventLoop × upstream `host:port`. Approximate total per upstream is `this value × effective workerThreads` (`workerThreads=0` auto-clamps to `[2, 16]`) | Restart; or `-Drover.gateway.proxy.maxConnectionsPerEventLoop` |
| `rover.gateway.proxy.maxPendingAcquires` | `256` | Max queued waiters when a pool is full | Restart; or `-Drover.gateway.proxy.maxPendingAcquires` |
| `rover.gateway.proxy.idleTimeoutSeconds` | `60` | Reader-idle timeout for idle pooled outbound connections (seconds) | Restart; or `-Drover.gateway.proxy.idleTimeoutSeconds` |
| `rover.gateway.proxy.streamIdleTimeoutSeconds` | `60` | No-data timeout for SSE/WebSocket (seconds); overridable per route via `streamIdleTimeoutSeconds` (`0` = unlimited) | Restart; or `-Drover.gateway.proxy.streamIdleTimeoutSeconds` |
| `rover.gateway.proxy.streamRetryAfterSeconds` | `5` | Base seconds for `Retry-After` on stream rejection; actual value randomized in `[base, 2×base]` | Restart; or `-Drover.gateway.proxy.streamRetryAfterSeconds` |
| `rover.gateway.proxy.webSocketMaxFramePayloadBytes` | `1048576` | Per-frame WebSocket payload limit in bytes; larger frames close with `1009` | Restart; or `-Drover.gateway.proxy.webSocketMaxFramePayloadBytes` |
| `rover.gateway.proxy.streamDrainJitterMillis` | `1000` | Max random delay (ms) when draining long-lived streams; `0` drains immediately | System property only: `-Drover.gateway.proxy.streamDrainJitterMillis` |
| `rover.gateway.proxy.streamReconcileIntervalMillis` | `15000` | Interval (ms) to reconcile active streams against discovery; `0` disables | System property only: `-Drover.gateway.proxy.streamReconcileIntervalMillis` |

### Persistent state storage (`rover.gateway.storage.*`)

Persists route change receipts (`RouteOperationStore`), instance isolations, and config actions. Zero-config defaults to a single embedded SQLite file (`config/routes.overlay.json.state.db`); switch to MySQL or PostgreSQL for multi-node shared state.

| Key | Default | Description | Apply |
| --- | --- | --- | --- |
| `rover.gateway.storage.type` | `sqlite` | Storage engine: `sqlite` (default embedded single file), `mysql`, `postgresql` (alias `pg`), or `h2` (legacy compatibility) | Restart |
| `rover.gateway.storage.path` | empty (`config/routes.overlay.json.state.db`) | Embedded DB base path (`sqlite` / `h2`); defaults next to `config/routes.overlay.json` (SQLite auto-appends `.db`) | Restart |
| `rover.gateway.storage.url` | empty | Full JDBC URL for external `mysql` / `postgresql` | Restart |
| `rover.gateway.storage.username` | empty | External DB username | Restart |
| `rover.gateway.storage.password` | empty | External DB password | Restart |
| `rover.gateway.storage.maxPoolSize` | `0` (auto) | Pool size; `<=0` uses defaults (`4` for embedded, `10` for MySQL/PostgreSQL) | Restart |

### Native BoringSSL TLS / SNI / ALPN HTTP/2 & inbound/outbound mTLS (`rover.gateway.tls.*`)

Gateway bundles native BoringSSL (`io.netty:netty-tcnative-boringssl-static:2.0.69.Final`, auto-selected as `sslProvider=OPENSSL` with automatic JDK TLS fallback) and natively supports inbound TLS 1.3/1.2 termination, exact & wildcard SNI, ALPN `h2` / `http/1.1` negotiation, inbound/outbound mTLS with anti-spoofing verified certificate headers, atomic certificate hot-reload via `SniCertRegistry` / `GatewayHttpServer.reloadTls(...)`, and outbound TLS SNI + RFC 2818 hostname verification for `https://`, `wss://`, `h2://`, and `grpcs://`.

| Key | Default | Description | Apply |
| --- | --- | --- | --- |
| `rover.gateway.tls.enabled` | `false` | Enable inbound TLS termination; requires `certPath` and `keyPath` when `true` | Restart |
| `rover.gateway.tls.certPath` | empty | Default server PEM certificate chain path | Restart (atomic reload via `reloadTls`) |
| `rover.gateway.tls.keyPath` | empty | Default server PEM private key path (PKCS#8) | Restart (same) |
| `rover.gateway.tls.keyPassword` | empty | Password for encrypted private key; blank if unencrypted | Restart |
| `rover.gateway.tls.http2Enabled` | `true` | Negotiate ALPN `h2` alongside `http/1.1` when inbound TLS is enabled | Restart |
| `rover.gateway.tls.protocols` | `["TLSv1.3", "TLSv1.2"]` | Allowed TLS protocol versions | Restart |
| `rover.gateway.tls.clientAuth` | `NONE` | Inbound mTLS client authentication mode: `NONE` (default), `OPTIONAL`, or `REQUIRE` (case-insensitive) | Restart |
| `rover.gateway.tls.trustCertPath` | empty (system CA) | CA PEM bundle used to verify inbound mTLS client certificates; defaults to JVM truststore when blank | Restart |
| `rover.gateway.tls.forwardClientCertHeaders` | auto (`true` when `clientAuth != NONE`) | Strip spoofed client `X-Client-Cert-*` headers and forward verified client cert identity (`X-Client-Cert-CN`, `X-Client-Cert-Fingerprint` SHA-256, etc.) to upstreams | Restart |
| `rover.gateway.tls.sniCerts.<hostname>.certPath` | empty | Per-hostname SNI PEM certificate path (supports exact hosts and wildcards such as `*.example.com`) | Restart (atomic reload via `SniCertRegistry`) |
| `rover.gateway.tls.sniCerts.<hostname>.keyPath` | empty | Per-hostname SNI private key path | Restart |
| `rover.gateway.tls.sniCerts.<hostname>.keyPassword` | empty | Optional password for the SNI private key | Restart |
| `rover.gateway.tls.outboundTrustCertPath` | empty (system CA) | Custom CA PEM bundle for verifying outbound `https://`/`wss://`/`h2://`/`grpcs://` upstreams; defaults to JVM truststore | Restart; or `-Drover.gateway.tls.outboundTrustCertPath` |
| `rover.gateway.tls.outboundCertPath` | empty | Client certificate PEM path presented to upstreams for outbound mTLS (must be paired with `outboundKeyPath`) | Restart; or `-Drover.gateway.tls.outboundCertPath` |
| `rover.gateway.tls.outboundKeyPath` | empty | Client private key PEM path presented to upstreams for outbound mTLS (must be paired with `outboundCertPath`) | Restart; or `-Drover.gateway.tls.outboundKeyPath` |
| `rover.gateway.tls.outboundKeyPassword` | empty | Optional password for the outbound mTLS client private key | Restart; or `-Drover.gateway.tls.outboundKeyPassword` |
| `rover.gateway.tls.outboundInsecureSkipVerify` | `false` | Skip outbound certificate & hostname verification (**local self-signed testing only**; never enable in production) | Restart; or `-Drover.gateway.tls.outboundInsecureSkipVerify` |

### Global async structured access log (`rover.gateway.accessLog.*`)

Lock-free bounded async JSON access-log engine (`GlobalAccessLogSettings` / `AsyncAccessLogWriter`). Supports `stdout`, rotating JSONL `file`, or `http` (NDJSON / OTLP Logs) sinks with automatic default redaction of `authorization`, `cookie`, and `x-api-key`. All keys can also be overridden via `-Drover.gateway.accessLog.<key>`.

| Key | Default | Description | Apply |
| --- | --- | --- | --- |
| `rover.gateway.accessLog.enabled` | `false` | Master switch for global async structured JSON access logging | Restart; or `-Drover.gateway.accessLog.enabled` |
| `rover.gateway.accessLog.sink` | `stdout` | Output sink: `stdout`, `file`, or `http` | Restart / `-D` |
| `rover.gateway.accessLog.filePath` | empty | Rotating JSONL file path (required when `sink=file`) | Restart / `-D` |
| `rover.gateway.accessLog.maxFileSizeMb` | `100` | Max file size in MiB before rotation (`1..10240`) | Restart / `-D` |
| `rover.gateway.accessLog.maxBackups` | `5` | Number of rotated backup files retained (`0..100`) | Restart / `-D` |
| `rover.gateway.accessLog.httpEndpoint` | empty | HTTP log collector endpoint (required when `sink=http`; endpoints ending in `/v1/logs` auto-use OTLP format) | Restart / `-D` |
| `rover.gateway.accessLog.alwaysLogErrors` | `true` | Always emit logs for `>= 400` responses regardless of `sampleRate` | Restart / `-D` |
| `rover.gateway.accessLog.slowThresholdMs` | `1000` | Always emit logs for requests exceeding this latency (ms) | Restart / `-D` |
| `rover.gateway.accessLog.sampleRate` | `1.0` | Baseline sampling ratio (`0.0..1.0`) for normal requests | Restart / `-D` |
| `rover.gateway.accessLog.maxQueueSize` | `16384` | Bounded non-blocking ring/queue capacity (`2..1048576`) | Restart / `-D` |
| `rover.gateway.accessLog.batchSize` | `256` | Max records flushed per batch (`1..65536`) | Restart / `-D` |
| `rover.gateway.accessLog.flushIntervalMs` | `200` | Periodic flush interval in milliseconds (`1..60000`) | Restart / `-D` |
| `rover.gateway.accessLog.includeHeaders` | `[]` | Whitelist of request headers included in each JSON entry | Restart / `-D` (CSV) |
| `rover.gateway.accessLog.redactHeaders` | `[]` | Extra header names redacted to `[REDACTED]` (merged with default `authorization`, `cookie`, `x-api-key`) | Restart / `-D` (CSV) |

### Multi-node real-time config sync bus (`rover.gateway.sync.*`)

Propagates route/plugin revisions across multiple Gateway replicas sharing an external database (`GlobalSyncSettings` / `ConfigSyncBus`). Redis Pub/Sub uses the shared Lettuce client (`io.lettuce:lettuce-core:6.3.2.RELEASE`); PostgreSQL uses native `LISTEN/NOTIFY`. All keys also support `-Drover.gateway.sync.<key>`.

| Key | Default | Description | Apply |
| --- | --- | --- | --- |
| `rover.gateway.sync.enabled` | `false` | Enable multi-node real-time route/config synchronization | Restart; or `-Drover.gateway.sync.enabled` |
| `rover.gateway.sync.type` | empty | Sync backend: `redis`, `postgresql` (alias `postgres`), or `polling` (required when `enabled=true`) | Restart / `-D` |
| `rover.gateway.sync.nodeId` | empty (auto) | Node identifier used to ignore self-published sync notifications | Restart / `-D` |
| `rover.gateway.sync.channel` | `rover:config:sync` (Redis) / `rover_config_sync` (PG) | Pub/Sub or `LISTEN/NOTIFY` channel name | Restart / `-D` |
| `rover.gateway.sync.redisHost` | `127.0.0.1` | Redis host when `type=redis` | Restart / `-D` |
| `rover.gateway.sync.redisPort` | `6379` | Redis port when `type=redis` | Restart / `-D` |
| `rover.gateway.sync.redisPassword` | empty | Redis password when `type=redis` | Restart / `-D` |
| `rover.gateway.sync.redisDatabase` | `0` | Redis database index when `type=redis` | Restart / `-D` |
| `rover.gateway.sync.pgUrl` | empty (falls back to PG `storage`) | PostgreSQL JDBC URL when `type=postgresql`; automatically reuses `rover.gateway.storage.*` if PostgreSQL storage is configured | Restart / `-D` |
| `rover.gateway.sync.pgUsername` | empty | PostgreSQL username when `pgUrl` is specified | Restart / `-D` |
| `rover.gateway.sync.pgPassword` | empty | PostgreSQL password when `pgUrl` is specified | Restart / `-D` |
| `rover.gateway.sync.pollIntervalMs` | `2000` (`polling`) / `500` (`postgresql`) | Polling interval (`type=polling`) or PG notification poll timeout (`type=postgresql`) in ms | Restart / `-D` |

### Kubernetes Ingress / Gateway API HTTPRoute sync (`K8sSyncSettings` & Helm `gateway.k8sSync.*`)

`rover-gateway-core` provides a zero-third-party-SDK Kubernetes watch adapter (`K8sGatewaySyncAdapter` + `K8sRouteTranslator` + `K8sSyncSettings`) that translates `networking.k8s.io/v1 Ingress` and `gateway.networking.k8s.io/v1 HTTPRoute` resources into atomic `RouteConfig` snapshots (with In-Cluster ServiceAccount auth, `resourceVersion` Watch, and `410 Gone` automatic full resync). Helm deployment values are exposed under `gateway.k8sSync.*` in [`deploy/helm/rover-suite/values.yaml`](../deploy/helm/rover-suite/values.yaml) (which also provisions the read-only `ClusterRole`/`ClusterRoleBinding`).

| Field (`K8sSyncSettings` / Helm `gateway.k8sSync.*`) | Default | Description |
| --- | --- | --- |
| `apiServerUrl` | In-Cluster env `KUBERNETES_SERVICE_HOST`/`PORT` | Optional explicit Kubernetes API Server URL |
| `bearerToken` / `tokenFilePath` | `/var/run/secrets/kubernetes.io/serviceaccount/token` | ServiceAccount bearer token or mounted token file path |
| `caCertFilePath` / `insecureSkipTlsVerify` | `/var/run/secrets/kubernetes.io/serviceaccount/ca.crt` / `false` | Cluster CA certificate bundle for TLS verification |
| `namespace` | `*` (all namespaces) | Target namespace filter (`*` or empty watches all namespaces) |
| `ingressClassName` | `rover` | Only translate `Ingress` resources matching this `ingressClassName` |
| `gatewayName` | empty (all) | Only translate `HTTPRoute` resources referencing this `parentRefs.name` |
| `clusterDomain` | `cluster.local` | Cluster DNS suffix used to resolve Service FQDNs |
| `watchIngress` / `watchHttpRoute` | `true` / `true` | Enable watching `Ingress` and/or `HTTPRoute` (at least one must be `true`) |
| `connectTimeoutMillis` / `requestTimeoutMillis` / `watchTimeoutSeconds` | `5000` / `15000` / `300` | API client connect, request, and watch stream timeouts |
| `initialBackoffMillis` / `maxBackoffMillis` / `validateRoutes` | `500` / `30000` / `true` | Exponential watch reconnect backoff and pre-publish route validation |

### Active upstream health checks (`rover.gateway.healthCheck.*`)

Disabled by default (zero background threads, zero hot-path overhead). When enabled, actively probes static and dynamic upstream instances and automatically ejects/restores them.

| Key | Default | Description | Apply |
| --- | --- | --- | --- |
| `rover.gateway.healthCheck.enabled` | `false` | Master switch for active upstream health checks | Restart |
| `rover.gateway.healthCheck.type` | `tcp` | Probe protocol: `tcp` or `http` | Restart |
| `rover.gateway.healthCheck.httpPath` | `/health` | HTTP probe path when `type=http` (leading `/` normalized automatically) | Restart |
| `rover.gateway.healthCheck.intervalMillis` | `5000` | Probe interval in milliseconds (minimum `100`) | Restart |
| `rover.gateway.healthCheck.timeoutMillis` | `1500` | Per-probe timeout in milliseconds (minimum `50`) | Restart |
| `rover.gateway.healthCheck.unhealthyThreshold` | `3` | Consecutive failures to mark an upstream unhealthy | Restart |
| `rover.gateway.healthCheck.healthyThreshold` | `2` | Consecutive successes to mark an upstream healthy again | Restart |
| `rover.gateway.healthCheck.expectedStatuses` | `200..299` | HTTP status codes considered healthy when `type=http` (defaults to all 2xx) | Restart |

### Metrics, W3C tracing & OTLP export (`metrics` / `trace` / `otlp`)

Gateway natively propagates/mints W3C `traceparent` and `X-Trace-Id`, and ships a lightweight zero-dependency async OTLP/HTTP JSON span exporter for Jaeger / Tempo / OTel Collector.

| Key | Default | Description | Apply |
| --- | --- | --- | --- |
| `rover.gateway.metrics.enabled` | `true` | Startup metrics switch; `false` skips inflight/record on the hot path (503 reject counters still increment) | Restart; YAML-only when Admin is off |
| `rover.gateway.metrics.windowSeconds` | `300` | Metrics sliding window in seconds (max `300`) | Restart / runtime |
| `rover.gateway.trace.enabled` | `true` | Request timeline & W3C `traceparent` switch | Restart; YAML-only when Admin is off |
| `rover.gateway.trace.slowThresholdMillis` | `100` | Slow-request threshold (ms) | Restart / runtime |
| `rover.gateway.trace.sampleRate` | `0.0` | Sample rate `0.0..1.0` (`0` slow requests only, `1` all requests) | Restart / runtime |
| `rover.gateway.otlp.enabled` | `false` | Master switch for async OTLP/HTTP JSON trace export | Restart |
| `rover.gateway.otlp.endpoint` | `http://127.0.0.1:4318/v1/traces` | OTLP/HTTP Traces ingestion endpoint | Restart |
| `rover.gateway.otlp.serviceName` | `rover-gateway` | `service.name` resource attribute attached to exported spans | Restart |
| `rover.gateway.otlp.headers` | `{}` | Extra HTTP headers sent to the OTLP collector (e.g. `Authorization`) | Restart |
| `rover.gateway.otlp.batchSize` | `128` | Max spans per export batch | Restart |
| `rover.gateway.otlp.flushIntervalMillis` | `2000` | Periodic flush interval (ms) | Restart |
| `rover.gateway.otlp.queueCapacity` | `4096` | Bounded async queue capacity (drops on overflow to protect traffic) | Restart |
| `rover.gateway.otlp.timeoutMillis` | `3000` | HTTP export timeout (ms) | Restart |

### Service discovery, global filters, rate limit, circuit breaker, retry & CORS

| Key | Default | Description | Apply |
| --- | --- | --- | --- |
| `rover.gateway.discovery.type` | `STATIC` in code / `nameserver` in example | `static`, `nameserver`, or `nacos` | Restart |
| `rover.gateway.discovery.nameserver.address` | `127.0.0.1:8888` | Nameserver TCP address | Restart |
| `rover.gateway.discovery.nameserver.reconcileIntervalMs` | `30000` | Local-cache reconciliation interval (ms) | Restart |
| `rover.gateway.discovery.nameserver.token` | empty | Gateway-to-Nameserver protocol token | Restart |
| `rover.gateway.discovery.nacos.serverAddr` | `127.0.0.1:8848` | Nacos address; required when `discovery.type=nacos` (build with `-Pnacos` or include the adapter) | Restart |
| `rover.gateway.discovery.nacos.namespace` | empty | Namespace ID; leave empty for public (do not write `public`) | Restart |
| `rover.gateway.discovery.nacos.username` | empty | Nacos username; leave empty when auth is off | Restart |
| `rover.gateway.discovery.nacos.password` | empty | Nacos password; leave empty when auth is off | Restart |
| `rover.gateway.discovery.nacos.timeoutMs` | `3000` | Naming request timeout (ms) | Restart |
| `rover.gateway.loadbalance.strategy` | `round_robin` | Load balancer: `round_robin`, `random`, `weighted_round_robin`, `ip_hash`, `least_connections`, or custom SPI `name()` / FQCN | Restart |
| `rover.gateway.filters.enabled` | `true` | Global filter chain switch | Restart; runtime key below |
| `rover.gateway.filters.pluginDir` | `plugins` | External Filter / LoadBalancer / RoutePluginFactory JAR directory | Restart |
| `rover.gateway.filters.accessLog` | `true` | Assemble access-log filter (logs at `DEBUG`, silent at default `INFO`) | Restart |
| `rover.gateway.filters.classes` | `[]` | Explicit filter implementation FQCNs | Restart |
| `rover.gateway.rateLimit.enabled` | `false` | Per-Gateway local rate-limit switch (auto-skipped for routes that enable the route-level `rate-limit` plugin) | Restart / runtime |
| `rover.gateway.rateLimit.algorithm` | `token_bucket` | `token_bucket` or `sliding_window` | Restart / runtime |
| `rover.gateway.rateLimit.key` | `path` | `global` for one instance or `path` per request path | Restart / runtime |
| `rover.gateway.rateLimit.permitsPerSecond` | `1000` | Token-bucket refill rate | Restart / runtime |
| `rover.gateway.rateLimit.burst` | `2000` | Token-bucket capacity/burst limit | Restart / runtime |
| `rover.gateway.rateLimit.limit` | `1000` | Max requests in a sliding window | Restart / runtime |
| `rover.gateway.rateLimit.windowSeconds` | `1` | Sliding-window length (`1..3600` seconds) | Restart / runtime |
| `rover.gateway.circuitBreaker.enabled` | `false` | Process-local circuit breaker per upstream `host:port` | Restart / runtime |
| `rover.gateway.circuitBreaker.failureThreshold` | `5` | Consecutive failures before opening | Restart / runtime |
| `rover.gateway.circuitBreaker.openSeconds` | `10` | Open duration (`1..3600` seconds) | Restart / runtime |
| `rover.gateway.circuitBreaker.recovery` | `all` | `all` = reopen all traffic after rest; `half` = single probe | Restart / runtime |
| `rover.gateway.retry.enabled` | `false` | Retry next instance once on connect failure before request is sent | Restart / runtime |
| `rover.gateway.rewrite.stripPrefix` | empty | Global rewrite prefix (prefer per-route `stripPrefix`) | Restart |
| `rover.gateway.cors.enabled` | `false` in code / `true` in example | Global CORS switch (prefer route-level `cors` plugin for fine-grained control) | Restart |
| `rover.gateway.cors.allowedOrigins` | `[]` | Allowed origins (`*` for development only) | Restart |
| `rover.gateway.cors.allowedMethods` | `[]` | Allowed HTTP methods | Restart |
| `rover.gateway.cors.allowedHeaders` | `[]` | Allowed headers (`*` means any) | Restart |
| `rover.gateway.cors.credentials` | `false` | Allow credentials | Restart |
| `rover.gateway.cors.maxAgeSeconds` | `1800` | CORS preflight cache duration (seconds) | Restart |
| `rover.gateway.pluginConfigs` | `{}` | Reusable named plugin templates (`bundleId -> {pluginName -> configMap}`), referenced by routes via `pluginConfigId` | Restart / `/_manage/plugin-configs` hot reload |

Behavior notes:

- **Local vs distributed limiter & circuit breaker**: global `rover.gateway.rateLimit` / `circuitBreaker` maintain process-local state only. For cluster-wide coordinated quotas, enable the route-level `rate-limit` plugin with `policy: redis` (backed by shared `io.lettuce:lettuce-core:6.3.2.RELEASE` with automatic local GCRA fallback).
- **Connect-fail retry**: retries one alternate healthy instance only if the request was never sent (`resources.retries.connect` / `rover_gateway_retries_total{reason="connect"}`).
- **`adminEnabled: false`**: skips the route transaction store, legacy route JSON, and runtime overlay, returning `404` on `/_manage/**` (while `/healthz` and `/readyz` continue to respond).
- **503 rejection header**: `X-Rover-Reject-Reason` reports `INFLIGHT_LIMIT`, `NO_UPSTREAM`, or `CIRCUIT_OPEN`.

<a id="route-fields"></a>

### Route fields & 18 built-in route plugins

`rover.gateway.routes` is an array indexed by a compressed **Radix Tree** for multi-dimensional matching. Each route supports:

| Field | Description |
| --- | --- |
| `id` | Unique route identifier |
| `businessPrefix` | Path pattern supporting static prefixes (`/api/orders`), path parameters (`/api/users/:id`), and wildcards (`/static/*filepath`) |
| `hosts` | Optional list of `Host` patterns (exact `api.example.com` or wildcard `*.example.com`) |
| `methods` | Optional list of HTTP methods (`GET`, `POST`, etc.) |
| `priority` | Optional explicit priority integer (higher wins; default `0`) |
| `conditions` | Optional list of `header`/`query` predicates (all must match): `{source, name, operator (==|!=|~=|in|exists), value, values}` |
| `targetUrl` / `targetUrls` | Static upstreams (mutually exclusive with `targets`). Default `netty` outbound supports `http://`, `https://`, `h2://`, `h2c://`, `grpc://`, and `grpcs://`; `targetUrls` items accept `\|weight` |
| `targets` | Dynamic / versioned targets (mutually exclusive with `targetUrl`/`targetUrls`): list of `{serviceName, group, weight}`. All targets on one route must share `serviceName`, `weight ∈ 0..10000` (`0` = paused), total weight `> 0` |
| `stickyHeader` | Optional request header (`[A-Za-z0-9-]+`) for sticky canary routing; falls back to client IP when omitted |
| `stripPrefix` | Optional path prefix stripped before forwarding |
| `requestTimeoutMillis` | Optional per-route upstream request timeout override (ms) |
| `streamIdleTimeoutSeconds` | Optional per-route SSE/WS idle timeout override (seconds; `0` = unlimited) |
| `pluginConfigId` | Optional reference to a reusable bundle defined in `rover.gateway.pluginConfigs` (validated at startup) |
| `plugins` | Optional inline route-level plugin map (`pluginName -> configMap`); inline entries override same-named plugins inherited from `pluginConfigId`. Every plugin accepts `_priority` and `_disabled` |

**18 built-in route-level plugins** (ordered by default priority; full schema and YAML examples in [Route Plugins Guide](./ROUTE_PLUGINS.zh-CN.md)):

| Plugin | Priority | Capability |
| --- | :---: | --- |
| `access-log` | `10` | Lock-free async structured JSON access log (`stdout`/`file`/`http` NDJSON or OTLP) with automatic sensitive header redaction |
| `mock-response` | `50` | Short-circuit at the gateway with custom status, headers, and body |
| `proxy-cache` | `80` | `GET`/`HEAD` response cache (`memory` LRU or shared Lettuce `redis` supporting standalone, TLS `rediss://`, Sentinel, Cluster) |
| `ip-restriction` | `100` | CIDR allowlist / denylist (pairs with `trustedProxies`) |
| `request-validation` | `115` | Required headers/query regex & recursive JSON Schema body validation (streaming-safe via `InboundBodyPipe`) |
| `waf` | `120` | Compact `char[]` Aho-Corasick ReDoS-safe WAF (`sqli`/`xss`/`path-traversal`/`cmd-injection`/`ssrf`/`scanner`, `inspectBody`, and `customRules`) |
| `cors` | `150` | Fine-grained per-route CORS and preflight handling |
| `circuit-breaker` | `170` | Per-route sliding-window error-rate & slow-call circuit breaker (`CLOSED`/`OPEN`/`HALF_OPEN`) with custom fallback |
| `fault-injection` | `180` | Non-blocking delay injection and probabilistic abort for chaos testing |
| `key-auth` | `200` | Constant-time API key verification and consumer header propagation |
| `jwt-auth` | `210` | `HS256`/`HS384`/`HS512`/`RS256`/`ES256` JWT verification, static PEM, inline/remote JWKS & OIDC auto-discovery with dynamic `kid` rotation |
| `ext-plugin-pre-req` | `250` | Netty EventLoop non-blocking TCP & native UDS binary RPC bridge to external Rust / Python runners ([`ext-runners/`](../ext-runners/README.md)) |
| `rate-limit` | `300` | Per-route `local` GCRA/sliding-window or Lettuce `redis` cluster Lua rate limiter with automatic local fallback |
| `grpc-transcode` | `390` | HTTP/1.1 JSON → HTTP/2 `application/grpc+json` framing & automatic `grpc-status` → HTTP status mapping |
| `header-rewrite` | `400` | Request header set/add/remove and URI path rewrite |
| `response-rewrite` | `450` | Response header manipulation before flushing back to the client |
| `response-compress` | `460` | Streaming response compression (**`gzip` / `deflate` only**; no `brotli`/`zstd`; auto-skips SSE and payloads `< minLength`) |
| `traffic-mirror` | `480` | Async non-blocking shadow traffic mirroring |

A 95/5 canary with a reusable plugin bundle:

```yaml
rover:
  gateway:
    pluginConfigs:
      public-api-base:
        cors:
          allowOrigins: ["https://app.example.com"]
        response-rewrite:
          set:
            X-Content-Type-Options: "nosniff"
    routes:
      - id: order-api
        businessPrefix: /api/orders/:id
        hosts: ["api.example.com"]
        methods: [GET, POST]
        priority: 10
        targets:
          - serviceName: order-service
            group: v1
            weight: 95
          - serviceName: order-service
            group: v2
            weight: 5
        stripPrefix: /api
        requestTimeoutMillis: 15000
        pluginConfigId: public-api-base
        plugins:
          waf:
            mode: block
          jwt-auth:
            algorithm: HS256
            secret: "replace-with-32-char-production-secret"
```

Raising `v2` from `5` to `20` (and `v1` from `95` to `80`) keeps the same keys on `v2` (weight intervals only expand leftward). See [Gateway versioned gray release](./gateway-gray-release.md) for the algorithm and management flow.

Admin-saved routes and operation receipts share a transaction in persistent storage: by default the single SQLite file `config/routes.overlay.json.state.db` (paired with a `.fence.json` generation/high-water witness), or the configured MySQL/PostgreSQL database when `rover.gateway.storage.type` is set (`.state.mv.db` applies only when explicitly set to `h2`), replacing the YAML route list as a whole. See [`deploy/docker/config/rover-gateway-nacos.yml`](../deploy/docker/config/rover-gateway-nacos.yml) for a full Nacos example.

## Gateway runtime configuration

| Key | Default | Description |
| --- | --- | --- |
| `gateway.loadbalance.strategy` | `round_robin` | Startup/plugin-mounting setting; built-in strategy, SPI `name()`, or implementation FQCN; not edited from Admin |
| `gateway.request.timeoutMillis` | `30000` | Gateway request timeout in milliseconds |
| `gateway.filter.enabled` | `true` | Filter chain switch; note the singular `filter` |
| `gateway.rateLimit.enabled` | `false` | Enable the built-in per-Gateway local limiter |
| `gateway.rateLimit.algorithm` | `token_bucket` | `token_bucket` or `sliding_window` |
| `gateway.rateLimit.key` | `path` | `global` for the whole Gateway, or `path` for each request path |
| `gateway.rateLimit.permitsPerSecond` | `1000` | Token bucket refill rate (requests/second) |
| `gateway.rateLimit.burst` | `2000` | Token bucket capacity (requests) |
| `gateway.rateLimit.limit` | `1000` | Maximum requests in one sliding window |
| `gateway.rateLimit.windowSeconds` | `1` | Sliding window length in seconds |
| `gateway.circuitBreaker.enabled` | `false` | Enable the process-local circuit breaker |
| `gateway.circuitBreaker.failureThreshold` | `5` | Consecutive failures before opening |
| `gateway.circuitBreaker.openSeconds` | `10` | How long to stay open |
| `gateway.circuitBreaker.recovery` | `all` | `all` = everyone may retry after the rest; `half` = one probe only |
| `gateway.retry.enabled` | `false` | Retry the next instance on connect failure |
| `gateway.metrics.enabled` | `true` | Metrics collection switch; `false` skips inflight/record on the hot path |
| `gateway.metrics.windowSeconds` | `300` | Metrics sliding window, capped at 300 seconds |
| `gateway.trace.enabled` | `true` | Request timeline switch; `false` skips `markPhase` and minted trace IDs |
| `gateway.trace.slowThresholdMillis` | `100` | Record a timeline when a request exceeds this value |
| `gateway.trace.sampleRate` | `0.0` | `0` slow requests only, `1` all requests, or a decimal in `0..1` |

Plugins implementing `ConfigurablePlugin` add hot-reloadable keys under `gateway.plugin.<namespace>.<key>`. Changing built-in rate-limit settings or toggling the circuit breaker rebuilds the filter chain atomically while in-flight requests finish on their original chain.

Except for `gateway.loadbalance.strategy`, hot-update keys persist to `config/gateway-runtime.overlay.json`. Adding/replacing plugin JARs or changing ports, bind addresses, tokens, discovery, TLS startup settings, active health checks, OTLP, storage backend, or global CORS requires a Gateway restart.

### Configuration precedence

With `adminEnabled: true`, startup precedence is **YAML baseline → persistent managed state (runtime overlay + route transaction store)**. An Admin save makes managed state win after restart; merely opening Admin does not write it. Inspect `config/gateway-runtime.overlay.json` for runtime settings and the route transaction store (default SQLite `config/routes.overlay.json.state.db`, or your MySQL/PostgreSQL database) for routes; see [receipt recovery rules](gateway-operation-receipts.zh-CN.md).

`gateway.loadbalance.strategy` is not edited from Admin and is not written to `config/gateway-runtime.overlay.json`.

## Nameserver startup configuration

| Key | Default | Description | Apply |
| --- | --- | --- | --- |
| `rover.nameserver.port` | `8888` | TCP registration/discovery/subscription port | Restart |
| `rover.nameserver.bindHost` | `0.0.0.0` | TCP bind address | Restart |
| `rover.nameserver.managePort` | `8889` | HTTP management and client API port | Restart |
| `rover.nameserver.manageBindHost` | `0.0.0.0` | HTTP bind address | Restart |
| `rover.nameserver.token` | empty | Protocol token; blank = no auth (startup WARN). Prefer non-empty or strict security | Restart |
| `rover.nameserver.adminToken` | empty | `/_manage/**` management token; same as above | Restart |
| `rover.nameserver.clientApiEnabled` | `false` | Enable `/v1/client/**` HTTP+JSON registration, heartbeat, deregistration, **and service discovery (`GET /v1/client/instances` with `ETag`/`If-None-Match` 304 caching)** for [`clients/`](../clients/README.md) SDKs | Restart |
| `rover.nameserver.heartbeatTimeoutMillis` | `15000` | Heartbeat timeout (ms) before marking an instance unhealthy | Restart / runtime |
| `rover.nameserver.healthCheckIntervalMillis` | `5000` | Health check scan interval (ms) | Restart / runtime |
| `rover.nameserver.instanceExpireMillis` | `30000` | Ephemeral instance expiration timeout (ms) | Restart / runtime |
| `rover.nameserver.pushEnabled` | `true` | Service-change push switch | Restart / runtime |
| `rover.nameserver.writeAckMode` | `SINGLE` | `SINGLE`/`HALF`/`ALL`; single-node semantics today | Restart |
| `rover.nameserver.allowClientAckOverride` | `false` | Allow clients to override ACK strength | Restart |
| `rover.nameserver.cluster.enabled` | `false` | Reserved cluster switch; keep disabled today | Restart |
| `rover.nameserver.cluster.nodeId` | empty | Reserved node ID | Restart |
| `rover.nameserver.cluster.nodes` | `[]` | Reserved cluster node addresses | Restart |
| `rover.nameserver.cluster.replicationFactor` | `1` | Reserved replica count | Restart |

## Nameserver runtime configuration (Admin hot-update)

| Key | Default | Description |
| --- | --- | --- |
| `nameserver.health.checkIntervalMillis` | `5000` | Health scan interval |
| `nameserver.heartbeat.timeoutMillis` | `15000` | Mark an instance unhealthy after this timeout |
| `nameserver.instance.expireMillis` | `30000` | Expire and remove ephemeral instances after this duration |
| `nameserver.push.enabled` | `true` | Service-change push switch |

These keys persist to `config/nameserver-runtime.overlay.json` and remain subject to component validation and instance state.

`managePort: 0` only disables the Nameserver HTTP management listener; it does not ignore an existing `config/nameserver-runtime.overlay.json`. Inspect or remove the applicable overlay value when YAML must regain ownership.
