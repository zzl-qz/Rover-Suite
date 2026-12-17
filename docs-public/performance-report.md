# Performance Report and Benchmark Overview

> **Full 54-tier raw data & code diffs**: See [PERFORMANCE_BENCHMARK.zh-CN.md](./PERFORMANCE_BENCHMARK.zh-CN.md) (complete 54-tier × 3-round tables, native macOS A–H cross-process matrix, and all 7 Before/After optimization code diffs).  
> **Related guides**: [Benchmark Guide](./benchmark-guide.md) · [Performance Tuning & Troubleshooting](./troubleshooting-performance.md) · [中文版](./performance-report.zh-CN.md)

---

## 1. Executive Summary

Rover-Suite does not claim a universal QPS number—real throughput depends on CPU cores, JDK version, container cgroup caps, I/O transport (Linux Epoll / macOS KQueue), route/plugin chain, and upstream latency. This report summarizes the **latest 2026-12 verified benchmarks (Docker 4C/4G & 2C/2G Linux native Epoll full matrix + native cross-process A–H)** alongside the **historical 2026-08 baseline evolution**.

### 1.1 Evolution Across Milestones (Historical 2C/2G → Latest 2C/2G & 4C/4G)

| Era / Topology | Environment & Harness | Steady Small-JSON QPS | Median P50 | vs Historical 6,800 QPS | Key Milestone |
| --- | --- | ---: | ---: | ---: | --- |
| **Historical JDK era (2026-08)** | Docker 2C/2G, `c=50` `hey`, JDK `HttpClient` outbound | ~2,100 | ~14.0 ms | 0.31× | Streaming write-back cut 4 MB memory by 55%–65% |
| **Historical Netty v1 (2026-08)** | Docker 2C/2G, `c=50` `hey`, first Netty outbound | ~6,800 | ~5.6 ms | 1.00× | Netty outbound + inbound streaming body pipe |
| **Current 2C/2G Fair Match (2026-12)** | Docker 2C/2G Linux Epoll, `c=50` `hey` 15s, `EL=false` | **37,879.0** | **0.80 ms** | **5.57×** | Default `INFO` logging + lock-free metrics/pool/wheel; 568,221 reqs, 100% 2xx |
| **Current 2C/2G Fair Match (2026-12)** | Docker 2C/2G Linux Epoll, `c=50` `hey` 15s, `EL=true` | **41,940.0** | **0.80 ms** | **6.17×** | P99 `3.30 ms`, 629,149 reqs, 100% 2xx, RSS `624 MiB` |
| **Current 4C/4G Full Matrix (2026-12)** | Docker 4C/4G Linux Epoll, 54 tiers × 3 rounds = 162 rounds | **55,786** (pass-through) / **64,281** (short-circuit) | **0.36–0.69 ms** | — | 1 MB streaming GET **6.87 GB/s** (88.1% of direct); 4 MB POST **3.44 GB/s** |
| **Current Native Cross-Process (2026-12)** | macOS 18C native KQueue, `roverctl bench c=32` | **72,492** (pass-through) / **147,813** (short-circuit) | **0.21–0.46 ms** | — | 7-plugin security/observability chain **67,992 QPS / P99 0.61 ms** |

---

## 2. Latest Docker 4C/4G + 2C/2G Linux Native Epoll Matrix (2026-12-17)

- **Build under test**: `master@03a0ecd`, `rover-gateway-bootstrap/target/app.jar` (30 MB shaded jar with default `INFO` `logback.xml`), startup log verified **`ioTransport=epoll, workerThreads=4`**.
- **Containers & JVM**: `maven:3.9-eclipse-temurin-25` (Ubuntu 24.04.5 LTS glibc, `linux/arm64`, Temurin 25.0.4.1 LTS) + `pilot-state-ui-linux:latest` (Debian 12, Python 3.11.2) on isolated bridge `rover-bench-net`; Upstream `--cpus=4 --memory=2g` (Netty Epoll 8 workers); Gateway 4C/4G (`-Xms1g -Xmx1g -XX:+UseG1GC -XX:MaxGCPauseMillis=20 -XX:+AlwaysPreTouch -XX:MaxDirectMemorySize=1g -Dio.netty.allocator.type=pooled -Dio.netty.leakDetection.level=disabled`) and 2C/2G (`-Xms512m -Xmx512m -XX:MaxDirectMemorySize=512m`).
- **Scope**: **54 tiers × 3 rounds = 162 rounds**, **11,962,087** total 2xx requests, **0** 5xx, **0** connection errors; pre-run `--smoke` functional checks 100% PASS (WAF 403 SQLi blocking, 5-plugin header rewrite, h2c/gRPC `grpc-status: 0`, Python runner `x-ext-plugin-lang: python`, TLS, 1,000 Radix routes).

### 2.1 Core Tier Medians (3-Round Median)

> See [PERFORMANCE_BENCHMARK.zh-CN.md §3](./PERFORMANCE_BENCHMARK.zh-CN.md#3-docker-4c4g-linux-原生-epoll-全档位压测tier-09--2c2g-公平对照) for all 54 tiers including per-round raw QPS arrays, P90/P95/P99/Max, Heap, and GC counts.

| Tier | Scenario | Concurrency (c) | Median QPS (`EL=false` / `EL=true`) | P50 / P99 (ms) | Throughput (MB/s) | 2xx / Errors | GW RSS / CPU% |
| --- | --- | ---: | --- | --- | ---: | --- | --- |
| **T0** | Direct Upstream Baseline (Small JSON) | 16 / 32 / 64 / 128 | **57,623 / 59,928 / 60,385 / 49,772** | P50 0.25–0.49 / P99 0.70–2.55 | 6.36–7.72 | 100% 2xx / 0 | — |
| **T1** | 4C/4G 0-Plugin Pass-Through (`c=32 / 64`) | 32 / 64 | `EL=false`: **52,913 / 55,786**<br>`EL=true`: **47,165 / 48,531** | P50 0.49–0.72 / P99 1.75–2.98 | 4.95–5.85 | 100% 2xx / 0 | 1,166–1,171 MiB |
| **T2** | 4C/4G 5-Plugin Prod Chain (`c=32 / 64`) | 32 / 64 | `EL=false`: **56,733 / 39,800**<br>`EL=true`: **28,977 / 39,764** | P50 0.50–0.74 / P99 1.66–4.10 | 2.87–5.63 | 100% 2xx / 0 | 1,172–1,181 MiB |
| **T3** | 4C/4G 7-Plugin WAF+JWT+W3C (`c=32 / 64`) | 32 / 64 | `EL=false`: **50,367 / 46,780**<br>`EL=true`: **47,512 / 47,067** | P50 0.53–0.73 / P99 1.78–3.00 | 4.68–5.04 | 100% 2xx / 0 | 1,185–1,196 MiB |
| **T4** | 4C/4G 1,000 Radix Routes hitting #1000 `:id` | 32 | `EL=false`: **45,584** / `EL=true`: **53,865** | P50 0.56 / 0.50; P99 2.01 / 1.68 | 4.78 / 5.65 | 100% 2xx / 0 | 1,178 / 1,165 MiB |
| **T5-TLS** | 4C/4G Inbound HTTPS/TLS Proxy | 32 | `EL=false`: **32,318** / `EL=true`: **38,295** | P50 0.63 / 0.64; P99 3.48 / 2.29 | 3.39 / 4.02 | 100% 2xx / 0 | 1,193 / 1,190 MiB (CPU 115%) |
| **T5-H2C** | 4C/4G End-to-End `h2c://` Multiplex | 32 | `EL=false`: **37,419** / `EL=true`: **36,026** | P50 0.75 / 0.74; P99 2.34 / 2.35 | 0.89 / 0.86 | 100% 2xx / 0 | 1,209 / 1,204 MiB |
| **T5-gRPC** | 4C/4G End-to-End `grpc://` (`grpc-status:0`) | 32 | `EL=false`: **33,903** / `EL=true`: **28,460** | P50 0.83 / 0.92; P99 2.65 / 3.25 | 1.00 / 0.84 | 100% 2xx / 0 | 1,215 / 1,207 MiB |
| **T6** | 4C/4G ReDoS 1,910B Adversarial WAF | 32 | `EL=false`: **37,202** / `EL=true`: **36,650** | P50 0.65 / 0.75; P99 2.29 / 2.67 | 3.90 / 3.84 | 100% 2xx / 0 | 1,217 / 1,208 MiB |
| **T7** | 4C/4G `mock-response` Short-Circuit (`c=32 / 64`) | 32 / 64 | `EL=false`: **60,647 / 64,281**<br>`EL=true`: **61,997 / 58,573** | P50 0.36–0.51 / P99 1.14–1.81 | 4.58–5.03 | 100% 2xx / 0 | 1,208–1,217 MiB |
| **T8-GET** | 4C/4G Streaming GET 256K / 1M / 4M | 20 | **20,134 / 6,871 / 1,371** (**77.5% / 88.1% / 78.6%** of direct) | P50 0.9 / 2.4 / 9.9 | **5,034 / 6,870 / 5,483** | 100% 2xx / 0 | 1,218–1,252 MiB (CPU **268–339%**) |
| **T8-POST** | 4C/4G Streaming POST 256K / 1M / 4M | 20 | **8,638 / 2,648 / 859** (**54.6% / 48.9% / 62.5%** of direct) | P50 1.6 / 4.4 / 13.8 | **2,160 / 2,648 / 3,436** | 100% 2xx / 0 | 1,250–1,251 MiB (CPU **250–410%**) |
| **T9** | Built-in Java vs Docker Python TCP Runner | 16 / 32 | Java: **35,326 / 47,665**<br>Python: **24,237 / 19,333** | Java P50 0.42/0.58<br>Py P50 0.57/1.32 | 4.55–6.14 / 2.53–3.17 | Py 99.985% 2xx (see §2.2) | GW 1,278 MiB / Py 11.0 MiB |
| **2C/2G** | **2C/2G 0-Plugin `hey` 15s (vs 6,800)** | 50 | `EL=false`: **37,879** (**5.57×**)<br>`EL=true`: **41,940** (**6.17×**) | P50 0.80 / 0.80<br>P99 5.20 / 3.30 | 0.40 / 0.44 | 568k / 629k 2xx, 0 err | **624 MiB** (CPU **188% / 133%**) |

### 2.2 Anomaly Disclosure & Sampling Caveats

1. **Tier 9 Python TCP Runner minor 4xx rate (0.015%)**: Out of 54 tiers, **52 tiers achieved 100.000% 2xx (0 4xx / 0 5xx / 0 errors)**. Across 60,000 total requests in Tier 9 Python TCP Runner (`T9-P16` `[4,0,0]` and `T9-P32` `[1,2,2]`), 9 requests returned 4xx (0 5xx, 0 connection errors), matching an increase of 12 (including warmup) in `gateway_errors.routeUnmatched` on `/_manage/metrics`. Root-cause inspection located a non-`volatile` field `private RouteConfig route;` at `GatewayRequestContext.java:128`, creating a tiny cross-thread visibility window on ARM64 during `ext-plugin-pre-req` handoff (`rover-biz-*` → `rover-ext-plugin-*`) where `UpstreamSelectFilter:59` can observe `null` and return 404.
2. **`docker stats` CPU sampling & pre-touched RSS**: Short 40k-request `roverctl` bursts finish in ~0.7s on 4C/4G Epoll, so 1s-interval `docker stats` samples fall into the idle window (~0.2%). Every sustained >1s workload (Tier 8 12s streaming: 250%–410%, 2C/2G 15s `hey`: 188%/133%, TLS: 115%) captured true saturated CPU%. Container RSS includes `-XX:+AlwaysPreTouch` pre-touched heap pages (1 GiB on 4C/4G, 512 MiB on 2C/2G); 4 MB streaming load adds **< 90 MiB** RSS over idle baseline.

---

## 3. Summary of 7 Core Optimization Changes

The jump from historical 2C/2G 6,800 QPS to current 2C/2G 37.9k–41.9k QPS and 4C/4G 55.8k–64.3k QPS is driven by 7 core data-plane optimizations (full Before/After code diffs in [PERFORMANCE_BENCHMARK.zh-CN.md §4](./PERFORMANCE_BENCHMARK.zh-CN.md#4-核心性能优化关键代码前后对比7-项核心改动)):

| # | Commit | Key Change | Impact & Root Cause |
| --- | --- | --- | --- |
| **1** | `3dd888f` | Bundled default `INFO` `logback.xml` with `io.netty` / `com.zaxxer.hikari` set to `WARN` | Eliminated fallback synchronous `DEBUG` stdout logging in shaded jars (**+2.3–2.5× QPS**) |
| **2** | `a3fe619` | Lock-free `FinalResponseWindow` (immutable `SecondBucket` swap + `LongAdder` + O(1) bit-op buckets) & `LongAdder` inflight counter | Removed per-request `synchronized (slot)` serialization and `AtomicInteger` cache-line bouncing |
| **3** | `0520305`, `dea3047` | Per-connection `InboundRequestStall` deadline slot + lazy `GatewayRequestContext` collections + `workerThreads=0` auto-clamped to `[2, 16]` | Eliminated tens of thousands of per-request EventLoop timer nodes and empty collection allocations |
| **4** | `e564db8`, `dea3047` | Lock-free single-EventLoop `EventLoopChannelPool` + `UpstreamTimeoutWheel` + `ParsedTarget` + single-shot empty-body outbound write | Replaced `FixedChannelPool` Future overhead, `URI.create` regex parsing, and double header copy |
| **5** | `d639d57` | Explicit `FullHttpRequest` release & `HttpRequest` consumption guard in `GatewayHttpServerHandler` | Eliminated direct-memory leak warnings and RSS creep under high concurrency |
| **6** | `e695dc3`, `60904b0`, `1468a17` | $O(L)$ `RadixRouteMatcher` + linear Aho-Corasick anti-ReDoS WAF + pre-compiled `CompiledRoutePluginChain` | Flat scaling at 1,000 routes (53.9k/73.0k QPS), zero ReDoS stalls on 1,910B payloads, `+0.736 µs/req` for 5 plugins |
| **7** | `af288f2`, `962f499` | `CleartextHttp2Detector` + `NettyHttp2OutboundPool` / `NettyHttp2ProxyClient` | Same-port HTTP/1.1 + `h2`/`h2c` + `grpc`/`grpcs` multiplexing, bidirectional streaming, and trailers |

---

## 4. Current Protocol & Outbound Capabilities

- The default Netty outbound client (`rover.gateway.proxy.outbound: netty`) **natively supports** `http://`, `https://` (TLS/SNI & custom CA trust), `ws://`, `wss://`, HTTP/2 (`h2://`, `h2c://`), and gRPC (`grpc://`, `grpcs://`), paired with native inbound TLS/SNI and ALPN `h2` / `http/1.1` negotiation.
- The legacy JDK `HttpClient` outbound path (`rover.gateway.proxy.outbound: jdk`) is kept strictly for HTTP/1.1 / `https://` rollback and A/B comparison; it does **not** support HTTP/2 or gRPC and runs at significantly lower throughput.

---

## 5. Historical Archive (2026-08 Local Docker Desktop 2C/2G Baseline)

> Preserved as a historical record of the earliest 6 optimization waves (2026-08-24 to 2026-08-26, Apple Silicon Mac, Docker Desktop `perf-fair` 2C/2G, `hey`). For current capacity references, use §1–§2 above.

### 5.1 Early Six Waves (`GET /api/hello`, 2C/2G)

| Wave | Change | Steady c=50 (success QPS / errors) | High load c=100 (success QPS / errors) | Takeaway |
| --- | --- | --- | --- | --- |
| 1 | Stream upstream responses (JDK outbound) | ~**2,576→2,088 (−19%)**, all 200 | ~**1,795→2,347 (+31%)**; 503 **~90%→2%** | Cut 4 MB memory 55%–65%; fewer overload 503s |
| 2 | Config-time static upstream snapshot | Retention **11.97%→12.13%** (~2,025→2,215) | — | Hot-reload correctness; no QPS lift |
| 3 | Observability off + constant headers + early EventLoop test | Retention **12.13%→12.53%** (~2,215→2,138) | Early EventLoop test: 503 **~2%→12%** | Still bottlenecked by JDK outbound |
| 4 | Switch outbound to Netty (`outbound: netty`) | ~**2,100→6,800 (~3.2×)**; vs direct **12%→40%**; all 200 | Success ~**8,830**; 503 ~**5.6%** | Broke the historical 12% JDK-outbound ceiling |
| 5 | Remove inbound `HttpObjectAggregator`; pipe request body | ~**6,610**, all 200; 4 MB POST memory ~302 MiB | Success ~**8,300–8,400**; 503 ~**4%** | >60% lower 4 MB POST memory vs JDK (~790 MiB) |
| 6 | Default `ioTransport=auto` (container Epoll) vs pinned NIO | Median **6,190→6,405 (+3.5%)**, all 200 | Success **7,544→8,003**; 503 **7.6%→6.4%** | Confirmed automatic Linux Epoll selection |

### 5.2 Early Large-Body Samples (2026-08-25, 2C/2G, c=20)

- **GET `/api/payload` (256 KB / 1 MB / 4 MB)**: `918 / 228 / 70 QPS`; 4 MB Gateway memory dropped from `~1.2 GiB` (buffered) → `~440 MiB` (wave 1) → `~278 MiB` (wave 5).
- **POST `/api/ingest` (256 KB / 1 MB / 4 MB)**: `808 / 239 / 66 QPS` (`66% / 84% / 78%` of direct), memory `267 / 267 / 302 MiB`.
- Compare with current 4C/4G Linux Epoll streaming (§2.1 Tier 8): GET reaches **20,134 / 6,871 / 1,371 QPS (5.03 / 6.87 / 5.48 GB/s)** and POST reaches **8,638 / 2,648 / 859 QPS (2.16 / 2.65 / 3.44 GB/s)** with `< 90 MiB` RSS delta at 4 MB.

---

## 6. Producing Credible Benchmarks in Your Environment

1. Keep raw output (`roverctl bench` / `hey`) and YAML config snapshots; run at least 3–5 rounds and report median plus per-round spread.
2. Collect CPU, container RSS, JVM heap, GC count, and active connections (`/_manage/metrics`) for Gateway, Nameserver, and upstream.
3. Verify startup logs for `ioTransport=epoll` (on Linux), `workerThreads`, `dispatchOnEventLoop`, and `INFO` log level.
4. Re-run on target Linux hosts rather than treating local desktop VM numbers as production SLA, and never mix non-2xx responses into successful throughput.
5. Follow step-by-step instructions in [Benchmark Guide](./benchmark-guide.md) and tuning checklists in [Performance Tuning & Troubleshooting](./troubleshooting-performance.md).
