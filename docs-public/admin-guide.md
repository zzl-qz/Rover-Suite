# Rover-Admin User Guide

[Admin API](./admin-api.md) · [Documentation index](./README.md)

Rover-Admin is an optional same-origin static console. It does not store
Gateway or Nameserver business configuration. It reads management snapshots
and forwards route/runtime configuration changes to the components.

## Start

```bash
mvn -pl rover-admin spring-boot:run
```

Default URL: `http://127.0.0.1:9090/`. In production, copy
`rover-admin/src/main/resources/application.yml` to a protected external
configuration and set the Gateway/Nameserver management URLs, a non-empty
`rover.admin.admin-token`, `rover.admin.bootstrap-password` (or change the initial
password immediately after login), and `rover.admin.storage.*` if switching from
the default embedded SQLite database to MySQL or PostgreSQL.

The console uses a framed-sheet control-panel layout with grouped navigation
(Observability & Diagnostics, Traffic & Governance, AI & System). The Agent
Workbench is a three-column layout: the session list on the left (grouped by
Today / Yesterday / Earlier, with **session search**, **inline session rename**,
and **guarded session delete**), the multi-turn conversation and investigation
progress in the middle (empty-state **dynamic prompt cards** generated from live
Gateway routes and registered services), and a **tabbed Inspector** on the right
(**Inspect** for active incident context, evidence, and change cards; **Operations**
for real `storageType` (`SQLITE` / `MYSQL` / `POSTGRESQL` / `H2` / `MEMORY`),
schema version, write-stop / two-admin resume, and reconciliation; **Autonomy**
for pre-authorized policies and shadow certifications). The main input is a
single natural language box (e.g. "why does /api/demo/tt fail?"); the
collapsible "advanced context" lets you pin route / service / instance and a
time range, all optional. Later questions in the same session are treated as
follow-ups on the active incident ("why are there no instances?", "what about
yesterday?"), and a new incident opens only when the target changes. Sessions,
messages, incidents, tasks, steps, and evidence are written to the configured
record store (`rover.admin.storage.*`, defaulting to embedded SQLite WAL at
`./rover-logs/rover.db` and switchable to `mysql` / `postgresql` / `h2`;
`rover.admin.log-store-path` remains supported as the legacy embedded path
fallback) and **survive a restart**: a historical session can be reopened as-is
and a follow-up continues on its incident. A task that was still running is
marked "interrupted" with its latest safe resume point, and the steps and
evidence it had already collected stay readable. Only when no persistent storage
path or URL is configured does the agent fall back to in-memory storage
(disallowed in production mode).

Human conversations require an available model. Without one, the workbench reports the limitation rather than
inventing an answer. Alert investigations can still use the rule-based graph and retain their steps, evidence, and
limitations. To seed a model on first boot, set these environment variables:

| Variable | Value |
| --- | --- |
| `ROVER_AGENT_MODEL_CHAT` | `openai` |
| `ROVER_AGENT_API_KEY` | API key for the selected OpenAI-compatible service |
| `ROVER_AGENT_BASE_URL` | Service base URL; include `/v1` when that service requires it |
| `ROVER_AGENT_MODEL` | Model name supported by that service and tool calling |

These environment variables now act only as **first-boot seeding**: they apply
only while no model configuration file exists. Once you have saved from the
Model configuration page, the file wins and later changes to these variables do
not overwrite it. The existing startup method still works and is not deprecated,
but the Model configuration page (below) is the recommended long-term path.

Keep the key outside the repository. Sessions, investigation incidents, and evidence are persisted in the record
store; confirmed resource notes are stored by route or service. Recent Nameserver registry events remain an in-memory
snapshot. Diagnosis only reads management snapshots and never probes business paths. Conversations can also propose
version weight changes; only human approval triggers execution and read-back verification. Other write actions are
not supported.

Once a model is configured, the answer is written into the reply bubble as it is
generated (the console subscribes to deltas over SSE; a dropped connection does
not affect the investigation, and polling fills in the final text). Each question
gets exactly one answer: steps, plan, evidence, and hypotheses stay in a collapsed
process row above the bubble — expand "view investigation process" to read them.
When an investigation finishes, its conclusion is recorded as an Agent reply, and
the bubble prefers the model's interpretation (`aiAnalysis` in the task result),
falling back to the rule-based conclusion when there is none. The "investigation
started / continued" notice stays in the process row instead of taking the
answer's place.

## Agent execution limits

Every task has a shared budget. Target interpretation, model retries, investigation
planning, and the conversation's tool loop use the same counters. Configure these
values in the external Spring configuration; changes take effect after restart:

| Property | Default | Meaning |
| --- | --- | --- |
| `rover.agent.limits.max-model-calls` | `20` | Maximum model requests per task, including retries |
| `rover.agent.limits.max-output-tokens` | `4096` | Maximum output per model request; streamed reasoning is included in local accounting |
| `rover.agent.limits.max-total-tokens` | `100000` | Task budget for cumulative input and output, including repeated conversation history and tool results |
| `rover.agent.limits.task-timeout-seconds` | `300` | Total time from Worker execution start; incoming stream chunks do not extend it |
| `rover.agent.limits.max-repeated-tool-results` | `3` | Stop when the same tool and JSON arguments return the same result this many times in a row for that argument set |

Input is estimated before each request using the local tokenizer; streamed output
is accounted for while it arrives. When provider usage is available, larger
reported counts replace the estimates. Estimates vary by model and do not promise
an exact billing ceiling. Output limits are also sent to the provider.

Spring AI additionally limits conversation tool calls to **30 total / 10 per
tool**, using `spring.ai.tools.limits.*` and `on-limit-exceeded: THROW`. Model and
task budget exhaustion produce `FAILED` with a readable reason, cancel the model
response stream, and keep the evidence already saved. Late responses cannot
replace the terminal state. Cancelling a request stops local execution; a provider
may continue work already accepted, and blocking tools must cooperate with
interruption or enforce their own IO timeouts.

## First login and security hardening

The console stops on the login page. Accounts live in the `admin_user` table of
the same database used by the record store (default embedded SQLite WAL at
`./rover-logs/rover.db`, configurable to `mysql`, `postgresql` (alias `pg`), or
`h2` via `rover.admin.storage.*`). When `admin_user` is empty on first boot,
Admin seeds the default `admin` account using `rover.admin.bootstrap-password`
(`ROVER_ADMIN_BOOTSTRAP_PASSWORD`, at least 12 characters if set) or falls back
to the initial password `admin`. Existing rows are never overwritten on restart.

If the default password `admin` is still in use, the dashboard displays a
high-risk **SRE security posture banner** (`usingDefaultPassword`) with a
one-click button to open the **self-service password change modal** (also
available anytime via the "Change password" button in the sidebar footer).
Submitting the form calls `POST /api/auth/password` (12–256 characters,
rejecting `admin` or the current password), immediately rotates the Session ID,
and records an audit entry.

Other security behavior:

- Login page: `/login.html`; session cookie is `ROVERADMIN_SESSION` (`HttpOnly`, `SameSite=Strict`), session timeout is 30 minutes.
- Logout is `POST /api/logout` only (a GET logout cannot be CSRF-protected, so
  it is not supported).
- Brute-force login rate limiting (`LoginRateLimiter`): tracks failed attempts per
  `IP + normalized username` over a 5-minute sliding window (default limit: 10
  failures). Once locked, `POST /login` redirects `302` to `/login.html?locked=1`
  until the window expires.
- Security response headers & open-redirect protection: Admin sends
  `X-Frame-Options: DENY`, `X-Content-Type-Options: nosniff`,
  `Referrer-Policy: no-referrer`, and `Content-Security-Policy`
  (`frame-ancestors 'none'`, `default-src 'self'`, etc.), and blocks protocol-relative
  (`//`) and backslash (`\`) bypasses on the post-login `redirect` parameter.

Windows has no POSIX file permissions, so you can harden the model
configuration file by removing inherited permissions and granting only the
current user:

```
icacls "<file>" /inheritance:r /grant:r "%USERNAME%:F"
```

## Agent HTTP API

All Agent endpoints require sign-in, and write requests (`POST` / `PATCH` / `DELETE`) require a CSRF token. The main endpoints are:

| Method | Path | Purpose |
| --- | --- | --- |
| POST | `/api/agent/sessions` | Create a conversation |
| PATCH | `/api/agent/sessions/{sessionId}` | Rename a session owned by the current user (1–60 chars) |
| DELETE | `/api/agent/sessions/{sessionId}` | Delete a session owned by the current user (guarded when tasks/actions are active) |
| POST | `/api/agent/sessions/{sessionId}/messages` | Submit a question or follow-up; returns a task handle with 202 |
| GET | `/api/agent/sessions/{sessionId}/workspace` | Read the conversation, incident, and recent task |
| GET | `/api/agent/tasks/{taskId}` | Read task steps, evidence, and conclusion |
| GET | `/api/agent/tasks/{taskId}/events` | Subscribe to task events over SSE |
| POST | `/api/agent/tasks/{taskId}/cancel` | Cooperatively cancel a running task |
| POST | `/api/agent/events/ingest` | Start a rule/model investigation from an alert |

The alert body is `{"path":"/api","alertKey":"orders-5xx","state":"FIRING","message":"5xx alert"}` and must include an `Idempotency-Key` header reused on delivery retries; optional `fromMillis` and `toMillis` must be supplied
 together. Duplicate deliveries return the original acceptance result; `RESOLVED` closes the alert generation without opening another investigation. Alert sessions are independent of human conversations. Cancellation returns 404 for inaccessible tasks,
 409 for tasks that cannot be cancelled, and 200 once local cancellation is requested.

Human-approved changes use `/api/agent/actions`. See the [Admin API](./admin-api.md) for request fields, approval,
rejection, rollback, result confirmation, ownership checks, and error semantics.

## Model configuration

Open "Model configuration" in the sidebar. DeepSeek and Zhipu use server-provided URL and main/fast model mappings;
enter the key and timeout. Select "Custom / local" to enter your own base URL, main model, and optional fast model.

The four buttons:

- **Save and apply**: saves the configuration and swaps in the new client
  immediately; **no Admin restart is needed**.
- **Test connection (no save)**: probes connectivity with the current form
  values; nothing is written and the active configuration is untouched, with a
  fixed 8-second timeout.
- **Verify active configuration**: runs the connectivity test again against the
  configuration currently in effect.
- **Clear stored key**: removes the stored API key.

Key handling: leaving the API Key field empty keeps the stored key; it is
cleared only by **Clear stored key** or by sending `clearApiKey:true` when
saving.

**Proving it took effect without a restart**: after saving, the "effective
version #N" and "effective time" on the **Effective status** card change; you
can also call `POST /api/model/verify` and read `buildId` to confirm that the
configuration in effect is the one you just saved. If building the client
fails, the previous working client is kept and the reason is reported in
`lastError`.

Storage and backup:

- The model configuration file (`ROVER_ADMIN_MODEL_CONFIG_FILE`, default
  `config/admin-model.properties` under the working directory) holds the non-secret fields;
  its `api-key-enc` field is AES-256-GCM ciphertext. It sits in the same `config/` directory as the
  Gateway / Nameserver local runtime configs, so it is maintained and backed up with the project;
  the whole `config/` directory is gitignored and an empty config is created on startup when missing.
- The master key file (`ROVER_ADMIN_MASTER_KEY_FILE`, default `master.key` next
  to the configuration file) is generated automatically on first encryption.
- Back up the key and the master key file **separately**: keeping them together
  is the same as not encrypting.
- Windows has no POSIX file permissions, so confidentiality comes from AES-GCM
  encryption rather than file mode. Hardening with
  `icacls "<file>" /inheritance:r /grant:r "%USERNAME%:F"` is recommended
  (startup logs print two hardening commands).

| Variable | Default | Meaning |
| --- | --- | --- |
| `ROVER_ADMIN_MODEL_CONFIG_FILE` | `config/admin-model.properties` under the working directory | Model configuration file path |
| `ROVER_ADMIN_MASTER_KEY` | empty | A base64 value that decodes to 32 bytes is used directly as the AES key; otherwise it is treated as a passphrase and derived with PBKDF2-HMAC-SHA256 (65536 rounds) |
| `ROVER_ADMIN_MASTER_KEY_FILE` | `master.key` next to the configuration file | Master key file; a 32-byte random key is written on first encryption |

Built-in vendor mappings (the values returned by the server are authoritative):

| Vendor | Base URL | Main model | Fast model |
| --- | --- | --- | --- |
| DeepSeek | `https://api.deepseek.com` | `deepseek-chat` | Not separately configured; uses the main model |
| Zhipu GLM | `https://open.bigmodel.cn/api/paas/v4` | `glm-4.6` | `glm-4-flash` |
| Custom / local | User-supplied | User-supplied | Optional; falls back to the main model |

The fast model handles target interpretation and investigation planning; the main model handles conversation and
explanation. Custom mode also supports local Ollama / vLLM without authentication. Thinking-capable Zhipu and DeepSeek
models use a client that parses `reasoning_content`; the workbench displays "deep thinking" when reasoning deltas are
available. Vendor presets ignore manually supplied model names; use custom mode for another model.

The page also shows three status cards: effective status, connection test and
effect verification.

## Pages

| Page | Purpose |
| --- | --- |
| Dashboard | Live QPS, latency, status codes, in-flight requests, JVM/registry overview, SRE security posture banner, live pause/resume toggle, and quick navigation strip |
| Metric diagnostics | Full Gateway snapshot plus route, version and upstream instance observations |
| Request tracing | Sampled Gateway request timelines with search/filter |
| Recent events | Registration, removal, health and push events with type/service filters |
| Routes | Radix Tree route management, gray-release weights, route-plugin drawer, instance isolations, and keyword search |
| Plugin center (`plugins`) | Registered route-plugin catalog ordered by execution priority, source filter (`BUILTIN`/`SPI`/`CUSTOM`), mounted route jumps, and reusable `pluginConfigs` templates |
| Instances | Registered Nameserver instances, search & unhealthy-only filter, and multi-language HTTP SDK onboarding guide (`curl` / Python / Node.js / Go) |
| Agent Workbench | Multi-turn conversations, session search/rename/delete, dynamic empty-state prompts, tabbed Inspector (Inspect / Operations / Autonomy) with real `storageType`, and human-approved changes |
| Configuration | Runtime Gateway/Nameserver settings with hot-reload indicators |
| Model configuration | Vendor/key or custom model configuration, applied without restart |

## Screenshots and quick orientation

These screenshots were captured from real local Nameserver, Gateway, Admin, and demo backend processes. Metrics and
traces come from actual HTTP test requests, including normal, slow, and error responses. This is simulated traffic,
not production traffic. The Agent and model pages show the real state with no external model configured.

### Dashboard

![Admin dashboard overview](images/admin/01-dashboard-overview.jpg)

The dashboard separates **instant** values (the previous full second), **near
window** values (the selected 1m/5m window), and **cumulative/process** values
(JVM, CPU, threads, GC and uptime). The QPS axis follows the observed peak; it
is not a Gateway capacity limit. The top bar provides a **live pause / resume**
toggle (`暂停` / `继续`) to freeze charts while inspecting spikes, and an **SRE
security posture banner** surfaces actionable checks (default weak password with
one-click password change modal, production write-stop state, missing
Gateway/Nameserver `adminToken`, Nameserver Client API without protocol token,
and unhealthy registered instances).

![Admin process and environment](images/admin/02-dashboard-process.jpg)

Use the process section when latency rises without an obvious error-rate
increase. Check heap, old generation, CPU, threads and GC, then confirm the
Gateway port, discovery mode, load-balancer strategy and Nameserver settings.

### Request tracing

![Request tracing list](images/admin/03-traces-list.jpg)

Tracing contains only sampled requests. Filter by `traceId`, path or slow
requests. Higher sampling improves visibility but increases Gateway recording
and memory overhead.

![Request tracing phases](images/admin/04-traces-detail.jpg)

Expand a row to inspect decode, filters, route matching, discovery,
load-balancing, upstream processing and response writing. Start with the phase
that owns the largest share of total time.

### Routes

![Route list](images/admin/05-routes-list.jpg)

The route list supports keyword search (by route ID, prefix, host, HTTP method,
target service/group, static URL, template ID, or mounted plugin) and displays
`businessPrefix` with Radix metadata badges (`P<priority>`, HTTP methods, host
patterns), versioned or static targets, `stripPrefix`, and bound plugin
templates / mounted plugins. Saving applies the update to Gateway and persists
it. Check for overlapping prefixes before changing a route.

![Route editor](images/admin/06-route-editor.jpg)

The route editor drawer exposes Radix Tree multi-dimensional matching fields:
`businessPrefix` (supporting `:param` and `*wildcard` path patterns), `hosts`
(comma-separated domains including wildcards such as `*.svc.local`), `methods`
(HTTP method toggles, blank matches all), and `priority` (explicit integer
priority; higher wins, default `0`). Existing route-level `conditions`,
`requestTimeoutMillis`, `streamIdleTimeoutSeconds`, `pluginConfigId`, and
`plugins` fields are preserved when saving through the editor.

In dynamic discovery, pick registry or static address first. Registry routes use
a `targets` list of `{serviceName, group, weight}` — here the registry's `group`
(a general-purpose business group) is reused as the gray dimension and
`weight: 0` pauses a version without deleting it; all targets on one route must
share the same `serviceName`. Static routes use `targetUrl` or `targetUrls`. Do
not keep both kinds on one route. `stickyHeader` optionally names the header used
for sticky version selection (default: the client IP). `stripPrefix` is removed
before the request reaches the upstream; set it per route instead of relying on
global `rewrite.stripPrefix`.

Before saving, the editor previews the per-route diff (`ADDED` / `REMOVED` /
`MODIFIED`). Every save sends the `revision` it last read; if someone else changed
the routes first, Gateway returns `409`, the page refreshes to the latest
revision and asks you to save again instead of silently overwriting.

Click **Orchestrate plugins** (`编排插件`) on any route row to open the dedicated
**Route Plugins drawer** (`PUT /api/routes/plugins`):

- Bind an optional reusable template (`pluginConfigId`) and preview which
  template plugins are inherited or overridden inline;
- Add plugins from the **12 built-in presets** (`mock-response`, `ip-restriction`,
  `waf`, `cors`, `fault-injection`, `key-auth`, `jwt-auth`, `ext-plugin-pre-req`,
  `rate-limit`, `header-rewrite`, `response-rewrite`, `traffic-mirror`) or enter
  a custom SPI plugin name;
- Toggle `_disabled` to pause a plugin without deleting its configuration,
  override `_priority`, and format/validate JSON syntax on the client before
  submitting;
- On `409` revision conflict, the console automatically refreshes routes and
  plugin catalogs so you do not overwrite concurrent edits; on network timeout
  it reconciles via the same `operationId`.

### Plugin center

Open **Plugin center** (`插件中心`) in the sidebar to inspect all registered
Gateway route plugins (`GET /api/plugins`) and manage reusable plugin templates
(`GET/PUT /api/plugin-configs`).

- **Registered plugin catalog**: displays a priority execution pipeline strip
  (smaller priority runs earlier), keyword search, source filter chips (`ALL`,
  `BUILTIN`, `SPI`, `CUSTOM`), and mounted route counts with one-click jumps to
  the corresponding route row.
- **Reusable plugin templates (`pluginConfigs`)**: create, edit, and hot-reload
  shared plugin bundles (for example, a common `cors` + `rate-limit` + `jwt-auth`
  policy) using the same 12 presets, `_disabled` / `_priority` controls, and
  client-side JSON validation. Updating a template immediately takes effect on
  all routes referencing that `pluginConfigId`. See [Route Plugins Guide (Chinese)](./ROUTE_PLUGINS.zh-CN.md).

### Metric diagnostics and version metrics

![Global metrics diagnostics](images/admin/11-metrics-global.jpg)

![Route version and upstream instance diagnostics](images/admin/12-metrics-route.jpg)

Open **指标诊断** in the sidebar, or use the diagnosis button on the dashboard or a route row.
The global snapshot shows sampled P95/P99, all observed routes/upstreams, and cumulative rejects
and connection retries. It uses the Gateway-configured `windowSeconds`; the route detail has its
own 1m/5m selector. Global latency is end-to-end, while instance latency measures the upstream round trip.
Both reads refresh every 10 seconds only while this page is visible. A failed refresh preserves the
last successful snapshot and its timestamp with a warning. Disabled collection, absent samples and
read failures have separate states; missing values and latency without requests display `—`.

Route details are available through the same-origin `/api/metrics/routes` API. The picker includes
configured routes without traffic as well as historical observed routes. Routes without an ID cannot
be diagnosed independently. The dashboard's expanded upstream hit counts are cumulative since startup;
use this detail view for window counts. Empty instance rows can mean no traffic or an unknown route,
and do not prove that instances are healthy. P99 currently exists only at the global level.

For a versioned route, `GET /_manage/metrics/routes?routeId=..&range=60|300`
returns the declared `targets`, a per-version `byVersion` rollup, and a
`versionCheck` comparison of declared vs observed versions. These metrics reuse
the "route × instance" dimension (each forwarded instance carries its `group`),
so they add no second store and keep the 5-minute sliding window.

Read the time semantics carefully — they are mixed on purpose.
`windowRequests`, `status5xx`, `connectFail`, `timeout`, `avgMillis`, `p95Millis`,
`sampleSize`, `sufficient`, and `errorRate` are window values, but
`noUpstreamRejects` / `circuitOpenRejects` are the route's **cumulative** reject
counters. So `capacityProblem` ("this version hit a no-instance or
all-circuit-open 503 at some point since startup") is a conservative hint, not
proof that the current window is broken. A version with fewer than
`sampleThreshold` (`5`) window samples is not enough to judge (`sufficient=false`),
and `p95Millis` is the maximum of the version's instance p95 values (a
conservative upper bound), not the version's true p95.

### Instances

![Instances](images/admin/07-instances.jpg)

Check service name, instance address, group, health, ephemeral status, weight,
last heartbeat and idle time. Filter instances by keyword (service, instance ID,
`host:port`, group) or toggle the **unhealthy-only** filter, and click an
instance address to copy `host:port`. Expand the **multi-language SDK onboarding
guide** on this page to copy ready-to-run registration, heartbeat, and discovery
snippets for `curl`, Python, Node.js, and Go pre-filled with the current
Nameserver manage port and authentication header setup. When Gateway cannot find
a service, verify this page before debugging the route.

### Recent events

![Recent events](images/admin/08-events.jpg)

The ring buffer retains up to 200 recent events. The filter always contains
registration, unregistration, expiration eviction, unhealthy marking and
change push. High-frequency heartbeats and queries remain counters rather than
individual events so they do not hide lifecycle changes.

### Configuration

![Configuration overview](images/admin/09-configs-overview.jpg)

Green “hot reload” badges identify settings that can be applied immediately.
Save controls appear only after a value changes. Gateway also exposes the
default-off local rate limiter: choose token bucket or sliding window, a quota
key, and thresholds. It counts per Gateway instance and is not a replacement
for a business limit shared across instances. The same page also has a
default-off process-local circuit breaker: failure threshold, rest window, and
`recovery` (`all` after the rest, or `half` for one probe). It counts per
upstream `host:port` and is not shared across Gateway replicas.
`gateway.retry.enabled` retries one other instance when connect failed and the
request was never sent.

Plugins that explicitly implement `ConfigurablePlugin` are shown with the
Gateway settings. Their fields use the same save and rollback flow as built-in
settings; only mounted plugins that declare properties appear. If no plugin
setting appears, the plugin may still be mounted.

![Configuration details](images/admin/10-configs-detail.jpg)

`gateway.loadbalance.strategy` is a startup/plugin-mounting setting and is not
edited from Admin. Configure a built-in strategy, SPI `name()`, or implementation
FQCN in `rover-gateway.yml`, then restart Gateway. `gateway.trace.sampleRate`
accepts a decimal from 0 to 1; `0` records only slow requests and `1` records
all requests. Window values use seconds, while most timeouts and health settings
use milliseconds.

### Agent Workbench and model configuration

![Agent Workbench](images/admin/13-agent-workbench.jpg)

The workbench retains conversation and investigation context across restarts,
provides session search plus inline rename (`PATCH /api/agent/sessions/{sessionId}`)
and guarded delete (`DELETE /api/agent/sessions/{sessionId}`), generates dynamic
empty-state prompt suggestions from live Gateway routes and registered services,
and organizes the right-hand Inspector into tabs (**Inspect** / **Operations** /
**Autonomy**) with the Operations tab reporting the live `storageType`
(`SQLITE` / `MYSQL` / `POSTGRESQL` / `H2` / `MEMORY`). It reports clearly when
no model is available; with a model, it can query real management snapshots and
file pending version-weight changes. Approval, rejection, rollback, and
result-confirmation boundaries are documented in the [Admin API](./admin-api.md).

![Model configuration](images/admin/14-model-config.jpg)

Vendor mappings come from the server; custom mode accepts a local or other compatible model. The screenshot shows
an unsaved vendor selection in an isolated demo configuration; no external model or key is configured.

## Lightweight usage

- Live data is polled while the dashboard is visible; background tabs and other
  pages avoid the high-frequency live request.
- Admin talks to component management APIs, not business services.
- Restrict port `9090` to the operations network; do not expose Admin publicly.
