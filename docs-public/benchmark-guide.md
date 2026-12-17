# Benchmark Guide

This guide explains how to benchmark Rover-Suite reproducibly using all four supported paths: **the in-process Netty data-plane suite (`GatewayDataPlaneBenchmarkTest`)**, **the zero-dependency Rust CLI (`roverctl bench`)**, **sustained `hey` runs**, and **isolated Docker 4C/4G Linux native Epoll benchmarking**.

> **Related docs**: [Full Benchmark & Code Diffs (ZH)](./PERFORMANCE_BENCHMARK.zh-CN.md) · [Performance Report](./performance-report.md) · [Performance Tuning & Troubleshooting](./troubleshooting-performance.md) · [roverctl Guide (ZH)](./ROVERCTL.zh-CN.md) · [Quick Start](./quick-start.md)

---

## 1. Goals & Recommended Test Order

A useful benchmark explains where time is spent, not only peak QPS. Change one variable at a time:

```text
Direct Upstream (bare baseline)
  ↓
Gateway 0-Plugin Pass-Through (EL=false vs EL=true)
  ↓
Gateway + Nameserver Discovery (vs static snapshot)
  ↓
Gateway + 5-Plugin Prod Chain / 7-Plugin Security & Observability Chain (WAF + JWT + W3C)
  ↓
1,000 Radix Routes / Inbound HTTPS (TLS) / End-to-End h2c & gRPC / ReDoS WAF / mock-response
  ↓
Large-Body Streaming GET & POST (256KB / 1MB / 4MB) & External Runner (ext-plugin-pre-req)
  ↓
Optional: Same-host Nginx reverse-proxy baseline
```

---

## 2. Environment Recording Checklist

Results from different hosts, JDKs, container runtimes, or configs are not directly interchangeable. Always record:

| Field | What to record |
| --- | --- |
| Git commit & artifact | Source SHA and built jar (current shaded jar: `rover-gateway-bootstrap/target/app.jar`) |
| Hardware & OS | CPU model/cores, RAM, OS (e.g. Ubuntu 24.04 `linux/arm64` / macOS) |
| JDK & base image | Distribution and version (e.g. Eclipse Temurin 17 / 25, `maven:3.9-eclipse-temurin-25`) |
| Container caps & network | `--cpus`, `--memory`, isolated Docker bridge network |
| Startup verification | Startup log lines for `ioTransport` (`epoll` on Linux), `workerThreads`, `dispatchOnEventLoop`, `outbound` |
| JVM & logging flags | `-Xms`/`-Xmx`, GC, `-XX:+AlwaysPreTouch`, `-XX:MaxDirectMemorySize`, `logback.xml` level (`INFO`) |
| Load tool & rounds | `roverctl bench` / `hey` version, warmup requests, measured rounds (>= 3 rounds; report median + raw spread) |
| Control-plane state | Whether Admin is running, plus `accessLog` / `metrics` / `trace` settings |

---

## 3. Four Standard Benchmark Methods

### 3.1 In-Process Netty Data-Plane Suite (`GatewayDataPlaneBenchmarkTest`)

Fast 8–12s regression suite inside `rover-gateway-core` covering 0-plugin pass-through, 5-plugin chain, `mock-response` short-circuit, and nanosecond `RoutePluginFilter` microbenchmarks:

```bash
# Install local common modules once if needed
mvn -o install -DskipTests -pl rover-common,rover-nameserver-client -am

# Run Checkstyle gate + real Netty data-plane benchmark suite
mvn -o checkstyle:check test -pl rover-gateway-core \
  -Dtest=GatewayDataPlaneBenchmarkTest \
  -Dsurefire.failIfNoSpecifiedTests=false
```

### 3.2 Cross-Process Load with `roverctl bench`

`roverctl` is the repository's zero-dependency Rust CLI with a built-in multi-threaded HTTP/1.1 Keep-Alive engine:

```bash
# 1. Build release binary
(cd roverctl && cargo build --release)

# 2. Warm up C2 JIT and connection pools (recommended: 25,000 requests)
./roverctl/target/release/roverctl bench \
  --url http://127.0.0.1:8080/api/hello -c 32 -n 25000

# 3. Measured run (e.g. 32 concurrency, 40,000 requests, custom headers/method/body)
./roverctl/target/release/roverctl bench \
  --url http://127.0.0.1:8080/api/hello \
  -c 32 -n 40000 \
  -H "X-Api-Key: bench-key"
```

Key flags: `-u/--url`, `-c/--concurrency` (default `16`), `-n/--requests` (default `2000`), `-m/--method` (default `GET`), `-H/--header` (repeatable), `-b/--body`, `--timeout-ms` (default `5000`), `--close` (disable Keep-Alive).

### 3.3 Sustained & Large-Body Streaming with `hey`

Use `hey` for sustained 12s–30s runs (ensuring accurate `docker stats` CPU saturation sampling) and large-body streaming GET/POST:

```bash
# Sustained small-JSON run (2C/2G fair comparison harness)
hey -z 15s -c 50 http://127.0.0.1:8080/api/hello

# Streaming GET (1 MB payload, c=20, 12s)
hey -z 12s -c 20 "http://127.0.0.1:8080/api/payload?size=1048576"

# Streaming POST (1 MB payload, c=20, 12s)
dd if=/dev/zero bs=1048576 count=1 of=/tmp/payload-1m.bin
hey -z 12s -c 20 -m POST -D /tmp/payload-1m.bin http://127.0.0.1:8080/api/ingest
```

Repository Phase A helper scripts (`deploy/scripts/`):

| Script | Purpose |
| --- | --- |
| `deploy/scripts/bench-phase-a.sh` | Direct / Gateway static / Gateway+NS on `GET /api/hello` |
| `deploy/scripts/bench-phase-a-payload-remasure.sh` | Current-code large GET + POST `/api/ingest` benchmark |
| `deploy/scripts/bench-phase-a-static-ab.sh` | Same-session A/B for static upstream snapshot |
| `deploy/scripts/bench-phase-a-outbound-ab.sh` | Same-session A/B for `proxy.outbound` (`jdk` vs `netty`) |
| `deploy/scripts/bench-phase-a-io-ab.sh` | Same-session A/B for `server.ioTransport` (`nio` vs `auto`/Epoll) |

### 3.4 Isolated Docker 4C/4G Linux Native Epoll Benchmark (Recommended Capacity Harness)

This mirrors the 54-tier benchmark documented in [PERFORMANCE_BENCHMARK.zh-CN.md §3](./PERFORMANCE_BENCHMARK.zh-CN.md#3-docker-4c4g-linux-原生-epoll-全档位压测tier-09--2c2g-公平对照).

**Step 1: Package the latest shaded jar (`target/app.jar`)**

`rover-gateway-bootstrap/pom.xml` pins `<finalName>app</finalName>`, producing the executable shaded jar at `rover-gateway-bootstrap/target/app.jar` (bundled with default `INFO` `logback.xml`):

```bash
mvn -o package -DskipTests -pl rover-gateway-bootstrap -am
ls -lh rover-gateway-bootstrap/target/app.jar
```

**Step 2: Create an isolated bridge network and launch capped containers**

```bash
docker network create rover-bench-net

# Example: 4C/4G Gateway container mounting target/app.jar and config
docker run -d --name rover-bench-gateway \
  --network rover-bench-net \
  --cpus=4 --memory=4g \
  -p 18080:8080 \
  -v "$(pwd)/rover-gateway-bootstrap/target/app.jar:/app/app.jar:ro" \
  -v "$(pwd)/config:/app/config" \
  maven:3.9-eclipse-temurin-25 \
  java \
    -Xms1g -Xmx1g \
    -XX:+UseG1GC -XX:MaxGCPauseMillis=20 -XX:+AlwaysPreTouch \
    -XX:MaxDirectMemorySize=1g \
    -Dio.netty.allocator.type=pooled \
    -Dio.netty.leakDetection.level=disabled \
    -Drover.gateway.ioTransport=auto \
    -Drover.gateway.workerThreads=0 \
    -Drover.gateway.dispatchOnEventLoop=false \
    -jar /app/app.jar --config=/app/config/rover-gateway.yml
```

> For the **2C/2G fair comparison**, set `--cpus=2 --memory=2g` and `-Xms512m -Xmx512m -XX:MaxDirectMemorySize=512m`.

**Step 3: Verify startup transport and functional smoke probes (zero-cheat gate)**

```bash
# 1. Confirm Linux native Epoll and container-clamped workerThreads
docker logs rover-bench-gateway | grep -E "ioTransport=|workerThreads=|dispatchOnEventLoop="
# Expected: ioTransport=epoll, workerThreads=4, ...

# 2. Verify end-to-end probes (200 OK, WAF 403 blocking, plugin headers, /_manage/metrics)
curl -sfI http://127.0.0.1:18080/api/hello
curl -sf http://127.0.0.1:18080/_manage/metrics | head -c 300
```

**Step 4: Run 3 serial rounds, capture telemetry, and clean up**

- Warm up each tier, then run **3 serial rounds**; report the **median** alongside all 3 raw QPS values.
- For sustained >1s workloads, sample `docker stats --no-stream rover-bench-gateway` for saturated CPU% and RSS, and scrape `/_manage/metrics` after each tier for JVM Heap, GC count, and `gateway_errors`.
- Clean up afterward: `docker rm -f rover-bench-gateway && docker network rm rover-bench-net`.

---

## 4. Layered Attribution & Variable Matrix

### 4.1 Attribution Formulas

```text
Gateway base overhead = Gateway 0-plugin latency - Direct Upstream latency
Nameserver overhead   = Gateway Nameserver latency - Gateway static latency
Plugin chain overhead = Gateway with plugins latency - Gateway 0-plugin latency
```

### 4.2 Recommended Matrix Dimensions

| Variable | Suggested Values | What to Inspect |
| --- | --- | --- |
| Concurrency `c` | `16`, `32`, `64`, `128` | Throughput knee and P99 knee |
| `dispatchOnEventLoop` | `false` vs `true` | Thread-hop savings vs multi-core pipelining across CPU caps, TLS, and large route tables |
| Plugin pipelines | 0-plugin / 5-plugin / 7-plugin (WAF+JWT+W3C) / `mock-response` | Pre-compiled plugin net cost and short-circuit ceiling |
| Route count | `1`, `100`, `1,000` (dynamic `:id`) | Verify $O(L)$ Radix Tree scaling without linear degradation |
| Protocols | HTTP/1.1, HTTPS/TLS, end-to-end `h2c://`, `grpc://` | TLS crypto overhead and HTTP/2 multiplexing |
| Adversarial WAF | WAF enabled + 1,910B near-backtracking ReDoS payload | Verify linear Aho-Corasick scanning with zero stalls |
| Streaming bodies | GET & POST: `256KB`, `1MB`, `4MB` | Bandwidth (GB/s), retention vs direct, and container RSS delta |
| External plugins | Built-in Java vs `ext-plugin-pre-req` (Python/Node/Go Runner) | Cross-process TCP RPC latency and runner RSS |

---

## 5. Result Fields & Plugin Benchmarking

### 5.1 Standard Result Fields

Record consistently for every tier: case ID, URL/method, concurrency and duration/request count, 3-round median QPS + raw per-round QPS, Avg / P50 / P90 / P95 / P99 / Max, MB/s, 2xx / 4xx / 5xx / connection errors, Gateway CPU% / RSS / Heap / GC#, upstream stats, config snapshot, and raw output file. Evaluate stable capacity in order: **error rate first, then P99, then QPS**.

### 5.2 Plugin Benchmark Fields

For route-level `RoutePluginFactory` / `RoutePlugin`, global `Filter`, `LoadBalancer`, or external runners (`ext-plugin-pre-req`), record: plugin type & name, loading mode (SPI / explicit config / external runner address), whether config compilation happens once at load time, any remote call or blocking I/O, per-request logging state, and functional verification output.

---

## 6. Common Bottleneck Signals

| Symptom | Likely Cause | Next Step |
| --- | --- | --- |
| Direct upstream is slow | Upstream stub or load generator bottleneck | Use a fast Netty/Nginx upstream or separate load host |
| Throughput cut in half (~24–27k) | Fallback `DEBUG` logging or `accessLog: true` | Verify bundled `INFO` `logback.xml` and disable `accessLog` during load tests |
| Lower throughput inside Linux Docker | Netty fell back to NIO instead of Epoll | Confirm `ioTransport=epoll` in startup logs |
| RSS climbs on large payloads / OOM | Missing `-XX:MaxDirectMemorySize` or custom plugin buffering | Cap direct memory and verify zero full-body buffering |
| Low CPU but high P99 | `maxInflight` / pool queueing or slow upstream | Inspect `/_manage/metrics` (`inflight_requests`) and pool limits |
| `docker stats` reads ~0.2% CPU on short bursts | 40k requests finished in <1s before stats sample | Use sustained `hey -z 15s` runs to measure saturated CPU% |

See [Performance Tuning & Troubleshooting](./troubleshooting-performance.md) for detailed tuning levers and diagnosis steps.
