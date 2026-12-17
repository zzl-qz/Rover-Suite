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

The console uses a framed-sheet control-panel layout focused purely on Gateway and
Nameserver operations, with grouped navigation (Observability & Diagnostics,
Traffic & Governance, System & Configuration). Sign-in accounts, telemetry &
diagnostic log history (`/api/logs`), audit entries, and multi-replica HA leader
leases (`rover_cluster_leases`, `/api/cluster/lease`) are stored in the configured
record store (`rover.admin.storage.*`, defaulting to embedded SQLite WAL at
`./rover-logs/rover.db` and switchable to `mysql`, `postgresql`, or legacy `h2`;
`rover.admin.log-store-path` remains supported as the legacy embedded path
fallback).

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

## Cluster HA leader lease

When running multiple Admin replicas against a shared MySQL or PostgreSQL database
(`rover.admin.storage.type=mysql|postgresql`), `JdbcDistributedLeaseManager`
coordinates active/standby leadership via the `rover_cluster_leases` table
(`rover.cluster.lease.*`, default lease name `rover-admin-leader`, TTL 15 s,
renew interval 5 s). Query `GET /api/cluster/lease` (or check the [Admin API](./admin-api.md#cluster-ha-lease-api))
to inspect `nodeId`, `leader`, `ownerId`, monotonic anti-split-brain `fencingToken`,
and lease expiry timestamps.

## Pages

| Page | Purpose |
| --- | --- |
| Dashboard | Live QPS, latency, status codes, in-flight requests, JVM/registry overview, SRE security posture banner, live pause/resume toggle, and quick navigation strip |
| Metric diagnostics | Full Gateway snapshot plus route, version and upstream instance observations |
| Request tracing | Sampled Gateway request timelines with search/filter |
| Recent events | Registration, removal, health and push events with type/service filters |
| Routes | Radix Tree route management, gray-release weights, route-plugin drawer, instance isolations, and keyword search |
| Plugin center (`plugins`) | Registered route-plugin catalog (18 built-in plugins) ordered by execution priority, source filter (`BUILTIN`/`SPI`/`CUSTOM`), mounted route jumps, and reusable `pluginConfigs` templates |
| Instances | Registered Nameserver instances, search & unhealthy-only filter, and multi-language HTTP SDK onboarding guide (`curl` / Python / Node.js / Go) |
| Configuration | Runtime Gateway/Nameserver settings with hot-reload indicators |

## Screenshots and quick orientation

These screenshots were captured from real local Nameserver, Gateway, Admin, and demo backend processes. Metrics and
traces come from actual HTTP test requests, including normal, slow, and error responses. This is simulated traffic,
not production traffic.

### Dashboard

![Admin dashboard overview](images/admin/01-dashboard-overview.jpg)

The dashboard separates **instant** values (the previous full second), **near
window** values (the selected 1m/5m window), and **cumulative/process** values
(JVM, CPU, threads, GC and uptime). The QPS axis follows the observed peak; it
is not a Gateway capacity limit. The top bar provides a **live pause / resume**
toggle (`暂停` / `继续`) to freeze charts while inspecting spikes, and an **SRE
security posture banner** surfaces actionable checks (default weak password with
one-click password change modal, missing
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
- Add plugins from the **18 built-in presets** (`access-log`, `mock-response`,
  `proxy-cache`, `ip-restriction`, `request-validation`, `waf`, `cors`,
  `circuit-breaker`, `fault-injection`, `key-auth`, `jwt-auth`,
  `ext-plugin-pre-req`, `rate-limit`, `grpc-transcode`, `header-rewrite`,
  `response-rewrite`, `response-compress`, `traffic-mirror`) or enter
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
  policy) using the same 18 presets, `_disabled` / `_priority` controls, and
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

## Lightweight usage

- Live data is polled while the dashboard is visible; background tabs and other
  pages avoid the high-frequency live request.
- Admin talks to component management APIs, not business services.
- Restrict port `9090` to the operations network; do not expose Admin publicly.
