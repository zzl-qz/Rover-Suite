# Rover-Admin API

Admin API is same-origin with the console at `http://127.0.0.1:9090` and all paths use the `/api`
prefix. Admin calls the Gateway and Nameserver manage APIs without owning their business configuration. Its record
store persists sign-in accounts, telemetry & diagnostic log history, audit entries, and Admin HA distributed leader
leases (`rover_cluster_leases`). By default it uses embedded SQLite in WAL mode (`./rover-logs/rover.db`,
`rover.admin.storage.type=sqlite`), and can switch to `mysql`, `postgresql` (alias `pg`), or legacy `h2` via
`rover.admin.storage.{type,path,url,username,password,max-pool-size}` (`rover.admin.log-store-path` remains supported
as the embedded path fallback when `storage.path` and `storage.url` are blank).

Console pages and `/api/*` require sign-in: pages redirect to `/login.html` and API calls return
`401`. Accounts live in the `admin_user` table of the record store. When the table is empty, Admin seeds the
default `admin` account using `rover.admin.bootstrap-password` (at least 12 characters if configured) or the initial
fallback password `admin`, which operators can change immediately via `POST /api/auth/password`.

`rover.admin.admin-token` is unrelated to console sign-in: it is only sent as `X-Rover-Admin-Token`
when Admin calls Gateway and Nameserver. In production, enable sign-in as well and keep port 9090
restricted by bind address, firewall, reverse proxy, or VPN.

## Endpoint catalogue

| Method | Path | Description |
| --- | --- | --- |
| GET | `/api/overview` | Gateway/Nameserver status, discovery mode, metric self-consistency checks |
| GET | `/api/live?range=60\|300` | Lightweight live snapshot polled by the dashboard |
| GET | `/api/metrics` | Full Gateway snapshot, including global P99, routes, upstreams and cumulative rejects/retries; uses the Gateway-configured `windowSeconds` |
| GET | `/api/metrics/routes?routeId=..&range=60\|300` | Route × instance observations, declared targets, per-version rollup and declared/observed version comparison |
| GET | `/api/routes` | Gateway route list and current `revision` |
| POST | `/api/routes/preview` | Validate and preview a full candidate table, body `{"routes":[...]}`, without applying it |
| POST | `/api/routes/targets/weight` | Change one target weight: `routeId`, `serviceName`, `group`, `weight`, `revision`, optional `operationId` |
| POST | `/api/routes/rollback` | Apply a retained snapshot as a new revision: `toRevision`, current `revision`, optional `operationId` |
| POST | `/api/routes` | Create or update a route; body is the route object (supports Radix Tree `hosts`/`methods`/`priority`/`conditions` and timeout fields) |
| DELETE | `/api/routes?businessPrefix=/api/demo&revision=0` | Delete a route by business prefix |
| GET | `/api/routes/operations/{operationId}` | Route write-operation record: after a write times out, reuse the same `operationId` to confirm whether it was applied (`APPLIED` / `CONFLICT` / `REJECTED` / `FAILED` / `UNKNOWN`) |
| GET | `/api/routes/instances/isolations` | List persistent Gateway route-instance isolations (expired items appear as pending manual review) |
| POST | `/api/routes/instances/isolations` | Isolate or manually restore a route instance (`MANAGE_SYSTEM` + write permit required) |
| GET | `/api/plugins` | Registered Gateway route-plugin catalog (18 built-in plugins), reusable templates, and per-route mount summary |
| PUT / POST | `/api/routes/plugins` | Atomically hot-update a route's `pluginConfigId` and `plugins` orchestration (`revision` + optional `operationId`; `POST` is a compatible alias of `PUT`) |
| GET | `/api/plugin-configs` | Read reusable named plugin templates (`pluginConfigs`) |
| PUT | `/api/plugin-configs` | Atomically hot-update reusable named plugin templates (`pluginConfigs`) |
| GET | `/api/instances` | Nameserver registered instances |
| GET | `/api/nameserver/metrics` | Nameserver metric snapshot |
| GET | `/api/events` | Recent Nameserver events |
| GET | `/api/logs?target=&from=&to=&type=&limit=200` | Query persisted record-store history by target, time range (epoch millis), and record types (`limit` default 200, max 5000) |
| GET | `/api/traces?traceId=&path=&slow=` | Gateway request traces and filters |
| GET | `/api/configs` | Gateway/Nameserver configuration metadata |
| POST | `/api/configs` | Update one configuration entry |
| GET | `/api/cluster/lease?leaseName=` | Read-only Admin HA distributed leader lease status (`nodeId`, `leader`, `ownerId`, `fencingToken`, `expiresAtMillis`, `expired`) |
| GET | `/api/auth/status` | Sign-in state, permissions, `writesStopped`, `usingDefaultPassword`, session timeout, and CSRF token; public |
| POST | `/api/auth/password` | Self-service password change for the signed-in user: body `{"currentPassword":"...","newPassword":"..."}` (12–256 chars); immediately rotates Session ID |
| POST | `/login` | Form sign-in (`username`, `password`, `_csrf`); on success 302 to validated `redirect` or `/`, on failure 302 to `/login.html?error=1`, on brute-force lockout 302 to `/login.html?locked=1` |
| POST | `/api/logout` | Sign out; returns 200. POST only |

## Request examples

These examples assume sign-in using the authentication section below: `$jar` is the cookie file and `$token` is a fresh post-login CSRF token.

Read a one-minute dashboard window:

```bash
curl -b "$jar" "http://127.0.0.1:9090/api/live?range=60"
```

Create or update a route:

```bash
revision=$(curl -s -b "$jar" http://127.0.0.1:9090/api/routes | sed -E 's/.*"revision":([0-9]+).*/\1/')
operationId="manual-$(date +%s)-$RANDOM-$RANDOM"
curl -X POST "http://127.0.0.1:9090/api/routes" \
  -b "$jar" -H "X-XSRF-TOKEN: $token" -H "Content-Type: application/json" \
  -d "{\"revision\":$revision,\"operationId\":\"$operationId\",\"id\":\"demo-api\",\"businessPrefix\":\"/api\",\"targets\":[{\"serviceName\":\"demo-service\",\"weight\":100}],\"stripPrefix\":\"\"}"
```

Update a configuration entry:

```bash
curl -X POST "http://127.0.0.1:9090/api/configs" \
  -b "$jar" -H "X-XSRF-TOKEN: $token" -H "Content-Type: application/json" \
  -d '{"component":"gateway","key":"gateway.trace.sampleRate","value":"1"}'
```

Query Admin HA leader lease status:

```bash
curl -b "$jar" "http://127.0.0.1:9090/api/cluster/lease"
```

Create/update, target-weight, and rollback requests must carry the revision read from Gateway. Use a new operationId
for a new write and query that same ID after a timeout; Admin generates one when it is omitted. Delete requires the
prefix and revision, with an operationId generated by Admin.

Route bodies must match the Gateway route model. For configuration updates `component` is either
`gateway` or `nameserver`, and `key`/`value` are validated again by the downstream component.
`gateway.loadbalance.strategy` belongs to startup/plugin wiring and is not changed through the Admin API.

## Cluster HA lease API

`GET /api/cluster/lease` exposes the read-only leadership state maintained by `JdbcDistributedLeaseManager`
in the shared `rover_cluster_leases` table (`rover.cluster.lease.*`). It reuses the standard `/api/*` sign-in
session and `READ` RBAC permission.

| Field | Description |
| --- | --- |
| `leaseName` | Queried lease name (defaults to `rover.cluster.lease.default-lease-name`, `rover-admin-leader`) |
| `nodeId` | Current Admin replica identifier |
| `leader` | Whether this Admin replica currently holds the valid lease |
| `ownerId` | Current lease owner node ID (empty if unowned) |
| `fencingToken` | Monotonically increasing epoch token (`0` if unowned) used to prevent split-brain writes |
| `expiresAtMillis` | Lease expiration timestamp in epoch milliseconds |
| `updatedAtMillis` | Last heartbeat renewal timestamp in epoch milliseconds |
| `expired` | Whether the lease is expired at `observedAtMillis` |
| `observedAtMillis` | Server observation timestamp in epoch milliseconds |

## Authentication, session, and CSRF

- Public paths: `/login.html`, `POST /login`, `/api/auth/status`, static assets `/css/**`,
  `/js/**`, `/vendor/**`, `/images/**`, `/favicon.svg`, `/favicon.ico`, `/error`, and Actuator
  liveness/metrics endpoints `/actuator/health`, `/actuator/health/**`, `/actuator/prometheus`
  (other Actuator endpoints require sign-in).
- When not signed in: `/api/*` returns `401` with `{"code":401,"message":"请先登录控制台"}`, while page
  requests are redirected to `/login.html`.
- `GET /api/auth/status` returns `authEnabled`, `authenticated`, `username`, `permissions`,
  `writesStopped`, `usingDefaultPassword`, `csrfToken`, `csrfHeaderName`, `csrfParameterName`,
  and `sessionTimeoutSeconds`.
- Write requests (`POST` / `PUT` / `PATCH` / `DELETE`) must send the CSRF header `X-XSRF-TOKEN`, whose value comes from the
  `XSRF-TOKEN` cookie (`GET /api/auth/status` seeds that cookie and also returns a `csrfToken` field).
  A missing or mismatched token returns `403`.
- Spring Security **rotates** the CSRF token after a successful sign-in, so callers should read the token
  from the cookie for every write request instead of caching it.
- Live RBAC enforcement: `GET` / `HEAD` / `OPTIONS` and `POST /api/auth/password` require `READ`; other write
  requests (`POST` / `PUT` / `PATCH` / `DELETE`) require `MANAGE_SYSTEM`. During graceful shutdown, Admin sets
  `writesStopped` and rejects non-read API writes with `403`.
- Initial credentials and self-service password change: when `admin_user` is empty, Admin seeds `admin` with
  `rover.admin.bootstrap-password` (`ROVER_ADMIN_BOOTSTRAP_PASSWORD`, at least 12 characters if set) or falls
  back to `admin` (in which case `/api/auth/status` reports `usingDefaultPassword: true`). Any signed-in user
  can change their own password via `POST /api/auth/password` with `{"currentPassword":"...","newPassword":"..."}`
  (12–256 characters, cannot be `admin` or identical to the current password); on success Admin immediately rotates
  the Session ID and writes a `PASSWORD_CHANGED` audit entry.
- Brute-force login rate limiting (`LoginRateLimiter`): tracks failed sign-ins per `IP + normalized username`
  within a sliding window (default: 10 failures within 5 minutes). Normal failed sign-ins redirect `302` to
  `/login.html?error=1`; once locked, `POST /login` redirects `302` to `/login.html?locked=1` until the window
  expires.
- Security response headers and open-redirect hardening: responses include `X-Frame-Options: DENY`,
  `X-Content-Type-Options: nosniff`, `Referrer-Policy: no-referrer`, and `Content-Security-Policy`
  (`default-src 'self'`, `frame-ancestors 'none'`, `base-uri 'self'`, `form-action 'self'`). Post-login
  `redirect` accepts only single-slash same-origin paths and rejects `//`, backslashes (`\`, blocking WHATWG
  URL `/\evil.com` bypasses), and control characters.
- The session cookie is `ROVERADMIN_SESSION` (HttpOnly, SameSite=Strict) and its timeout comes from
  `server.servlet.session.timeout` (30 minutes by default; use `sessionTimeoutSeconds` from
  `GET /api/auth/status` as the authoritative value). A successful sign-in changes the session id.
- Sign-out is `POST /api/logout` only: a GET sign-out cannot be CSRF protected, so a malicious page
  could use the browser to kick the operator offline.

Scripted calls with a signed-in session:

```bash
jar=$(mktemp)
token=$(curl -s -c "$jar" http://127.0.0.1:9090/api/auth/status | sed -E 's/.*"csrfToken"[[:space:]]*:[[:space:]]*"([^"]*)".*/\1/')
curl -s -b "$jar" -c "$jar" -o /dev/null -w '%{http_code}\n' \
  -d "username=admin&password=<your-password>&_csrf=$token" http://127.0.0.1:9090/login
# The token is rotated after sign-in; read it again before writing
token=$(curl -s -b "$jar" -c "$jar" http://127.0.0.1:9090/api/auth/status | sed -E 's/.*"csrfToken"[[:space:]]*:[[:space:]]*"([^"]*)".*/\1/')
curl -s -b "$jar" http://127.0.0.1:9090/api/cluster/lease
```

## Responses and errors

- Successful responses are JSON. A configuration update returns at least `component`, `key`, and
  `message`, and some entries include `payload`.
- Unauthenticated `/api/*` calls return `401` with `{"code":401,"message":"请先登录控制台"}`; a write
  request without the CSRF header or lacking required RBAC permission returns `403`; `POST /login`
  redirects `302` to `/login.html?locked=1` once the brute-force failure limit is hit.
- When a downstream component answers with a client error, Admin passes the status code and the original
  message through unchanged (for example a route revision conflict stays `409` with its own text). Only
  when no downstream response is obtained at all (connection failure or timeout) does Admin return
  `502` with a generic message, and it logs a WARN.
- When an older component lacks metric endpoints, aggregation endpoints return structured JSON with an
  `error` field instead of breaking the whole dashboard.
- Never write `X-Rover-Admin-Token`, protocol tokens, cookies, or full request bodies to logs.

## Lightweight usage notes

- `/api/live` polls roughly once per second only while the dashboard is visible; background tabs and
  other pages do not keep polling this endpoint.
- `/api/metrics` and `/api/metrics/routes` refresh about every 10 seconds while diagnostics is visible; the global window follows Gateway configuration and the route window accepts 60/300 seconds.
- `/api/overview` suits low-frequency liveness checks; do not use it as a high-frequency collector.
- `/api/traces` volume is bounded by the Gateway sample rate and ring buffer; for slow-request
  investigations prefer `slow=1` rather than leaving full sampling on.
- Refresh lists only after a write succeeds, to avoid submitting the same route or configuration twice.

The Admin API is a same-version control-plane surface. Clients should depend only on the paths,
parameters, and fields listed here, not on undocumented internal aggregation fields; upgrade Gateway,
Nameserver, and Admin together.
