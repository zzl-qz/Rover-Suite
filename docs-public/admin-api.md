# Rover-Admin API

Admin API is same-origin with the console at `http://127.0.0.1:9090` and all paths use the `/api`
prefix. Admin calls the Gateway and Nameserver manage APIs without owning their business configuration. Its record
store persists sign-in accounts, Agent conversations, investigation evidence, and controlled change records. By default
it uses embedded SQLite in WAL mode (`./rover-logs/rover.db`, `rover.admin.storage.type=sqlite`), and can switch to
`mysql`, `postgresql` (alias `pg`), or legacy `h2` via `rover.admin.storage.{type,path,url,username,password,max-pool-size}`
(`rover.admin.log-store-path` remains supported as the embedded path fallback when `storage.path` and `storage.url` are blank).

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
| GET | `/api/agent/routes/instances/isolations` | Agent-scoped view of persistent Gateway route-instance isolations |
| POST | `/api/agent/routes/instances/isolations` | Agent-source route-instance isolation/restore (`source=AGENT`; `MANAGE_SYSTEM` + write permit required) |
| GET | `/api/plugins` | Registered Gateway route-plugin catalog, reusable templates, and per-route mount summary |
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
| GET | `/api/agent/sessions` | Sessions owned by the current user |
| POST | `/api/agent/sessions` | Create a session; body `{"title":"..."}`, title optional |
| PATCH | `/api/agent/sessions/{sessionId}` | Rename a session owned by the current user; body `{"title":"..."}` (1–60 chars; requires `INVESTIGATE` permission) |
| DELETE | `/api/agent/sessions/{sessionId}` | Delete a session owned by the current user and its workspace records (requires `INVESTIGATE` permission; `409` if tasks or actions are still active/unverified) |
| GET | `/api/agent/sessions/{sessionId}/workspace` | Workbench aggregate: session + conversation + incidents + recent tasks (`limit` default 20, max 100) |
| POST | `/api/agent/sessions/{sessionId}/messages` | Send a message (a new question or a follow-up on the active incident); `202` returns a task handle |
| GET | `/api/agent/tasks/{taskId}` | Task detail: steps, evidence, conclusion |
| GET | `/api/agent/tasks/{taskId}/events` | Task event stream (SSE): replay `SNAPSHOT`, then push structured events |
| POST | `/api/agent/tasks/{taskId}/cancel` | Cooperative cancel of a task that is still running: 404 when the task is unknown or not owned, 409 `TASK_NOT_CANCELLABLE` when it has finished, 200 once it is marked cancelled and its thread is interrupted |
| POST | `/api/agent/events/ingest` | Event ingestion: turn one alert into an automatic investigation (route + window + suspicion); `202` returns a task handle |
| GET | `/api/agent/actions/sessions/{sessionId}` | Current user's session changes, newest first |
| GET | `/api/agent/actions/{actionId}` | Latest change state |
| POST | `/api/agent/actions/{actionId}/approve` | Approve and synchronously execute a weight change with read-back verification |
| POST | `/api/agent/actions/{actionId}/reject` | Reject a pending change |
| POST | `/api/agent/actions/{actionId}/rollback` | Compensate a successful change and verify the result |
| POST | `/api/agent/actions/{actionId}/resolve` | Resolve an uncertain result using the original operationId |
| GET | `/api/auth/status` | Sign-in state, permissions, `writesStopped`, `usingDefaultPassword`, session timeout, and CSRF token; public |
| POST | `/api/auth/password` | Self-service password change for the signed-in user: body `{"currentPassword":"...","newPassword":"..."}` (12–256 chars); immediately rotates Session ID |
| POST | `/login` | Form sign-in (`username`, `password`, `_csrf`); on success 302 to validated `redirect` or `/`, on failure 302 to `/login.html?error=1`, on brute-force lockout 302 to `/login.html?locked=1` |
| POST | `/api/logout` | Sign out; returns 200. POST only |
| GET | `/api/model/config` | Current model configuration, live state, and presets |
| POST | `/api/model/config` | Save model configuration and apply it immediately (no Admin restart) |
| POST | `/api/model/test` | Connectivity test with the submitted candidate values; nothing is persisted |
| POST | `/api/model/verify` | Effect verification against the currently applied configuration |

Agent tasks are `PENDING`, `RUNNING`, `WAITING_INPUT`, `COMPLETED`, `FAILED`, `CANCELLED`, or `INTERRUPTED`.
`WAITING_INPUT` means the target could not be
determined from the question and session context: the task stops at the clarification point, which does not
count as running and does not hold the session's concurrency slot; the question to answer is in the task's
`clarification` field, and the session's next task continues once the user replies. `INTERRUPTED` means Admin
restarted while the task was executing: no thread is running it, but the collected `steps` and `evidence` are kept
and `error` names the latest safe resume point (which stage, round, call count, and step/evidence high-water).
Results contain `summary`,
`confidence`, `evidence` with source and collection time, `limitations`, and hypothesis checks
`hypotheses` (each with `id`, `statement`, `status`, `detail`, `sources`, where `status` is
`CONFIRMED`, `REJECTED`, or `UNKNOWN`), plus an optional `aiAnalysis` once a model is configured.
Diagnosis is read-only: it never changes routes or configuration. Sessions, messages, incidents, tasks,
steps, and evidence are written to the configured record store (`rover.admin.storage.*`, default embedded SQLite WAL at
`./rover-logs/rover.db`, or `mysql` / `postgresql` / `h2`; `rover.admin.log-store-path` is kept as the legacy embedded
path fallback) and remain queryable after a restart (in-memory fallback is only used when no persistent path/URL is
configured and is disallowed in production mode).
A task's `evidence` is everything this run has collected, whether or not a conclusion exists yet; the tool
returning it is what makes it a fact, and `result.evidence` is the same batch once a conclusion lands.

Besides `source`, `observedAtMillis`, and `rawReference`, every piece of evidence carries its statistics in
`metadata`: `windowSeconds` (`0` means a point-in-time snapshot), `sampleSize`, and the resource dimension
(`routeId` / `hostPort` / `component`). When the sample is too small the answer says so instead of claiming
recovery from an empty sample. The hypothesis set includes "one upstream instance of this route returned 5xx":
`CONFIRMED` (naming the instance) only when that instance has at least the threshold of 5 in-window samples and
real 5xx among them; `REJECTED` when the sample is adequate and 5xx-free; `UNKNOWN` when the window holds no
forwarded request at all, explicitly noting that this cannot be read as recovery.

`GET /api/agent/tasks/{taskId}` and SSE snapshots carry a `taskType` with exactly two values, one per real
execution path:

- `CONVERSATION`: a human session. The model decides by itself which read-only tools to call and how many times,
  so no plan is produced up front (`plan` stays empty, `executedCapabilities` still lists what actually ran).
- `INVESTIGATION`: an investigation triggered by machine events such as alerts, carrying `plan`
  (`goal`, `hypotheses`, `steps`; each step has `capability`, `reason`, `target`, `required`) and
  `executedCapabilities` (capabilities actually called or skipped on facts).

`taskType` is the shape users see, so it always matches what actually happened. There is no `intent` field: the main
path performs no intent pre-classification — which of querying, explaining, or investigating a sentence means is
decided by the model during the conversation, so there is no verdict to display. A proposal tool can register a
pending version-weight change, but the model cannot submit management writes. Change records do not introduce a
third `taskType`.

The task event stream `GET /api/agent/tasks/{taskId}/events` serves every structured event of a task as
`text/event-stream`: the SSE event name is the event type and the data is the full event envelope
(`eventId`, `taskId`, `type`, `timestampMillis`, `payload`). On connect it replays one `SNAPSHOT`
(task view + interpretation text produced so far + `coveredEventId`), then pushes increments such as
`TASK_STARTED`, `STEP_STARTED`, `STEP_COMPLETED`, `STEP_FAILED`, `EVIDENCE_ADDED`, `ANALYSIS_DELTA`, and
`CLARIFICATION_REQUIRED`; it finishes and closes once the task reaches a terminal state
(`TASK_COMPLETED`/`TASK_FAILED`/`TASK_CANCELLED`) or stops at the clarification point. Investigation plans and
capability progress are results rather than process logs: they are
pushed as full `SNAPSHOT` events (overwrite semantics), so a client joining late or reconnecting can always
reconstruct "what the plan was and what actually ran".
`GET /api/agent/tasks/{taskId}`
remains the source of truth: everything an event carries must be queryable there, and lost events or dropped
connections never affect the investigation. The connection idles out after 180 seconds; a reconnect replays the
snapshot, so nothing is lost. An unknown, no-longer-observable, or not-owned task returns `404`.

## Agent Workbench API

### Sessions and messages

- `POST /api/agent/sessions`: creates a session and returns a `Session` (`sessionId`, `userId`, `title`,
  `activeIncidentId`, `status`, timestamps, `incidentIds`). An empty title is derived from the first question.
- `GET /api/agent/sessions`: returns the **current user's** sessions in creation order.
- `PATCH /api/agent/sessions/{sessionId}`: renames a session owned by the current user (`{"title":"..."}`, trimmed length 1–60 characters; requires `INVESTIGATE` permission). Returns `400` (`BAD_REQUEST`) on empty/overlong title, `404` when not owned, and `200` with the updated `Session` (recording a `SESSION_RENAMED` audit entry).
- `DELETE /api/agent/sessions/{sessionId}`: deletes a session owned by the current user and cascades its workspace records (messages, incidents, tasks), while preserving independent execution audit records (requires `INVESTIGATE` permission, records `SESSION_DELETED`). Returns `404` when not owned, or `409` if deletion guards trigger (`SESSION_TASK_RUNNING`, `SESSION_HAS_PENDING_ACTIONS`, `SESSION_HAS_UNVERIFIED_ACTIONS`, `SESSION_HAS_PENDING_CONFIG_ACTIONS`, or `SESSION_DELETE_CONFLICT`).
- `POST /api/agent/sessions/{sessionId}/messages`: only `message` is required:

| Field | Description |
| --- | --- |
| `message` | This turn's question, required; natural language such as "why does /api/demo/tt fail?" is supported |
| `path` / `service` / `instance` | Optional manual target from the collapsible "advanced context"; mutually exclusive, priority path > service > instance |
| `fromMillis` / `toMillis` | Optional time range (epoch millis); either both or neither, as a valid closed interval, otherwise `400` |

The response is `202 Accepted` + `{"sessionId":...,"taskId":...,"status":"PENDING"}`: submission only
validates and registers; target resolution and investigation run on a background worker, so this endpoint is
never blocked by model calls. Progress is observed through `GET /api/agent/tasks/{taskId}` and the task event stream.

- A task already running in the same session returns `409` +
  `{"code":"SESSION_TASK_RUNNING","message":...,"taskId":"<running task>"}`: one session allows only one
  active investigation at a time.
- A full task capacity or execution queue returns `429` +
  `{"code":"TASK_BUSY","message":"调查任务繁忙，请稍后再试"}`.
- When the target cannot be determined nothing is guessed and no incident is opened: the task simply carries an
  empty `incidentId`, and the model still answers against the global scope. Only **alert investigations** stop at
  `WAITING_INPUT`, with `clarification` holding the question to answer; the session's next task continues once the
  user replies (this stage does not resume the same task in place).

Supported phrasings and where they land (every human question takes the same path — the model decides what to query
and how to answer; the table lists what actually happens):

| Example | Where it lands |
| --- | --- |
| `网关 QPS 多少？` | Conversation: the model calls `GATEWAY_METRICS_QUERY` and answers from the window facts; three questions in one sentence mean three calls |
| `order-service 几个健康实例？` | Conversation: the model calls `INSTANCE_QUERY` for the healthy-instance count of the resolved service |
| `/api/demo/tt 命中了哪条路由？` | Conversation: the model calls `ROUTE_QUERY` and answers the matched route facts |
| `为什么 /api/demo/tt 调用失败？` | Conversation: the model decides which facts to query (route → instances → metrics → traces) and composes the answer; a resolved target groups the task under an incident |
| `你能做什么？` | Conversation: the model answers from the real capability set (route / instance / gateway metrics / trace / configuration / registry events / historical logs / operations knowledge) |
| `你好` / chit-chat | Conversation: nothing is queried; no "please provide a request path" clarification |
| `把 order-03 摘掉` | Capability boundary: controlled changes support version weights, not instance removal; the model can query facts and explain the limit |
| `把 order-api 的 v2 流量占比改为 20%` | Read the route and file a pending weight change; execution requires human approval |
| `每天 9 点自动巡检并发邮件` | Capability boundary: scheduling and notification are not wired up; says so plainly |

Planning limits (rounds / capability calls / steps per round) are documented in `configuration-reference`;
when a limit is reached the limitation is written into `limitations` and skipped steps are reported honestly.

### Workbench aggregate

`GET /api/agent/sessions/{sessionId}/workspace?limit=20` returns
`{"session":...,"messages":[...],"incidents":[...],"tasks":[...],"activeIncident":...}` in one call, so the
front end does not issue one request per task. `limit` only caps the number of tasks (default 20, max 100) and
`tasks` is ordered newest first; full task detail is still fetched on demand from `GET /api/agent/tasks/{taskId}`.
A session owned by someone else returns `404`.

### Context and follow-ups

Later messages in a session are not independent questions: the orchestrator carries the **N most recent
messages** (`rover.agent.context.recent-message-limit`, default 8) + the **active incident context** + the
**current structured target** + the incident's **key evidence**, so follow-ups like "why are there no
instances?", "what about yesterday?", or "just that service from before" stay on the same incident. Incident
reuse is **same target ⇒ reuse the active incident** (an explicit time range in the request updates that
incident's range); a clearly different target opens a new incident and makes it the session's active one.
When no new target can be resolved, reusing the active incident's target is conversation continuity rather
than guessing; only when there is genuinely nothing to inherit does the task stop at `WAITING_INPUT` for the
user to supply details, without opening an incident or starting an investigation. An incident's `summary` and `status` aggregate the latest round: attaching a new
investigation moves it to `INVESTIGATING`, producing a conclusion moves it to `RESOLVED` and updates the summary.

An empty `message`, or one longer than 1000 characters, returns `400`.
`GET /api/agent/tasks/{taskId}` returns records owned by the current user only, otherwise `404`.

### User identity

`userId` always comes from the backend authentication context (`Authentication.getName()`) and is empty when
sign-in is disabled or the caller is anonymous. There is no `userId` field in the request bodies and one is
not accepted; a same-named JSON field submitted by the front end is ignored. Session, task, and incident
lookups are filtered by that identity, so by default a user sees only their own records.

### Event ingestion (alert → automatic investigation)

`POST /api/agent/events/ingest` is the machine-to-machine entry point for monitoring systems: it turns one alert into
"which route + which window + what is suspected", Admin opens a dedicated session for it, records an `ALERT`-sourced
incident, and runs the investigation over exactly the same read path a human question would use.

| Field | Required | Meaning |
| --- | --- | --- |
| `Idempotency-Key` header | yes | Source-generated delivery ID; unique per source and reused for retries |
| `path` | yes | Route prefix to investigate, e.g. `/api/demo/tt`; missing or blank returns `400` |
| `alertKey` | yes | Alert rule/fingerprint joining firing and resolved updates for one lifecycle |
| `state` | yes | `FIRING` opens an investigation; `RESOLVED` closes that generation and cancels a running investigation |
| `message` | no | Alert text (symptoms and suspicion) |
| `fromMillis` / `toMillis` | no | Observation window (epoch millis); they must come as a pair, supplying only one returns `400` |

- First `FIRING` returns `202` with an acceptance result; retrying the same delivery returns `200` with the original task. Reusing a delivery ID with different content, or conflicting parameters for an active alert key, returns `409`. `RESOLVED` returns `202` without opening another investigation.
- Delivery receipts are retained for 90 days; lifecycle records remain available. Sign-in is required; identity comes from
  authentication, never from payload fields.
- Each alert gets an independent session owned by the caller by default. Set `ROVER_AGENT_ALERT_OWNER`
  (`rover.agent.alerts.owner-user-id`) to route new alerts to an existing handler account. `Incident.triggeredBy`
  independently retains the source; the workbench displays both. Only the handler can read task detail, subscribe
  to SSE, open the workspace and continue the conversation. When mapped to another handler, the source can still
  submit alerts but gets `404` when reading those resources. Team queues and RBAC remain planned. Historical unknown
  sources stay null; old unowned sessions are not automatically reassigned.
- Explicit windows reach log queries, trace/event filtering and verdicts. Current route/instance/config snapshots
  are context only, and rolling metrics cannot answer that historical window. Missing samples do not prove absence
  of a fault. Evidence metadata records requested bounds and `temporalScope`; see [Ops Agent](ops-agent.md).
- The agent never pulls from the monitoring source on its own: proactive inspection (periodic self-inspection raising
  `INSPECTION` incidents) is not implemented, so pushing remains the monitoring system's job.

```bash
curl -s -X POST -b "$jar" -H "X-XSRF-TOKEN: $token" -H "Idempotency-Key: monitor-delivery-123" -H "Content-Type: application/json" \
  -d '{"path":"/api/demo/tt","alertKey":"orders-5xx","state":"FIRING","message":"5xx spiking","fromMillis":1735689600000,"toMillis":1735776000000}' \
  "http://127.0.0.1:9090/api/agent/events/ingest"
```

### Call examples

```bash
# Create a session
sessionId=$(curl -s -b "$jar" -H "X-XSRF-TOKEN: $token" -H "Content-Type: application/json" \
  -d '{}' http://127.0.0.1:9090/api/agent/sessions | sed -E 's/.*"sessionId":"([^"]*)".*/\1/')

# Ask (natural language); 202 returns {"sessionId":...,"taskId":...,"status":"PENDING"}
taskId=$(curl -s -b "$jar" -H "X-XSRF-TOKEN: $token" -H "Content-Type: application/json" \
  -d '{"message":"why does /api/demo/tt fail?"}' \
  "http://127.0.0.1:9090/api/agent/sessions/$sessionId/messages" | sed -E 's/.*"taskId":"([^"]*)".*/\1/')

# Follow up (reuses the active incident; a time range may be supplied)
curl -s -b "$jar" -H "X-XSRF-TOKEN: $token" -H "Content-Type: application/json" \
  -d '{"message":"what about yesterday?","fromMillis":1735689600000,"toMillis":1735776000000}' \
  "http://127.0.0.1:9090/api/agent/sessions/$sessionId/messages"

# Workbench aggregate / task detail / task event stream
curl -s -b "$jar" "http://127.0.0.1:9090/api/agent/sessions/$sessionId/workspace"
curl -s -b "$jar" "http://127.0.0.1:9090/api/agent/tasks/<taskId>"
curl -N -b "$jar" "http://127.0.0.1:9090/api/agent/tasks/<taskId>/events"
```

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

Create/update, target-weight, and rollback requests must carry the revision read from Gateway. Use a new operationId
for a new write and query that same ID after a timeout; Admin generates one when it is omitted. Delete requires the
prefix and revision, with an operationId generated by Admin.

Route bodies must match the Gateway route model. For configuration updates `component` is either
`gateway` or `nameserver`, and `key`/`value` are validated again by the downstream component.
`gateway.loadbalance.strategy` belongs to startup/plugin wiring and is not changed through the Admin API.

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
- The SSE endpoint `GET /api/agent/tasks/{taskId}/events` also returns `401` when not signed in. A
  browser `EventSource` cannot attach custom headers, so it authenticates with the session cookie only;
  the endpoint is a GET and needs no CSRF header, and the connection dies with the session on sign-out.

Scripted calls with a signed-in session:

```bash
jar=$(mktemp)
token=$(curl -s -c "$jar" http://127.0.0.1:9090/api/auth/status | sed -E 's/.*"csrfToken"[[:space:]]*:[[:space:]]*"([^"]*)".*/\1/')
curl -s -b "$jar" -c "$jar" -o /dev/null -w '%{http_code}\n' \
  -d "username=admin&password=<your-password>&_csrf=$token" http://127.0.0.1:9090/login
# The token is rotated after sign-in; read it again before writing
token=$(curl -s -b "$jar" -c "$jar" http://127.0.0.1:9090/api/auth/status | sed -E 's/.*"csrfToken"[[:space:]]*:[[:space:]]*"([^"]*)".*/\1/')
curl -s -b "$jar" -H "X-XSRF-TOKEN: $token" http://127.0.0.1:9090/api/model/config
```

Subscribe to a task's event stream (`-N` disables curl buffering so chunks arrive live;
without a session this returns `401`):

```bash
curl -N -b "$jar" "http://127.0.0.1:9090/api/agent/tasks/<taskId>/events"
```

## Controlled change API

Only the proposal tool in an Agent conversation creates a change. Human endpoints inspect and handle it. The only
supported type is a version-weight adjustment; instance removal, route deletion, process restart, and arbitrary
configuration writes are unavailable. Ownership comes from the authenticated user; all POST requests require CSRF.

| Operation | Allowed state | Behavior |
| --- | --- | --- |
| `approve` / `reject` | `PENDING_APPROVAL` | Execute after approval, or reject without a write |
| `rollback` | `SUCCESS` | Precheck the current weight, then compensate to the previous value without overwriting later edits |
| `resolve` | `UNCERTAIN` | Confirm the original operationId; do not retry blindly under a new ID |

Handling returns 200 with the latest change record. `SUCCESS` / `ROLLED_BACK` require a matching read-back;
failure or uncertainty is expressed in the record's status. Approval and rollback wait for precheck, submission,
and verification, so HTTP 200 alone does not mean the change succeeded. Missing or inaccessible records return
404; invalid state or concurrent handling returns 409.

Key fields are `actionId`, `sessionId`, `taskId`, `type`, `status`, `routeId`, `serviceName`, `group`,
`beforeWeight` / `desiredWeight`, `requestedValue` / `requestedUnit`, `beforeTrafficPercent` /
`desiredTrafficPercent`, `expectedRevision` / `appliedRevision`, `applyOperationId` / `rollbackOperationId`,
`preview`, `impact`, `errorMessage`, and approval/timestamp fields. See [Ops Agent](./ops-agent.md) for the workflow.

## Model configuration API

`GET /api/model/config` returns the current configuration, live state, and presets:

| Field | Description |
| --- | --- |
| `enabled` / `baseUrl` / `model` / `timeoutSeconds` | Currently saved values; the timeout is clamped to 1–300 seconds |
| `source` | `FILE` (saved from the console), `ENV` (seeded from environment variables, no file yet), `NONE` (not configured) |
| `configured` | Enabled with a non-empty base URL and model name — "has been configured" |
| `available` | A usable model client has been built — "usable right now"; a separate question from `configured` |
| `applied` | Whether the applied configuration matches the saved one; `false` means it needs saving again |
| `description` / `buildId` / `appliedAt` / `lastError` | Applied model description, build version, applied time, and most recent error |
| `apiKeyMasked` | Either `******` or empty; plain text and cipher text never appear in any response |
| `apiKeyReadable` / `masterKeyState` | Whether the key can be decrypted; `MISMATCH` means the key must be entered again in the console |
| `configFile` | Absolute path of the configuration file, for backup and troubleshooting |
| `vendor` / `vendors` | Current vendor and server mappings: `deepseek`, `zhipu`, `custom`, with URL and main/fast models |
| `fastConfigured` / `fastBaseUrl` / `fastModel` / `fastApiKeyMasked` | Optional fast model and masked key; falls back to the main model when absent |
| `presets` / `fastPresets` | Model presets retained for older callers; the current page uses `vendors` |

`POST /api/model/config` accepts `enabled`, `vendor`, `apiKey`, `clearApiKey`, and `timeoutSeconds`.
For `vendor=deepseek|zhipu`, the server supplies URLs and model names. For `vendor=custom`, also supply
`baseUrl`, `model`, and optional `fastBaseUrl`, `fastModel`, `fastApiKey`, `clearFastApiKey`. Older requests
without vendor can still infer it from the submitted URL.

- Omit `apiKey`, or send `******`, to keep the stored key. Sending an empty string or `"clearApiKey":true`
  clears it. The console omits a blank key field to retain the stored key.
- `enabled=false` only disables model capability while keeping the configuration; when enabled, both
  `baseUrl` and `model` are required, and the URL must start with `http://` or `https://`.
- A successful save applies the new client immediately and also returns `message` ("model configuration
  applied, no Admin restart needed", or "saved, but currently unavailable").

`POST /api/model/test` and `POST /api/model/verify` both return `ok`, `latencyMs` (milliseconds, `-1` on
failure), `errorCode`, `message`, `model`, `baseUrlHost`; `verify` additionally returns `buildId` and
`appliedAt`. `errorCode` is one of `AUTH`, `PERMISSION`, `QUOTA`, `MODEL_NOT_FOUND`, `BAD_REQUEST`,
`NETWORK`, `SERVER`, `TIMEOUT`, `UNKNOWN`, plus `NOT_CONFIGURED` and `UNAVAILABLE` for `verify`. The
difference: `test` probes the candidate values in the request body without persisting them and without
affecting the applied configuration, while `verify` runs against the configuration currently in effect,
proving that what is applied is exactly what was saved.

## Responses and errors

- Successful responses are JSON. A configuration update returns at least `component`, `key`, and
  `message`, and some entries include `payload`.
- Unauthenticated `/api/*` calls return `401` with `{"code":401,"message":"请先登录控制台"}`; a write
  request without the CSRF header returns `403`; `POST /login` redirects `302` to `/login.html?locked=1`
  once the brute-force failure limit is hit; `POST /api/agent/sessions/{sessionId}/messages` returns `429`
  (`TASK_BUSY`) when task capacity is full.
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
