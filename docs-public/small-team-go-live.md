# Small-team go-live (10 checks)

Shortest checklist for **single-node / small private-network & container** deploys. Full guide: [Production Deployment](./production-deployment.md). Templates: [`deploy/production`](../deploy/production/README.md).

## Boundaries (read first)

| Yes | No |
| --- | --- |
| Small teams, private networks, single-node or multi-replica Gateway (2C/2G measured **37.9k–41.9k QPS**, 4C/4G 0–7 plugins **46.8k–56.7k QPS**; see [benchmark report](./PERFORMANCE_BENCHMARK.zh-CN.md)) | Nameserver cluster HA / multi-DC registry |
| In-memory registry + push/reconcile + active upstream health checks | Silent registry restore after Nameserver death (apps must re-register) |
| Native inbound TLS/SNI/ALPN `h2`/`h2c`, end-to-end HTTPS/WSS/HTTP/2/gRPC, and 12 built-in route plugins (WAF/JWT/KeyAuth/rate-limit) | Global distributed rate limiting / enterprise IAM suite |
| Zero-config default SQLite single-file storage, with seamless switch to MySQL / PostgreSQL for multi-node deployments | Drop-in replacement for hyperscale managed API suites |
| Native HTTPS termination in Gateway (or optionally behind cloud LB / Nginx with `trustedProxies`) | — |

## Ten checks

1. **Use production samples, not demo tokens.** Start from `deploy/production/*.example.yml` and replace all `REPLACE_*` placeholders, IPs, and routes.
2. **Enable strict security & change default Admin password.** Set `ROVER_STRICT_SECURITY=true` (blank tokens fail startup). Set `ROVER_ADMIN_BOOTSTRAP_PASSWORD` before first Admin boot, or rotate the default `admin` password immediately after sign-in (login brute-force protection is built in).
3. **Isolate management planes.** Restrict Nameserver protocol (`8888`), Nameserver manage (`8889`), Gateway `/_manage/**`, Admin (`9090`), and Actuator (`127.0.0.1:9091`) to private/ops networks; keep Admin off the public internet.
4. **Separate protocol and management tokens.** Use long random values. A single Admin holds one `admin-token`, which must match the Gateway and Nameserver `adminToken` values it manages.
5. **Configure native TLS & disable unused surfaces.** Enable `rover.gateway.tls.*` directly for HTTPS/h2/gRPC (set `server.trustedProxies` if behind a cloud LB / Nginx). Keep `clientApiEnabled: false` and `cors.enabled: false` unless needed.
6. **Pick your storage engine & back it up.** Use zero-config SQLite on single nodes (Gateway `routes.overlay.json.state.db`, Admin `./rover-logs/rover.db`) or switch `storage.type` to `mysql` / `postgresql` for multi-node setups. Run `deploy/scripts/backup-overlays.sh` before upgrades, and back up SQLite/DB snapshots and Admin `master.key` separately.
7. **Keep boot order fixed.** Nameserver → Gateway → apps / Admin; see [`deploy/systemd/README.md`](../deploy/systemd/README.md).
8. **Wire probes, active health checks & `roverctl doctor`.** Point K8s `livenessProbe` / `readinessProbe` at unauthenticated `GET /healthz` and `GET /readyz`, monitor `GET /_manage/health` with `X-Rover-Admin-Token`, enable `rover.gateway.healthCheck.*` as needed, and run `roverctl doctor` before and after rollouts.
9. **Keep default `INFO` logs & right-size containers.** Built-in `logback.xml` defaults to `INFO` (`-Drover.log.level=INFO`) and `workerThreads: 0` auto-clamps to `[2, 16]`. Start at 2C/2G (`-Xms512m -Xmx512m`, steady RSS ~624 MiB), or 4C/4G (`-Xms1g -Xmx1g`, steady RSS ~1.17–1.25 GiB) for heavy TLS/WAF/gRPC/streaming loads.
10. **Own the memory boundary.** If Nameserver stops, the in-memory registry clears until services re-register — not silent HA.

Still stuck on 404/502/registration: [Troubleshooting](./troubleshooting.md). Before a public release: [Release checklist](./release-checklist.md).
