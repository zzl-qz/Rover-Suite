# Production Deployment

Rover-Suite targets lightweight single-node and small-to-medium private-network or containerized deployments. Keep data-plane traffic, registration ports, management endpoints, and the Admin console inside explicit network boundaries.

Shortest small-team checklist (with yes/no boundaries): [Small-team go-live](./small-team-go-live.md).

## Copy-ready templates

Full YAML templates (TLS/SNI, active health checks, OTLP, SQLite/MySQL/PostgreSQL storage, reusable plugin templates, rate limiting, and strict security):

- [`deploy/production/README.md`](../deploy/production/README.md)
- [`deploy/production/rover-nameserver.example.yml`](../deploy/production/rover-nameserver.example.yml)
- [`deploy/production/rover-gateway.example.yml`](../deploy/production/rover-gateway.example.yml)
- [`deploy/production/admin-application.example.yml`](../deploy/production/admin-application.example.yml)

[`deploy/docker/README.md`](../deploy/docker/README.md) is for **local demos** only (do not ship its fixed demo tokens publicly). Single-node systemd units are in [`deploy/systemd/README.md`](../deploy/systemd/README.md).

## Native TLS, HTTP/2, gRPC & network topology

On the default `netty` engine, Gateway **natively supports**:

- **Inbound TLS 1.3 / 1.2 termination & multi-domain SNI**: configure `rover.gateway.tls.*` with a default certificate pair and `sniCerts` (exact hostnames and `*.example.com` wildcards). ALPN automatically negotiates `h2` and `http/1.1` (plaintext listeners also auto-detect `h2c`). Certificates can be atomically hot-reloaded at runtime via `SniCertRegistry` / `GatewayHttpServer.reloadTls(...)`.
- **End-to-end HTTPS / WSS / HTTP/2 / gRPC outbound**: default `outbound=netty` natively proxies `http://`, `https://`, `ws://`, `wss://`, `h2://`, `h2c://`, `grpc://`, and `grpcs://` with outbound SNI and RFC 2818 hostname verification (inject private CAs via `rover.gateway.tls.outboundTrustCertPath`; no need to switch to legacy `jdk` outbound).

You can terminate caller HTTPS/h2/gRPC directly in Rover Gateway, or still place a cloud LB / Nginx in front when you want edge DDoS / L4 load balancing — if you do, configure `rover.gateway.server.trustedProxies` so `ip-restriction`, `rate-limit`, and per-IP stream limits resolve the real client IP.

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

## Container capacity reference (Docker measured baseline)

Measured in Phase 2 isolated Docker Linux containers (Netty Epoll, auto-clamped `workerThreads`, `io.netty.leakDetection.level=disabled`, default `INFO` logging, 3-round medians; full report in [PERFORMANCE_BENCHMARK.zh-CN.md](./PERFORMANCE_BENCHMARK.zh-CN.md)):

| Container tier (JVM flags) | Workload | Median QPS / throughput | P50 / P99 latency | Steady container RSS |
| --- | --- | --- | --- | --- |
| **2C / 2G** (`-Xms512m -Xmx512m`) | 0-plugin HTTP pass-through (`hey c=50`) | **37.9k – 41.9k QPS** (`EL=false`: 37,879 / `EL=true`: 41,940) | P50 `0.80 ms` / P99 `3.30–5.20 ms` | **~624 MiB** |
| **4C / 4G** (`-Xms1g -Xmx1g`) | 0–7 plugin HTTP chain (incl. WAF + JWT + W3C) | **46.8k – 56.7k QPS** (0-plugin 55.8k / 5-plugin 56.7k / 7-plugin 46.8k–50.4k) | P50 `0.50–0.69 ms` / P99 `1.66–2.85 ms` | **~1.17 – 1.20 GiB** |
| **4C / 4G** (`-Xms1g -Xmx1g`) | Native inbound HTTPS/TLS proxy (`EL=true`, `c=32`) | **38.3k QPS** | P50 `0.64 ms` / P99 `2.29 ms` | **~1.19 GiB** |
| **4C / 4G** (`-Xms1g -Xmx1g`) | End-to-end `h2c://` multiplexing (`c=32`) | **37.4k QPS** | P50 `0.75 ms` / P99 `2.34 ms` | **~1.21 GiB** |
| **4C / 4G** (`-Xms1g -Xmx1g`) | End-to-end `grpc://` (`grpc-status: 0`, `c=32`) | **33.9k QPS** | P50 `0.83 ms` / P99 `2.65 ms` | **~1.22 GiB** |
| **4C / 4G** (`-Xms1g -Xmx1g`) | 1 MB streaming GET (`c=20`) | **6.87 GB/s** (`6,870.5 req/s`, `88.1%` of direct upstream) | P50 `2.4 ms` | **~1.23 – 1.25 GiB** |

> Sizing tip: start small-team gateways at **2C/2G (`-Xms512m -Xmx512m`)**, and move to **4C/4G (`-Xms1g -Xmx1g -XX:MaxDirectMemorySize=1g`)** for high-concurrency TLS/WAF/gRPC or large streaming workloads. Leave `workerThreads: 0` so Netty auto-clamps cleanly within `[2, 16]` for the container CPU quota.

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
