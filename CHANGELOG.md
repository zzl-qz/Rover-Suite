# Changelog

All notable changes to Rover-Suite are documented here. Releases follow
[Semantic Versioning](https://semver.org/).

## [Unreleased]

### Fixed

- Gateway: an enabled retry no longer writes a stray 502 after a successful
  response (the deferred-error path now requires that the first attempt really
  produced no response).
- Gateway: responses without `Content-Length` are framed with chunked encoding
  instead of being closed, keeping keep-alive connections usable.
- Gateway: the rate limiter key table evicts idle keys instead of rejecting every
  new path once it reaches capacity; hitting the cap no longer turns the limiter
  into a 4096-path allowlist.
- Gateway: `least_connections` rotates its scan start so idle instances share
  traffic instead of always picking the first one.
- Gateway: request bodies are flushed upstream every 8 KiB, and inbound reads
  pause while the upstream is not writable.
- WebSocket: handshaking now uses its own timeout budget
  (`rover.gateway.proxy.websocketHandshakeTimeoutMillis`, default 10 s) instead of
  the ordinary 3 s request timeout, and the upgraded pipeline no longer keeps
  HTTP keep-alive/aggregation handlers.
- Nameserver: `/_manage/events` keeps newest-first ordering after the ring buffer
  fills up (200 events).
- Agent: `incident` / `session` rows now save with a version predicate, so
  concurrent updates no longer silently drop task/incident links.
- Agent: a failure between task registration and enqueue rolls the registration
  back instead of leaving the session permanently `SESSION_BUSY`.
- Agent: `markRunning()` rolls back the thread-bound budget when it throws,
  keeping the worker thread clean for the next task.
- Agent: the 30-call read-only tool budget is enforced in local mode too, not
  only when RBAC is managed.
- Agent: the weight-change proposal requires an explicit user instruction, so
  prompt-injected tool output can no longer fabricate a pending change.
- Agent: durable task events share one scheduler thread instead of one thread per
  subscription.
- Admin: login redirect validation rejects backslashes and control characters
  (`/\evil.com` no longer leaves the site).
- Admin: `/api/agent/actions/{id}/resolve` requires `APPROVE`, and model config
  routes are actually guarded by the `/api/model` prefix.
- Admin: alert ingestion enforces a 16 KiB request-body limit before
  deserialization, matching the release endpoint.
- Admin: Actuator binds to a separate loopback management port by default.
- Admin: `rover-admin` declares its `spring-ai-deepseek` dependency; the module
  previously failed to compile.
- Build: executable modules emit `app.jar` (`finalName`), so Docker builds no
  longer break when the project version changes.
- Config: the shipped `application.yml` stores data under `./rover-logs` instead
  of a hard-coded absolute path.
- Docs: production samples use one management token placeholder and state that
  Gateway, Nameserver and Admin must share it.

### Changed

- `/api/agent/actions/**` writes, including `resolve`, are now covered by the
  write-stop gate.

### Removed

- Root-level `eval-*.txt` evaluation logs are no longer tracked; they are
  git-ignored.
- Documentation links that pointed into the ignored `artifacts/` tree are now
  plain text, so a fresh clone has no dead links.

### Added

- GitHub Actions CI: gateway/nameserver/agent tests, admin tests, and a
  documentation link guard.

- Unified the project under Apache License 2.0.
- Added Admin, configuration, deployment, troubleshooting, performance and
  extension documentation.
- Added a Docker Compose local demo and third-party attribution summary.
- Added a complete plugin development/integration guide in English and Chinese,
  a Chinese Admin API reference, a full configuration reference, and a
  bilingual release checklist.
- Added an H2-backed record store with asynchronous write, versioned migration,
  and per-type retention, capturing config-change / rollback / error /
  instance-event / metrics-sample / slow-or-error-trace evidence.
- Added a telemetry collector that periodically samples Gateway/Nameserver
  metrics, component/instance health transitions, and slow/error traces into
  the record store.
- Added Agent historical-log query and built-in operational-knowledge
  retrieval capabilities (`LOG_QUERY` / `KNOWLEDGE_RETRIEVAL`), answering
  "what changed / what failed" and "how to configure / onboard" questions.
- Documented the model-driven conversation path (`ToolLoopService` with nine
  read-only tools), the record store and telemetry collector, the task-cancel
  API, and the alert-ingestion API across the bilingual Ops Agent guide,
  configuration reference, Admin API reference, and user guide.
- Added the first controlled operational action, `ADJUST_ROUTE_TARGET_WEIGHT`:
  the agent can only file a pending change (a tenth, proposal-only tool), and a
  human approval in the Workbench triggers a deterministic executor that
  re-checks the revision and target weight, commits under the gateway's
  optimistic lock with a pre-persisted `operationId`, reads the route back to
  verify, and can compensate a successful change when a human requests rollback.
  Unknown outcomes stay `UNCERTAIN` and are resolved by re-querying that same
  `operationId`, never by resubmitting. Persisted in a new `agent_action` table
  (schema v4).
- Fixed Admin configuration type detection for `gateway.loadbalance.strategy`.
- Added full Admin metrics diagnostics: global P95/P99, routes, upstreams, version/instance observations, and cumulative reject/retry counters with explicit window and sample semantics.
- Updated bilingual guides, current `targets` route examples, real Admin screenshots, and the architecture GIF/PNG/interactive diagram for metrics and human-approved Agent changes.
- Fixed Compose smoke sign-in to send a CSRF token and cookie before checking Admin overview and full metrics.

## Release process

Each release must have a Git tag matching the version, a dependency tree, a
checksum file, migration notes, and a tested upgrade path.
