# Production Deployment

Rover-Suite targets lightweight single-node and small-to-medium private-network or containerized deployments. Keep data-plane traffic, registration ports, management endpoints, and the Admin console inside explicit network boundaries.

Shortest small-team checklist (with yes/no boundaries): [Small-team go-live](./small-team-go-live.md).

## Copy-ready templates, Helm Chart & Observability pack

Full YAML templates (TLS/mTLS/SNI, active health checks, OTLP, SQLite/MySQL/PostgreSQL storage, reusable plugin templates, rate limiting, and strict security):

- [`deploy/production/README.md`](../deploy/production/README.md)
- [`deploy/production/rover-nameserver.example.yml`](../deploy/production/rover-nameserver.example.yml)
- [`deploy/production/rover-gateway.example.yml`](../deploy/production/rover-gateway.example.yml)
- [`deploy/production/admin-application.example.yml`](../deploy/production/admin-application.example.yml)
- **Kubernetes Helm Chart**: [`deploy/helm/rover-suite/`](../deploy/helm/rover-suite/Chart.yaml) & install guide [`deploy/helm/README.md`](../deploy/helm/README.md) (HPA, PDB, `/healthz` + `/readyz` probes, TLS/mTLS Secret mounts, non-root `readOnlyRootFilesystem`, K8s `Ingress`/`HTTPRoute` watch RBAC, Redis cluster rate-limit & ZGC switch)
- **Grafana + Prometheus Pack**: [`deploy/observability/README.md`](../deploy/observability/README.md) (`grafana-dashboard-rover-gateway.json` + `prometheus-alerts-rover.yml`, 100% aligned with `/_manage/prometheus`)

[`deploy/docker/README.md`](../deploy/docker/README.md) is for **local demos** only (do not ship its fixed demo tokens publicly). Single-node systemd units are in [`deploy/systemd/README.md`](../deploy/systemd/README.md).

## Native BoringSSL TLS, inbound/outbound mTLS, HTTP/2 & gRPC

On the default `netty` engine, Gateway bundles native BoringSSL (`io.netty:netty-tcnative-boringssl-static:2.0.69.Final`) and **natively supports**:

- **Native BoringSSL acceleration (+87.1% fresh TLS 1.3 handshakes)**: auto-selected on Linux/macOS (`sslProvider=OPENSSL, openSslAvailable=true`), with automatic fallback to JDK TLS if native libraries cannot load. Verify at runtime via `GET /_manage/status` or `roverctl doctor` (`SSL Provider: OK OPENSSL (BoringSSL, native=true)`).
- **Inbound TLS 1.3 / 1.2, multi-domain SNI & inbound mTLS**: configure `rover.gateway.tls.*` with a default certificate pair, `sniCerts` (exact & `*.example.com` wildcards), and inbound mTLS (`clientAuth: NONE | OPTIONAL | REQUIRE`, `trustCertPath`, `forwardClientCertHeaders`). When mTLS is enabled, Gateway strips client-spoofed `X-Client-Cert-*` headers and forwards verified `X-Client-Cert-CN` and 64-char SHA-256 `X-Client-Cert-Fingerprint` headers. ALPN automatically negotiates `h2` and `http/1.1` (plaintext listeners also auto-detect `h2c`). Certificates can be atomically hot-reloaded via `SniCertRegistry` / `GatewayHttpServer.reloadTls(...)`.
- **End-to-end HTTPS / WSS / HTTP/2 / gRPC & outbound mTLS**: default `outbound=netty` natively proxies `http://`, `https://`, `ws://`, `wss://`, `h2://`, `h2c://`, `grpc://`, and `grpcs://` with outbound SNI, RFC 2818 hostname verification, custom CA trust (`outboundTrustCertPath`), and client-cert outbound mTLS (`outboundCertPath` + `outboundKeyPath` + optional `outboundKeyPassword`).

```yaml
rover:
  gateway:
    tls:
      enabled: true
      certPath: /etc/rover/certs/server.crt
      keyPath: /etc/rover/certs/server.key
      http2Enabled: true
      clientAuth: REQUIRE               # NONE | OPTIONAL | REQUIRE
      trustCertPath: /etc/rover/certs/client-ca.crt
      forwardClientCertHeaders: true    # strips spoofed headers, forwards verified CN + SHA-256 fingerprint
      outboundTrustCertPath: /etc/rover/certs/upstream-ca.crt
      outboundCertPath: /etc/rover/certs/gateway-client.crt
      outboundKeyPath: /etc/rover/certs/gateway-client.key
```

You can terminate caller HTTPS/mTLS/h2/gRPC directly in Rover Gateway, or place a cloud LB / Nginx in front when you want edge DDoS / L4 load balancing — if you do, configure `rover.gateway.server.trustedProxies` so `ip-restriction`, `rate-limit`, and per-IP stream limits resolve the real client IP.

## Minimum security hardening

1. **Enable strict security**: set `ROVER_STRICT_SECURITY=true` (or `-Drover.strictSecurity=true`) so blank `adminToken` or Nameserver protocol `token` fail startup immediately.
2. **Separate protocol and management tokens**: use long random values. A single Admin instance holds one `rover.admin.admin-token`; when it manages both Gateway and Nameserver, both ends must share that management token.
3. **Replace default Admin credentials & keep brute-force protection active**: set `ROVER_ADMIN_BOOTSTRAP_PASSWORD` (`rover.admin.bootstrap-password`) before first database initialization; under `rover.agent.production-mode=true`, default `admin/admin` is rejected outright. On existing installations, change the password via the console modal or `POST /api/auth/password` (automatically rotates session IDs). Sign-in includes built-in brute-force throttling per `(client IP + username)` (10 failures within 5 minutes triggers a temporary lock).
4. **Isolate management planes & master keys**: restrict Nameserver manage (`8889`), Gateway `/_manage/**`, Admin (`9090`), and Admin Actuator (default `127.0.0.1:9091`) to the operations network or localhost. If Ops Agent model credentials are configured, set `ROVER_ADMIN_MASTER_KEY` or store `master-key-file` on a separate volume.
5. **Disable unused surfaces**: keep `rover.nameserver.clientApiEnabled: false` when non-Java HTTP registration/discovery is unused, and `rover.gateway.cors.enabled: false` unless cross-origin browser access is required.

```bash
export ROVER_STRICT_SECURITY=true
export ROVER_ADMIN_BOOTSTRAP_PASSWORD="REPLACE_WITH_STRONG_ADMIN_PASSWORD"
# or JVM: java -Drover.strictSecurity=true -jar ...
```

```yaml
rover:
  nameserver:
    bindHost: 10.0.10.11
    manageBindHost: 10.0.10.11
    token: "REPLACE_WITH_LONG_PROTOCOL_TOKEN"
    adminToken: "REPLACE_WITH_LONG_MANAGEMENT_TOKEN"
    clientApiEnabled: false
  gateway:
    port: 443
    adminToken: "REPLACE_WITH_LONG_MANAGEMENT_TOKEN"
    server:
      bindHost: 10.0.10.12
      workerThreads: 0 # 0 = auto-clamped to [2, 16] based on CPU
    tls:
      enabled: true
      certPath: /etc/rover/certs/default.crt
      keyPath: /etc/rover/certs/default.key
      http2Enabled: true
    cors:
      enabled: false
```

## Storage selection: single-node SQLite vs multi-node MySQL / PostgreSQL

Both Gateway (route transaction receipts, instance isolations, config actions) and Admin (operational records, telemetry, console users, Agent state) share a unified multi-database storage layer:

| Topology | Recommended engine | Default path / config | Backup approach |
| --- | --- | --- | --- |
| **Single-node / small team default** | `sqlite` (default, zero setup) | Gateway: `config/routes.overlay.json.state.db` (+ `.fence.json` witness); Admin: SQLite WAL `./rover-logs/rover.db` | Stop the process or run `sqlite3 .backup` for consistent snapshots (avoid raw file copies during active WAL writes) |
| **Multi-node / centralized production** | `mysql` (MySQL 8) or `postgresql` (PostgreSQL 16) | Set `type`, `url`, `username`, `password`, and `maxPoolSize` (default `10`) under `rover.gateway.storage.*` and `rover.admin.storage.*`; schema migrates automatically | Standard DB backups (`mysqldump` / `pg_dump`); replicas share one database |
| **Legacy compatibility** | `h2` | Retained only for transitioning legacy `<path>.mv.db` files | Migrate to `sqlite`, `mysql`, or `postgresql` |

## Multi-node Gateway config sync & Admin HA distributed lease

### 1. Real-time multi-node Gateway sync (`rover.gateway.sync.*`)

When running multiple Gateway replicas backed by a shared PostgreSQL or MySQL database, enable `rover.gateway.sync.*` so route/plugin updates propagate in sub-100 ms (real Docker E2E verified: **57.8 ms** over Redis 7.4 Pub/Sub, **88.3 ms** over PostgreSQL 16 `LISTEN/NOTIFY`):

```yaml
rover:
  gateway:
    sync:
      enabled: true
      type: redis                       # redis | postgresql | polling
      channel: rover:config:sync        # Redis default; PG default is rover_config_sync
      redisHost: redis.internal
      redisPort: 6379
      redisPassword: "${ROVER_REDIS_PASSWORD}"
      # For type: postgresql, pgUrl defaults to rover.gateway.storage.* when PostgreSQL storage is used.
```

For cluster-wide rate limiting and shared caching across replicas, configure the `rate-limit` (`policy: redis`) and `proxy-cache` (`store: redis`) plugins — both share the pooled `io.lettuce:lettuce-core:6.3.2.RELEASE` client supporting standalone, TLS (`rediss://`), Sentinel, and Cluster, with automatic local GCRA fallback during Redis outages.

### 2. Admin HA active/standby leader lease (`rover.cluster.lease.*`)

Multi-replica `rover-admin` instances sharing MySQL or PostgreSQL automatically coordinate leadership through the SQL-backed `JdbcDistributedLeaseManager` (`rover_cluster_leases` table) with monotonic anti-split-brain `fencingToken` values (real Docker PostgreSQL E2E verified: `kill -9` on `admin-a` triggers automatic takeover by `admin-b` with `fencingToken: 1 → 2` once TTL expires):

```yaml
rover:
  cluster:
    lease:
      enabled: true
      node-id: "${HOSTNAME}"            # unique per Admin replica
      name: rover-admin-leader
      ttl-seconds: 15
      renew-interval-seconds: 5
```

Inspect active lease ownership anytime via `GET /api/cluster/lease` (requires authenticated Admin session with `READ` permission).

## Kubernetes Helm deployment & Observability pack

### 1. Production Helm Chart (`deploy/helm/rover-suite/`)

Install a multi-replica production stack (PostgreSQL + Redis + TLS/mTLS + Generational ZGC + K8s `Ingress`/`HTTPRoute` watch RBAC):

```bash
helm upgrade --install rover deploy/helm/rover-suite \
  --namespace rover-system --create-namespace \
  --set global.auth.existingSecretName=rover-auth \
  --set gateway.storage.type=postgresql \
  --set gateway.storage.external.url="jdbc:postgresql://postgres.db.svc.cluster.local:5432/rover_gateway" \
  --set gateway.storage.external.existingSecretName=rover-db-creds \
  --set gateway.redis.enabled=true \
  --set gateway.redis.host="redis-master.redis.svc.cluster.local" \
  --set gateway.redis.existingSecretName=rover-redis-creds \
  --set gateway.tls.enabled=true \
  --set gateway.tls.secretName=rover-gateway-tls \
  --set gateway.tls.clientAuth=OPTIONAL \
  --set gateway.tls.trustCertSecretName=rover-mtls-ca \
  --set gateway.server.reusePort=true \
  --set gateway.jvm.gcMode=zgc-generational \
  --set gateway.k8sSync.enabled=true
```

See [`deploy/helm/README.md`](../deploy/helm/README.md) for all values, HPA/PDB defaults, and `helm lint`/`helm template` checks.

### 2. Grafana dashboard & Prometheus alerts (`deploy/observability/`)

- Import [`deploy/observability/grafana-dashboard-rover-gateway.json`](../deploy/observability/grafana-dashboard-rover-gateway.json) into Grafana v10+ for QPS, status codes, P95/P99 latency, active SSE/WS streams, gateway rejections (`inflight_limit`, `circuit_open`, `no_upstream`), per-route heatmaps, and JVM heap/GC telemetry.
- Load [`deploy/observability/prometheus-alerts-rover.yml`](../deploy/observability/prometheus-alerts-rover.yml) into Prometheus scraping `/_manage/prometheus` (details in [`deploy/observability/README.md`](../deploy/observability/README.md)).

## Kubernetes probes, active health checks & boot order

### 1. Boot order and failure window

1. Start **Nameserver first**, then **Gateway**, then **business services / Admin**.
2. During brief Nameserver outages, Gateway continues proxying via its **local instance cache** and reconciles automatically once Nameserver returns.
3. Nameserver currently uses a single-node in-memory registry; if the process crashes, providers must re-register (not silent cluster HA).

### 2. Kubernetes `/healthz` and `/readyz` probes

Gateway exposes unauthenticated K8s probes on its data-plane port without consuming business in-flight permits:

| Endpoint | Auth | Response & behavior |
| --- | --- | --- |
| `GET /healthz` | None | `livenessProbe`: `200 {"status":"UP"}` while live; `503 {"status":"DOWN"}` on shutdown terminal state |
| `GET /readyz` | None | `readinessProbe`: `200 {"status":"READY"}` while ready; immediately flips to `503 {"status":"DRAINING"}` on graceful drain |
| `GET /_manage/health` | Management token | Management-plane probe: `{"status":"UP","component":"..."}` |
| `GET /_manage/status` | Management token | Detailed status (route count, instances, I/O transport, etc.) |

Kubernetes Deployment snippet (set `scheme: HTTPS` when TLS is enabled):

```yaml
livenessProbe:
  httpGet:
    path: /healthz
    port: 80
  initialDelaySeconds: 10
  periodSeconds: 10
readinessProbe:
  httpGet:
    path: /readyz
    port: 80
  initialDelaySeconds: 5
  periodSeconds: 5
  failureThreshold: 2
```

### 3. Active upstream health checks

Alongside passive circuit breaking, enable `rover.gateway.healthCheck.*` (off by default with zero background threads) to actively probe static and dynamic upstreams over TCP or HTTP and eject unhealthy endpoints automatically:

```yaml
rover:
  gateway:
    healthCheck:
      enabled: true
      type: http          # tcp | http
      httpPath: /health
      intervalMillis: 5000
      timeoutMillis: 1500
      unhealthyThreshold: 3
      healthyThreshold: 2
      expectedStatuses: [200, 204]
```

## Container capacity reference & Generational ZGC tuning

Measured in isolated Docker Linux Epoll containers (`maven:3.9-eclipse-temurin-25`, native BoringSSL, auto-clamped `workerThreads`, `io.netty.leakDetection.level=disabled`, default `INFO` logging, 3-round medians; full report in [PERFORMANCE_BENCHMARK.zh-CN.md](./PERFORMANCE_BENCHMARK.zh-CN.md) & [Performance Report](./performance-report.md)):

| Container tier (JVM flags) | Workload | Median QPS / throughput | P50 / P99 latency | Steady container RSS |
| --- | --- | --- | --- | --- |
| **2C / 2G** (`-Xms512m -Xmx512m`) | 0-plugin HTTP pass-through (`c=50`) | **35.1k – 49.5k QPS** (`hey` 15s: 35.1k–35.6k; `roverctl`: up to 49.5k) | P50 `0.61–0.80 ms` / P99 `2.88–3.30 ms` | **~624 MiB** |
| **4C / 4G** (`-Xms1g -Xmx1g`) | 0–7 plugin HTTP chain (incl. WAF + JWT + W3C) | **50.9k – 59.6k QPS** (0-plugin 59.6k; 7+1 plugins 50.9k–54.4k) | P50 `0.50–0.71 ms` / P99 `1.77–2.82 ms` | **~1.18 – 1.20 GiB** |
| **4C / 4G** (`-Xms1g -Xmx1g`) | Native BoringSSL HTTPS/TLS 1.3 (`EL=true`, `c=32`) | **43.1k – 46.0k QPS** (fresh TLS 1.3 handshake **4,247.5 hs/s**, **+87.1%** vs JDK) | P50 `0.59–0.61 ms` / P99 `2.06–2.31 ms` | **~1.18 – 1.20 GiB** |
| **4C / 4G** (`-Xms1g -Xmx1g`) | End-to-end `h2c://` & `grpc://` (`c=32`, 15s) | `h2c`: **55.4k QPS** / `grpc`: **49.8k QPS** | P99 `1.57–1.85 ms` | **~1.20 GiB** |
| **4C / 4G** (`-Xms1g -Xmx1g`) | Enterprise plugins (`c=32`, 15s) | Redis Lua limit **33.8k** / Redis cache **39.5k** / Gzip 6KB **30.4k** / RS256 **43.1k hot, 36.4k cold** | P50 `0.63–0.85 ms` / P99 `2.15–3.57 ms` | **~1.19 – 1.23 GiB** |
| **4C / 4G** (`-Xms1g -Xmx1g`) | 1 MB streaming GET (`c=20`, 12s) | **6.66 – 6.98 GB/s** (`+90.3%` vs unbuffered Nginx 1.31.11) | P50 `2.3 ms` / P99 `6.7 ms` | **~1.20 – 1.24 GiB** |

### Generational ZGC & kernel socket tuning

- **Generational ZGC (`-XX:+UseZGC` on JDK 25; `-XX:+UseZGC -XX:+ZGenerational` on JDK 21)**: verified under `c=256 × 20 ms` slow-upstream load on 4C/4G Docker to reduce **max JVM STW pause by 170× (`6.788 ms → 0.040 ms` / 40 µs)** and **total STW pause time by 97.4%** at identical throughput and slightly lower CPU/RSS. Recommended for latency-sensitive production gateways (or pass `--set gateway.jvm.gcMode=zgc-generational` in Helm).
- **Kernel socket flags**: on Linux Epoll / macOS KQueue, set `rover.gateway.server.reusePort: true` and `rover.gateway.server.tcpFastOpen: 256` where kernel support is enabled, and keep `workerThreads: 0` so Netty auto-clamps cleanly within `[2, 16]` for the container CPU quota.
- **Sizing tip**: start small-team gateways at **2C/2G (`-Xms512m -Xmx512m`)**, and move to **4C/4G (`-Xms1g -Xmx1g -XX:MaxDirectMemorySize=1g`)** for high-concurrency TLS/mTLS, WAF/RS256, gRPC, or large streaming workloads.

## Logging (default `INFO`)

Both Gateway and Nameserver bundle `logback.xml` defaulting to root level `INFO` (`io.netty` and `com.zaxxer.hikari` pinned to `WARN`). Raise temporarily with `-Drover.log.level=DEBUG` or target specific loggers:

```xml
<logger name="com.rover.gateway.core.filter.AccessLogFilter" level="DEBUG"/>
<logger name="com.rover.gateway.core.filter.RouteMatchFilter" level="DEBUG"/>
<logger name="com.rover.gateway.core.filter.UpstreamSelectFilter" level="DEBUG"/>
<logger name="com.rover.gateway.core.filter.ProxyForwardFilter" level="DEBUG"/>
<logger name="com.rover.nameserver.core.server.NameserverServerHandler" level="DEBUG"/>
```

Set `rover.gateway.filters.accessLog: false` to omit the access-log filter completely.

## Upgrade checklist & `roverctl doctor`

- **Back up config & storage**:
  - Run `./deploy/scripts/backup-overlays.sh` (YAML & `*-runtime.overlay.json`);
  - For single-node SQLite, back up Gateway `config/routes.overlay.json.state.db` (+ `.fence.json`) and Admin `./rover-logs/rover.db` (stop the process or use SQLite online backup); for MySQL/PostgreSQL, take a DB snapshot;
  - Back up Admin model config and master key (`master.key` / `ROVER_ADMIN_MASTER_KEY`) separately.
- **Pre/post-flight inspection**: run [`roverctl doctor`](ROVERCTL.zh-CN.md) to verify Gateway/Nameserver health, registered plugins, instance isolations, and self-checks in one shot:

```bash
roverctl doctor \
  --gateway http://GW_HOST:80 \
  --nameserver http://NS_HOST:8889 \
  --token YOUR_ADMIN_TOKEN
```

- Keep protocol and management tokens stable during rolling upgrades; sign in to Admin and check `/api/overview`, route count, healthy instances, and error rates (auth details: [Admin API](./admin-api.md#authentication-session-and-csrf)).
- Local release smoke test: `./deploy/scripts/smoke-compose.sh` (requires Docker).
