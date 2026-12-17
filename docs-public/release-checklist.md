# Release checklist

[简体中文](./release-checklist.zh-CN.md) · [Documentation index](./README.md)

Before publishing a release in a clean workspace with the target JDK (17+) and Docker environment:

## 1. Code quality, polyglot builds, and smoke tests

```bash
# Back up configs, overlays, and persistent databases before upgrading
./deploy/scripts/backup-overlays.sh
# or: ./deploy/scripts/backup-overlays.sh deploy/docker/config

# Java Checkstyle 0-violation gate + packaging + dependency tree
mvn -o checkstyle:check
mvn -DskipTests package
mvn dependency:tree -DoutputFile=target/dependency-tree.txt

# Admin frontend JS tests (Node 18+)
node --test rover-admin/src/test/js/*.test.cjs

# Polyglot CLI, external runners, and client SDK checks (offline, zero external deps)
(cd roverctl && cargo test --offline && cargo build --release --offline)
(cd ext-runners/rust-runner && cargo test --offline)
python3 -m unittest ext-runners/python-runner/test_runner.py
python3 -m unittest clients/python/test_rover_nameserver.py
node --test clients/node/rover-nameserver.test.mjs
(cd clients/go && go test ./...)

# One-shot smoke: build → up → health/overview/business path → down
./deploy/scripts/smoke-compose.sh
```

Manual equivalent (including K8s probes and `roverctl doctor`):

```bash
docker compose -f deploy/docker/docker-compose.yml build
docker compose -f deploy/docker/docker-compose.yml up -d
curl -fsS http://127.0.0.1:8080/healthz
curl -fsS http://127.0.0.1:8080/readyz
curl -fsS -H "X-Rover-Admin-Token: rover-compose-gateway-admin-token" \
  http://127.0.0.1:8889/_manage/health
curl -fsS -H "X-Rover-Admin-Token: rover-compose-gateway-admin-token" \
  http://127.0.0.1:8080/_manage/health
# If roverctl is built, run all-in-one cluster diagnostics:
./roverctl/target/release/roverctl doctor \
  --gateway http://127.0.0.1:8080 \
  --nameserver http://127.0.0.1:8889 \
  --token rover-compose-gateway-admin-token
jar=$(mktemp)
token=$(curl -fsS -c "$jar" http://127.0.0.1:9090/api/auth/status | sed -E 's/.*"csrfToken"[[:space:]]*:[[:space:]]*"([^"]*)".*/\1/')
curl -fsS -b "$jar" -c "$jar" --data-urlencode 'username=admin' \
  --data-urlencode 'password=admin' --data-urlencode "_csrf=$token" http://127.0.0.1:9090/login
curl -fsS -b "$jar" http://127.0.0.1:9090/api/overview
curl -fsS -b "$jar" http://127.0.0.1:9090/api/metrics
curl -fsS -b "$jar" 'http://127.0.0.1:9090/api/metrics/routes?routeId=demo-api&range=300'
rm -f "$jar"
curl http://127.0.0.1:8080/api/hello
docker compose -f deploy/docker/docker-compose.yml down
```

The account above is the local demo default. For the smoke script, override `SMOKE_ADMIN_USER` and
`SMOKE_ADMIN_PASSWORD` if the stored account differs. Component manage tokens do not authenticate Admin sessions.

## 2. Storage, TLS, and probe verification

- **Persistent storage**: confirm both Admin (`rover.admin.storage.type`, default SQLite WAL `./rover-logs/rover.db`) and Gateway (`rover.gateway.storage.type`, default single-file SQLite `config/routes.overlay.json.state.db`) are backed up and writable under the target backend (embedded SQLite, or external MySQL / PostgreSQL).
- **Native TLS / SNI & protocols**: for environments with `rover.gateway.tls.enabled: true`, verify default `certPath`/`keyPath`, multi-host `sniCerts`, ALPN `h2`/`http/1.1`, and outbound `outboundTrustCertPath` (never leave `outboundInsecureSkipVerify: true` in production).
- **Probes & graceful drain**: confirm K8s/LB probes wire `/healthz` (liveness) and `/readyz` (readiness; flips to `503` immediately on shutdown); if active health checks (`rover.gateway.healthCheck`) are enabled, verify `type`, `httpPath`, and thresholds against upstreams.
- **Management & account security**: set strong admin/protocol tokens, enable `ROVER_STRICT_SECURITY=true` in production, and rotate the default Admin password (`usingDefaultPassword=false`).

## 3. Artifacts and licensing

- Create a Git tag matching the release version.
- Publish the JARs (and optional `roverctl` binary), SHA256 checksums, dependency tree, `CHANGELOG.md`, `LICENSE`, and `NOTICE`.
- Generate a CycloneDX SBOM in a clean release workspace, for example:

  ```bash
  mvn org.cyclonedx:cyclonedx-maven-plugin:2.8.1:makeAggregateBom
  ```

- Review the generated `target/bom.json` or `target/bom.xml` for licenses and vulnerabilities before creating the release. Admin Vue/ECharts are vendored under `rover-admin/.../static/vendor/` (no public CDN at runtime).
- Do not commit generated SBOM files ahead of a tagged release: they must reflect the exact dependency graph of the tagged artifact.

## 4. Documentation and demos

- Synchronize the bilingual README, Admin/API, configuration, deployment, troubleshooting, plugin (including [`ROUTE_PLUGINS.zh-CN.md`](./ROUTE_PLUGINS.zh-CN.md)), [`ROVERCTL.zh-CN.md`](./ROVERCTL.zh-CN.md), [`CODEBASE_TOUR.zh-CN.md`](./CODEBASE_TOUR.zh-CN.md), and compatibility guides.
- Confirm that Admin screenshots contain only local demo or sanitized data, and use [`deploy/production/`](../deploy/production/) for non-demo hosts.
- Check that the architecture GIF, PNG, and interactive HTML use the same specification. In Admin diagnostics, verify global P99, route/version/instance data, empty or insufficient samples, and cumulative versus window counts.
- Verify route optimistic-locking (`revision`), idempotent `operationId` receipt lookup, and multi-replica Admin HA lease failover (`GET /api/cluster/lease` with monotonic `fencingToken`).
- Verify benchmark documentation includes hardware, JDK, CPU/memory, load generator, and measured P50/P95/P99 numbers (see [`PERFORMANCE_BENCHMARK.zh-CN.md`](./PERFORMANCE_BENCHMARK.zh-CN.md) and [`performance-report.md`](./performance-report.md)).

The minimum release gate combines `mvn -o checkstyle:check` (0 violations), polyglot component tests, real artifact builds, and real-container smoke checks; any CI pipeline should complement rather than replace real-container verification.
