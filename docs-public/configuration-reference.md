# Configuration Reference

External files under `config/` take precedence over classpath defaults. Startup
configuration normally requires a restart. Admin runtime changes are written to
the corresponding `*-runtime.overlay.json`; the component decides whether they
can be applied immediately. The authoritative list of current values, defaults,
and `hotReloadable` flags is returned by `GET /api/configs`.

## Process-level security (not YAML)

| Switch | Meaning |
| --- | --- |
| Env `ROVER_STRICT_SECURITY=true` | Blank `adminToken` / Nameserver protocol `token` **refuse to start** |
| JVM `-Drover.strictSecurity=true` | Same |

See [`deploy/production/`](../deploy/production/) for copy-ready templates.

Health probe: `GET /_manage/health` → `{"status":"UP","component":"..."}`
(same admin-token rules as other manage APIs).

## Admin startup configuration

| Key | Default | Description | Apply |
| --- | --- | --- | --- |
| `server.port` | `9090` | Admin HTTP port | Restart |
| `rover.admin.gateway-url` | `http://127.0.0.1:80` | Gateway management base URL | Restart |
| `rover.admin.nameserver-manage-url` | `http://127.0.0.1:8889` | Nameserver management base URL | Restart |
| `rover.admin.admin-token` | empty | `X-Rover-Admin-Token` sent to downstream components; unrelated to console sign-in | Restart |
| Console account | `admin` / `admin` | One shared account in the record store table `admin_user`. Seeded only when that table is empty | First startup |
| `rover.admin.log-store-path` | `./rover-logs/rover` | Location of the local H2 record store (real file `<path>.mv.db`); missing directories are created. One store holds four things: recorded operational evidence (`records`, read back through the `queryLogs` tool), the agent's session/investigation aggregate (`agent_session` / `agent_message` / `agent_incident` / `agent_task` / `agent_step` / `agent_evidence`), safe resume points (`agent_checkpoint`, one per completed tool and per stage boundary), and resource notes (`resource_note`). The three agent groups migrate through `agent_schema_migrations`. Blank falls back to in-memory agent state, lost on restart | Restart |
| `rover.admin.log-retention-days` | `30` | Retention for diagnostic evidence (config change / rollback / error / instance health flip); purged when older | Restart |
| `rover.admin.log-telemetry-retention-days` | `3` | Retention for high-volume telemetry (metric samples / slow and 5xx traces). Shorter on purpose so the store does not bloat | Restart |
| `rover.admin.log-collect-interval-seconds` | `30` | Telemetry collection interval: how often Gateway / Nameserver status, metrics, instances and traces are sampled into the record store (minimum 5; the first round is delayed by one cycle) | Restart |
| `rover.admin.log-queue-capacity` | `8192` | Normal (telemetry) queue capacity; best-effort — writes are dropped when full and never make a business request wait | Restart |
| `rover.admin.log-critical-capacity` | `16384` | Critical (diagnostic evidence) queue capacity; full queue waits briefly instead of dropping records | Restart |
| `rover.admin.model.config-file` | empty = `config/admin-model.properties` under the working directory | Model config file path (UTF-8 properties, holds the `api-key-enc` ciphertext); an empty config is created on startup when the file is missing, and the whole `config/` directory is gitignored; env `ROVER_ADMIN_MODEL_CONFIG_FILE` | Restart |
| `rover.admin.model.master-key` | empty | Base64 that decodes to 32 bytes is used directly as the AES key; otherwise a password is run through PBKDF2-HMAC-SHA256 (65536 rounds); env `ROVER_ADMIN_MASTER_KEY` | Restart |
| `rover.admin.model.master-key-file` | empty = `master.key` next to the config file | Master key file; a 32-byte random master key is generated and persisted on first encryption; env `ROVER_ADMIN_MASTER_KEY_FILE` | Restart |
| `server.servlet.session.timeout` | `30m` | Console session timeout | Restart |
| `server.servlet.session.cookie.name` | `ROVERADMIN_SESSION` | Session cookie name | Restart |
| `server.servlet.session.cookie.http-only` | `true` | Session cookie is HTTP-only | Restart |
| `server.servlet.session.cookie.same-site` | `Strict` | Session cookie SameSite policy | Restart |

`rover.admin.admin-token` is only sent as `X-Rover-Admin-Token` when Admin calls
Gateway/Nameserver; it is unrelated to console sign-in.

Console pages and all of `/api/*` require sign-in: pages redirect to `/login.html`
and `/api/*` returns `401`. The account lives in the record store's `admin_user`
table. The default username and password are both `admin`, and everyone shares that
one account. The session cookie is `ROVERADMIN_SESSION` (HttpOnly, SameSite=Strict)
with a timeout taken from `server.servlet.session.timeout`.

### Master key isolation and the startup warning

How strong `api-key-enc` really is depends on whether the master key is stored apart from the configuration:
by default `master.key` sits next to `admin-model.properties`, so copying the directory also copies the key —
equivalent to no encryption. In that case startup logs one `[SECURITY WARNING]` (it neither blocks startup nor
removes the auto-generation mechanism). For production, do one of two things: set the `ROVER_ADMIN_MASTER_KEY`
environment variable (or `rover.admin.model.master-key`), or point `rover.admin.model.master-key-file` at a
separate directory or mounted volume. Keys, plaintext passwords, and ciphertext never appear in logs or responses.

### Record store (`rover.admin.log-*`)

The six keys above configure the local H2 record store inside the Admin process: config changes / rollbacks / failed
writes, component and instance health flips, per-cycle aggregated metric samples, and slow or 5xx traces all land there,
whether or not anyone asks a question. Writes are asynchronous and dual-queued (diagnostic evidence first, telemetry
best-effort), and a purge task runs every 60 minutes with one retention window per category. **This data is local**
(`rover-logs/` is gitignored): wipe the directory or move hosts and it is gone, and replicated Admin instances each write
their own history — it is not a cross-host audit source. What gets written and how the Agent reads it is documented in
[Rover Ops Agent §6.3](./ops-agent.md#63-record-store-and-telemetry-collection).

## Agent Workbench configuration

| Configuration | Default | Description | Applied |
| --- | --- | --- | --- |
| `rover.agent.execution.worker-threads` | `2` | Investigation worker threads (1–32); blocking model and read-port calls use only these threads, never Servlet request threads | Restart |
| `rover.agent.execution.queue-capacity` | `16` | Execution queue capacity (1–1000); a full queue rejects submissions with `429`. Never an unbounded queue | Restart |
| `rover.agent.execution.task-capacity` | `200` | Task registration capacity (1–10000); finished tasks may be evicted by the retention policy, running tasks never are | Restart |
| `rover.agent.context.recent-message-limit` | `8` | Number of recent messages carried into a follow-up | Restart |
| `rover.agent.alerts.owner-user-id` | empty | Handler account for new alerts; empty uses the authenticated caller. Set an existing on-call account to route alerts there while `Incident.triggeredBy` retains the source. Env `ROVER_AGENT_ALERT_OWNER`; existing sessions are not reassigned, and team authorization is not implemented | Restart |
| `rover.agent.planning.max-rounds` | `3` | Maximum planning rounds per dynamic investigation (>0); once reached, collection stops and the limit is recorded as a limitation | Restart |
| `rover.agent.planning.max-tool-calls` | `10` | Maximum read-only capability calls per investigation (>0); after the limit no further call is made and skipped steps are reported honestly | Restart |
| `rover.agent.planning.max-plan-steps` | `6` | Maximum steps in a single round's plan (>0); extra steps are truncated by plan validation, and any unregistered write capability is dropped | Restart |
| `rover.agent.llm.quick-timeout-seconds` | `10` | Wait cap for cheap calls that can always fall back — target resolution, investigation planning (seconds; `0` = use the model config timeout); retried once on timeout only, and the AI interpretation and the conversation path are unaffected | Restart |
| `spring.ai.tools.limits.max-total-tool-calls` | `30` | Total tool-call budget for one task on the conversation path; keep it in sync with `OpsTools.MAX_CALLS`. Too small and a sentence asking three things gets cut off mid-collection | Restart |
| `spring.ai.tools.limits.max-calls-per-tool-default` | `10` | Per-tool call limit within that budget | Restart |
| `spring.ai.openai.fast-base-url` / `fast-model` / `fast-api-key` | empty | Optional small model for cheap structured calls (target resolution / investigation planning); falls back to the main model with thinking off when unset | Restart |
| `rover.agent.metrics.enabled` | `true` | Master switch for Agent runtime metrics; `false` (emergency degradation) registers no meters and changes no business logic | Restart |
| `management.metrics.export.prometheus.enabled` | `false` | 指标对外出口开关：置 `true` 后注册表切换为 `PrometheusMeterRegistry`，由 `/actuator/prometheus` 供抓取；指标名与标签口径不变（`rover.agent.*`）。需同步在 `management.endpoints.web.exposure.include` 中加入 `prometheus` | Restart |
| `management.endpoints.web.exposure.include` | `health,info` | Actuator 暴露的端点；加入 `prometheus` 即可抓取指标 | Restart |

An out-of-range execution parameter or planning limit fails startup on the spot, so a configuration mistake surfaces
at startup instead of appearing later as "a task rejected for no reason" or "an investigation stopping early".

Metric names (prefix `rover.agent.`, written to the host process's single `MeterRegistry` — default an in-process `SimpleMeterRegistry`, switchable to `PrometheusMeterRegistry` via `management.metrics.export.prometheus.enabled`): `task.submitted` /
`task.completed` / `task.failed` / `task.rejected` are counters; `task.active` / `task.queue.size` /
`sse.connections` are current values; `task.duration` (tag `status`), `model.duration` (tags `model`, `scene`),
`model.calls` (tags `model`, `scene`, `outcome`), and `model.tokens` (tags `model`, `scene`, `kind` — `prompt` or
`completion`; usage that is unavailable is not reported at all, never recorded as 0) cover latency, call counts,
and token usage. The old `model.error` was removed: a single failed boolean can only answer "how many failures",
not "which stage failed", and is now replaced by the `outcome` tag on `model.calls`
(`ok` / `not_configured` / `unavailable` / `timeout` / `error` / `empty` / `rejected`, where `rejected` means "the
model returned text that violates the output contract"). `scene` uses a finite set of Chinese values
(`目标解析`, `调查规划`, `解读`, `对话`), blank input normalizes to `unknown`, and values longer than 24
characters are truncated.
Tags are limited to the finite `status`, `reason`, `model`, `scene`, `outcome`, and `kind` values;
model names are normalized and truncated, so tag cardinality stays bounded.

## Gateway startup configuration

| Key | Default | Description | Apply |
| --- | --- | --- | --- |
| `rover.gateway.port` | `80` | Business HTTP port | Restart |
| `rover.gateway.adminEnabled` | `true` | Enables `/_manage/**`, Admin route overlays, and runtime config overlays | Restart |
| `rover.gateway.adminToken` | empty | `/_manage/**` token; blank = no auth (startup WARN). Prefer non-empty or `ROVER_STRICT_SECURITY=true` | Restart |
| `rover.gateway.server.bindHost` | `0.0.0.0` | Business listener address | Restart |
| `rover.gateway.server.maxContentLengthBytes` | `1048576` | Request body limit (inbound pipe). Oversize returns 413 and closes the connection; any upstream already started is torn down immediately. No `HttpObjectAggregator` | Restart |
| `rover.gateway.server.dispatchOnEventLoop` | `false` | Run the business handler on the EventLoop. Default is the biz pool (I/O and business stay split). Set `true` only when the path is non-blocking | Restart; or `-Drover.gateway.dispatchOnEventLoop` |
| `rover.gateway.server.ioTransport` | `auto` | Same I/O family for inbound EventLoops and outbound Channels. `auto` selects Epoll on Linux (typical in a Docker Linux container), KQueue when the process runs on macOS, and NIO if natives are missing. Pin `nio` / `epoll` / `kqueue` (falls back to NIO when unavailable) | Restart; or `-Drover.gateway.ioTransport` |
| `rover.gateway.server.maxInflight` | `max(64, CPU×8)` | In-flight gate. Omit or `0` uses the default. Excess requests get 503 with `INFLIGHT_LIMIT` | Restart; or `-Drover.gateway.maxInflight`. A positive YAML value wins |
| `rover.gateway.server.idleTimeoutSeconds` | `60` | Inbound Keep-Alive reader-idle timeout. Close only when the connection is idle and not handling a request. No 408. Omit or `0` uses the default | Restart; or `-Drover.gateway.server.idleTimeoutSeconds` |
| `rover.gateway.server.requestIdleTimeoutSeconds` | `30` | While a request is still arriving, close the connection if the client sends no more bytes for this long (also tears down upstream). Each chunk resets the timer. After the body is complete, `proxy.requestTimeoutMillis` applies. Omit or `0` uses the default | Restart; or `-Drover.gateway.server.requestIdleTimeoutSeconds` |
| `rover.gateway.server.maxWebSocketConnections` | `max(64, CPU×8)` | Maximum active WebSocket sessions per Gateway; excess upgrades receive `503`. Omit or `0` uses the default | Restart; or `-Drover.gateway.server.maxWebSocketConnections` |
| `rover.gateway.metrics.enabled` | `true` | Startup metrics switch; `false` skips inflight/record on the hot path. 503 reject counters still increment | Restart; YAML-only when Admin is off |
| `rover.gateway.metrics.windowSeconds` | `300` | Metrics sliding window (seconds) | Restart / runtime |
| `rover.gateway.trace.enabled` | `true` | Startup timeline switch; `false` skips `markPhase` and minted trace IDs | Restart; YAML-only when Admin is off |
| `rover.gateway.trace.slowThresholdMillis` | `100` | Slow-request threshold | Restart / runtime |
| `rover.gateway.trace.sampleRate` | `0.0` | Sample rate `0..1` | Restart / runtime |
| `rover.gateway.proxy.outbound` | `netty` | Upstream HTTP client. Default `netty` forwards `http://` only. `jdk` is the first-generation JDK `HttpClient` (HTTP/1.1), kept for rollback and comparison; it includes TLS, so an `https://` upstream can use this switch. Also `-Drover.gateway.proxy.outbound` | Restart |
| `rover.gateway.proxy.connectTimeoutMillis` | `3000` | Upstream connection timeout. Omit or `0` uses the default | Restart |
| `rover.gateway.proxy.requestTimeoutMillis` | `30000` | Startup default for request timeout. Omit or `0` uses the default; runtime can still change `gateway.request.timeoutMillis` | Restart |
| `rover.gateway.proxy.maxConnectionsPerEventLoop` | `64` | Max connections in each pool (one pool per EventLoop × upstream `host:port`). Omit or `0` uses the default. Rough total is this value × worker count (workers default to about CPU×2) | Restart; or `-Drover.gateway.proxy.maxConnectionsPerEventLoop` |
| `rover.gateway.proxy.maxPendingAcquires` | `256` | Max waiters when a pool is full. Omit or `0` uses the default | Restart; or `-Drover.gateway.proxy.maxPendingAcquires` |
| `rover.gateway.proxy.idleTimeoutSeconds` | `60` | Idle timeout for pooled upstream connections. In-flight exchanges are not evicted. Omit or `0` uses the default | Restart; or `-Drover.gateway.proxy.idleTimeoutSeconds` |
| `rover.gateway.proxy.streamIdleTimeoutSeconds` | `60` | No-data timeout for SSE and WebSocket; events and WebSocket ping/pong reset it. Omit or `0` uses the default | Restart; or `-Drover.gateway.proxy.streamIdleTimeoutSeconds` |
| `rover.gateway.server.maxSseConnections` | `max(1024, CPU×128)` | Maximum active SSE streams per Gateway, counted separately from `maxInflight` (the in-flight permit is returned once the stream starts); excess requests get `503` + `Retry-After`. Omit or `0` uses the default | Restart; or `-Drover.gateway.server.maxSseConnections` |
| `rover.gateway.server.maxStreamsPerIp` | `256` | Maximum concurrent SSE + WebSocket connections per client IP (like Nginx `limit_conn $binary_remote_addr`), so one misbehaving client or a reconnect loop cannot take every global slot. Excess gets `429` with a jittered `Retry-After`. NAT / corporate egress puts many users behind one IP, so assess before lowering. Omit or `0` uses the default | Restart; or `-Drover.gateway.server.maxStreamsPerIp` |
| `rover.gateway.server.streamConnectRatePerSecond` | `0` (unlimited) | Global token-bucket limit on SSE / WebSocket connection setup per second, to absorb reconnect storms after a Gateway restart or backend blip. Excess gets `429` with a jittered `Retry-After`. Requests with `Accept: text/event-stream` and every WebSocket handshake are rejected before touching the upstream, so a storm is not amplified onto the backend | Restart; or `-Drover.gateway.server.streamConnectRatePerSecond` |
| `rover.gateway.server.streamConnectBurst` | 2 × rate | Burst capacity of the connection-setup bucket. Omit or `0` uses the default | Restart; or `-Drover.gateway.server.streamConnectBurst` |
| `rover.gateway.server.trustedProxies` | empty | Trusted proxy IPs / CIDRs. **`X-Forwarded-For` is honoured only when the direct peer is in this list**; the Gateway walks the header right to left, skips trusted proxies, and uses the first untrusted address as the client IP. Empty means only the direct peer address is used and XFF is never trusted (spoofing has no effect). Required when an SLB / CDN sits in front, otherwise all users share the balancer IP and the per-IP cap becomes a site-wide cap. Format is validated at startup | Restart; YAML list, or `-Drover.gateway.server.trustedProxies=10.0.0.0/8,192.168.1.5` |
| `rover.gateway.proxy.streamRetryAfterSeconds` | `5` | Base seconds for `Retry-After` when the Gateway itself rejects a long-lived connection (`503` global cap, `429` per-IP cap or setup rate). The actual value is random in `[base, 2×base]` so rejected clients retry at different moments. Omit or `0` uses the default | Restart; or `-Drover.gateway.proxy.streamRetryAfterSeconds` |
| `rover.gateway.proxy.webSocketMaxFramePayloadBytes` | `1048576` | Per-frame WebSocket payload limit in bytes; larger frames close the session with `1009`. Omit or `0` uses the default | Restart; or `-Drover.gateway.proxy.webSocketMaxFramePayloadBytes` |
| `rover.gateway.proxy.streamDrainJitterMillis` | `1000` | Max random delay per connection when draining long-lived connections (route removed / target removed, instance isolated, instance gone from discovery), so clients do not reconnect all at once. `0` drains immediately | System property only: `-Drover.gateway.proxy.streamDrainJitterMillis` |
| `rover.gateway.proxy.streamReconcileIntervalMillis` | `15000` | Periodically reconcile long-lived connections with service discovery and drain those whose instance has left the registry. An empty discovery result drains nothing. `0` disables | System property only: `-Drover.gateway.proxy.streamReconcileIntervalMillis` |
| `rover.gateway.discovery.type` | `STATIC` in code / `nameserver` in example | `static`, `nameserver`, or `nacos` | Restart |
| `rover.gateway.discovery.nameserver.address` | `127.0.0.1:8888` | Nameserver TCP address | Restart |
| `rover.gateway.discovery.nameserver.reconcileIntervalMs` | `30000` | Local-cache reconciliation interval | Restart |
| `rover.gateway.discovery.nameserver.token` | empty | Gateway-to-Nameserver protocol token | Restart |
| `rover.gateway.discovery.nacos.serverAddr` | `127.0.0.1:8848` | Nacos address; required when `discovery.type=nacos`. Build with `-Pnacos` or add the adapter yourself | Restart |
| `rover.gateway.discovery.nacos.namespace` | empty | Namespace ID. Leave empty for public; do not set `public` | Restart |
| `rover.gateway.discovery.nacos.username` | empty | Nacos username; leave empty when auth is off | Restart |
| `rover.gateway.discovery.nacos.password` | empty | Nacos password; leave empty when auth is off | Restart |
| `rover.gateway.discovery.nacos.timeoutMs` | `3000` | Naming request timeout in milliseconds | Restart |
| `rover.gateway.filters.enabled` | `true` | Startup filter switch | Restart; runtime key below |
| `rover.gateway.filters.pluginDir` | `plugins` | Filter/LoadBalancer JAR directory | Restart |
| `rover.gateway.filters.accessLog` | `true` | Assemble access-log filter; logs at debug | Restart |
| `rover.gateway.filters.classes` | `[]` | Explicit filter implementation FQCNs | Restart |
| `rover.gateway.rateLimit.enabled` | `false` | Per-Gateway local rate-limit switch | Restart |
| `rover.gateway.rateLimit.algorithm` | `token_bucket` | `token_bucket` or `sliding_window` | Restart |
| `rover.gateway.rateLimit.key` | `path` | `global` for one instance or `path` per request path | Restart |
| `rover.gateway.rateLimit.permitsPerSecond` | `1000` | Token-bucket refill rate | Restart |
| `rover.gateway.rateLimit.burst` | `2000` | Token-bucket capacity/burst limit | Restart |
| `rover.gateway.rateLimit.limit` | `1000` | Maximum requests in a sliding window | Restart |
| `rover.gateway.rateLimit.windowSeconds` | `1` | Sliding-window length, 1..3600 seconds | Restart |
| `rover.gateway.circuitBreaker.enabled` | `false` | Process-local circuit breaker; consecutive failures per upstream `host:port` | Restart |
| `rover.gateway.circuitBreaker.failureThreshold` | `5` | Consecutive failures before opening | Restart |
| `rover.gateway.circuitBreaker.openSeconds` | `10` | How long to stay open, 1..3600 seconds | Restart |
| `rover.gateway.circuitBreaker.recovery` | `all` | `all` = everyone may retry after the rest; `half` = one probe only | Restart |
| `rover.gateway.retry.enabled` | `false` | Retry the next instance on connect failure before the request is sent | Restart |
| `rover.gateway.rewrite.stripPrefix` | empty | Global rewrite prefix | Restart |
| `rover.gateway.cors.enabled` | `false` in code / `true` in example | CORS switch | Restart |
| `rover.gateway.cors.allowedOrigins` | `[]` | Allowed origins; use `*` only for development | Restart |
| `rover.gateway.cors.allowedMethods` | `[]` | Allowed HTTP methods | Restart |
| `rover.gateway.cors.allowedHeaders` | `[]` | Allowed headers; `*` means any | Restart |
| `rover.gateway.cors.credentials` | `false` | Allow credentials | Restart |
| `rover.gateway.cors.maxAgeSeconds` | `1800` | CORS preflight cache duration | Restart |

The local limiter keeps state inside each Gateway process and does not call Nameserver or an external store. In a multi-instance deployment each Gateway counts independently. For user-, tenant-, or globally coordinated limits, disable this switch and use a custom Filter plugin.

The process-local circuit breaker is also off by default. When enabled it counts consecutive failures per `host:port`: connect failure, timeout, and upstream 5xx increment; 2xx/4xx reset. Open instances are skipped at pick time; if none remain, Gateway returns `503` with `CIRCUIT_OPEN`. It is not a separate Filter. Gateway replicas do not share state.

Connect-fail retry is a separate switch, also off by default. When enabled, Gateway tries one other instance only if the request was never sent. Upstream 5xx, request timeout, a response already started, or a body already flushed to the first instance are not retried. Clients still retry business failures themselves. Counts are in `/_manage/metrics` `resources.retries.connect` and Prometheus `rover_gateway_retries_total{reason="connect"}`.

Use `rover.gateway.adminEnabled: false` when Rover-Admin is not deployed and YAML must be the sole configuration source. Gateway then skips its route transaction store, legacy route JSON and runtime overlay, and `/_manage/**` returns `404`. This does not affect Nameserver discovery or business proxying. Existing state files are retained and take effect again if the flag is re-enabled.

A 503 response includes `X-Rover-Reject-Reason`: `INFLIGHT_LIMIT` (in-flight gate full; default `max(64, CPU×8)`, override with YAML `server.maxInflight` or `-Drover.gateway.maxInflight`), `NO_UPSTREAM` (no usable upstream), or `CIRCUIT_OPEN` (every candidate is open). Logs print `inflight=used/max`. Counts are in `/_manage/metrics` `resources.rejects` and Prometheus `rover_gateway_rejects_total`. This work runs only on the reject path.

### Route fields

`rover.gateway.routes` is an array. Each item supports `id`, `businessPrefix`,
`targetUrl`, `targetUrls`, `targets`, `stickyHeader`, and `stripPrefix`.

A route picks one upstream kind:

- **Static** — `targetUrl` or `targetUrls`; a `targetUrls` item may use
  `http://host:port|weight`.
- **Dynamic / versioned** — `targets`, a list of `{serviceName, group, weight}`.

The two are mutually exclusive: setting both on one route is rejected. The old
flat `serviceName` / `group` fields were removed. A route may still use static
addresses while `discovery.type` is `nameserver` or `nacos`, as long as that
route uses only static addresses.

Versioned targets are validated as "one service, several groups":

- every `targets` item needs a non-empty `serviceName`;
- all targets on one route must share the same `serviceName` — a route is not a
  general multi-service aggregation, so per-version metrics and rollback keep a
  single meaning;
- `weight` is `0..10000`; `weight: 0` means "registered but receives no
  traffic", which is how a version is paused without deleting it;
- `(serviceName, group)` must not repeat;
- the total weight must be greater than 0.

`group` is the registry's general-purpose business group; a gray route merely
**reuses it as the version dimension** (`v1` / `v2` / …), which is why there is no
separate version field. The optional `stickyHeader` names the request header used
for sticky routing and must match `[A-Za-z0-9-]+`. When it is absent the client IP
is used, and when both are empty the request is routed by weight.

A 95/5 canary:

```yaml
routes:
  - id: order-api
    businessPrefix: /api/orders
    targets:
      - serviceName: order-service
        group: v1
        weight: 95
      - serviceName: order-service
        group: v2
        weight: 5
    stripPrefix: /api
```

Raising `v2` from `5` to `20` (and `v1` from `95` to `80`) keeps the same keys on
`v2`: the weight interval only extends leftward, so a user already on the canary
is not pushed back to `v1`. See
[Gateway versioned gray release](./gateway-gray-release.md) for the selection
algorithm and the management flow.

Default `outbound=netty` accepts `http://` only. Startup and hot-reload reject
`https://` so a config cannot pass and then fail on the first request. If the
upstream is really HTTPS, set `proxy.outbound` to `jdk` and restart.
Admin-saved routes and operation receipts share a transaction in `config/routes.overlay.json.state.mv.db`,
with a generation/high-water witness, and replace the YAML route list as
a whole.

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

Plugins that implement `ConfigurablePlugin` add their own hot-reloadable keys
under `gateway.plugin.<namespace>.<key>`. The actual keys, defaults, options,
and validation are declared by each plugin and appear in Admin only while that
plugin is loaded. Their values are persisted in the same overlay. This does
not make plugin JAR installation or replacement hot-reloadable.

Changing any built-in rate-limit setting rebuilds the filter chain atomically:
in-flight requests keep their original filter instance, while subsequent
requests use the new limiter. The limiter is local to each Gateway process;
it is not a distributed quota.

Toggling the circuit breaker rebuilds the filter chain so a disabled breaker
is not held on the pick path. Threshold, open window, and `recovery` mutate
the live settings object and keep existing open-state.

Except for `gateway.loadbalance.strategy`, these hot-update keys are persisted
to `config/gateway-runtime.overlay.json`. Adding or
replacing plugin JARs, or changing ports, bind addresses, tokens, discovery
type, plugin directories, or CORS requires a Gateway restart.

### Configuration precedence

With `adminEnabled: true`, startup precedence is **YAML baseline → persistent managed state**. An Admin save makes managed state win after restart; merely opening Admin does not write it. Runtime config overlays are full snapshots and may preserve older values for other keys. Inspect `config/gateway-runtime.overlay.json` for runtime settings, and `config/routes.overlay.json.state.mv.db` for routes. Legacy route JSON is only a migration input; see [receipt recovery rules](gateway-operation-receipts.zh-CN.md).

`gateway.loadbalance.strategy` is not edited from Admin and is not written to
`config/gateway-runtime.overlay.json`. Configure a custom LoadBalancer with an
SPI `name()` or implementation FQCN in `rover-gateway.yml`, then restart Gateway
so this startup decision remains owned by YAML.

## Nameserver startup configuration

| Key | Default | Description | Apply |
| --- | --- | --- | --- |
| `rover.nameserver.port` | `8888` | TCP registration/discovery/subscription port | Restart |
| `rover.nameserver.bindHost` | `0.0.0.0` | TCP bind address | Restart |
| `rover.nameserver.managePort` | `8889` | HTTP management and client API port | Restart |
| `rover.nameserver.manageBindHost` | `0.0.0.0` | HTTP bind address | Restart |
| `rover.nameserver.token` | empty | Protocol token; blank = no auth (startup WARN). Prefer non-empty or strict security | Restart |
| `rover.nameserver.adminToken` | empty | `/_manage/**` management token; same as above | Restart |
| `rover.nameserver.clientApiEnabled` | `false` | Enable `/v1/client/**` HTTP+JSON registration API | Restart |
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

These keys are persisted to `config/nameserver-runtime.overlay.json` and remain
subject to component validation and instance state.

`managePort: 0` only disables the Nameserver HTTP management listener; it does not currently ignore an existing `config/nameserver-runtime.overlay.json`. Inspect or remove the applicable overlay value when YAML must regain ownership.
