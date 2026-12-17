# Performance Report and Benchmark Overview

> **Full 3-generation 54-tier raw data, Phase 3 enterprise + Nginx 1v1 benchmarks, Pass-3 JFR CPU attribution & code diffs**: See [PERFORMANCE_BENCHMARK.zh-CN.md](./PERFORMANCE_BENCHMARK.zh-CN.md) (including [§5 Wave 1 + Wave 2 Extreme Optimization](./PERFORMANCE_BENCHMARK.zh-CN.md#5-wave-1--wave-2-极致压榨实战三代实测对比--三轮-jfr-极限-cpu-归因--8-笔核心优化代码对照) and [§6 Phase 3 Benchmarks & Nginx 1v1](./PERFORMANCE_BENCHMARK.zh-CN.md#6-phase-3-性能桂冠与企业级全功能真机压测boringssl--netty-uds--企业插件开销--zgc-vs-g1gc--rover-vs-nginx-1v1-同机横评)).  
> **Related guides**: [Benchmark Guide](./benchmark-guide.md) · [Performance Tuning & Troubleshooting](./troubleshooting-performance.md) · [中文版](./performance-report.zh-CN.md)

---

## 1. Executive Summary

Rover-Suite does not claim a universal QPS number—real throughput depends on CPU cores, JDK version, container cgroup caps, I/O transport (Linux Epoll / macOS KQueue), route/plugin chain, and upstream latency. This report summarizes the **Phase 3 (`5471275`) enterprise + BoringSSL + UDS + ZGC + Nginx 1.31.11 1v1 benchmarks**, **Wave 2 (`f7bfebc`) Docker 4C/4G & 2C/2G Linux native Epoll benchmarks + Pass-3 JFR CPU attribution**, **native cross-process A–H matrix**, and **historical 2026-08 baseline evolution**.

### 1.1 Evolution Across Milestones (Historical 2C/2G → Phase 3 `5471275`)

| Era / Topology | Environment & Harness | Throughput / QPS | Median P50 | vs Historical 6,800 QPS | Key Milestone |
| --- | --- | ---: | ---: | ---: | --- |
| **Historical JDK era (2026-08)** | Docker 2C/2G, `c=50` `hey`, JDK `HttpClient` outbound | ~2,100 | ~14.0 ms | 0.31× | Streaming write-back cut 4 MB memory by 55%–65% |
| **Historical Netty v1 (2026-08)** | Docker 2C/2G, `c=50` `hey`, first Netty outbound | ~6,800 | ~5.6 ms | 1.00× | Netty outbound + inbound streaming body pipe |
| **Baseline Linux Epoll (2026-12, `1d36c40`)** | Docker 2C/2G (`c=50` `hey`) / 4C/4G (`54 tiers × 3 rounds`) | 2C: **37.9k–41.9k**<br>4C: **55.8k** (0-plugin) | **0.50–0.80 ms** | **5.57×–6.17×** | Default `INFO` logging + lock-free metrics/pool/wheel |
| **Wave 2 (`f7bfebc`) 2C/2G** | Docker 2C/2G Linux Epoll, `c=50` (`roverctl` / `hey` 15s) | Up to **49,523 QPS** (`2C-RF`)<br>`hey` 15s: **35.1k–35.6k** (CPU **105%**) | **0.61–0.80 ms** | **Up to 7.3×** | GC count cut **-41.5% / -45.7%** (70→38), `2C-HT` CPU 133%→**105%**, **100.000% 2xx** |
| **Wave 2 (`f7bfebc`) 4C/4G Steady-State & 54-Tier** | Docker 4C/4G Linux Epoll, 15s steady + 54 tiers × 3 rounds | **59,557** (0-plugin, **98.6%** direct)<br>**50.9k–54.4k** (7+1 plugins)<br>**55,392** (`h2c`) / **49,822** (`grpc`)<br>**65,461** (`mock-response`) | **0.44–0.91 ms** | — | **54/54 tiers 100.000% 2xx (0 errors)**; 4 MB POST **4.52–4.98 GB/s (92.7%–98.8% direct)**; 1 MB GET **6.98 GB/s**; Rover code CPU only **1.2%–8.0%** |
| **Phase 3 (`5471275`) Enterprise & Nginx 1v1** | Docker 4C/4G Linux Epoll + BoringSSL (`30 scenarios × 3 rounds`, 0 errors) | **4,247.5 hs/s** TLS 1.3 (**+87.1%**)<br>**43.1k–46.0k** BoringSSL TLS<br>**50.8k vs 46.8k** Nginx H1 (**+8.5%**) | **0.55–0.96 ms** | — | BoringSSL + mTLS, Lettuce Redis Lua **33.8k**, RS256 **43.1k hot / 36.4k cold RSA-2048**, ZGC max STW **40 µs** (170× shorter), 1 MB stream **6.66 vs 3.50 GB/s** (**+90.3%**) |
| **Native Cross-Process (2026-12)** | macOS 18C native KQueue (not Docker) | **72,492** (0-plugin) / **147,813** (mock)<br>**54,889** (`rover-rust-runner` UDS) | **0.21–0.55 ms** | — | Native `KQueueDomainSocketChannel` UDS **+71.3%** vs Rust TCP (`32.0k`), **82.8%** of native 0-plugin |

---

## 2. Phase 3 (`5471275`) Enterprise Capabilities, BoringSSL, ZGC & Nginx 1.31.11 1v1

All 30 scenarios ran serially in exclusive zero-noise mode (`3 rounds`, median reported, **0 errors**). Docker 4C/4G Linux Epoll (`maven:3.9-eclipse-temurin-25`, `--cpus=4 --memory=4g`, `-Xms1g -Xmx1g -XX:+AlwaysPreTouch -XX:MaxDirectMemorySize=1g`) and macOS native host KQueue (Matrix B2 only) are strictly separated below.

### 2.1 Headline Enterprise & Native Transport Benchmarks

| Matrix | Workload & Environment | Median Result (3 Rounds) | Key Comparison & Honest Notes |
| --- | --- | --- | --- |
| **A (BoringSSL)** | Fresh TLS 1.3 Full Handshake (`c=16`, 10s, 0% resumption, Docker 4C/4G) | **4,247.5 hs/s**, P99 **8.34 ms**, CPU **171.2%** | **+87.1% hs/s**, **-63.6% P99**, **-23.9% CPU** vs JDK `SSLEngine` (`2,270.4 hs/s`, P99 `22.89 ms`, CPU `224.9%`); `sslProvider=OPENSSL, openSslAvailable=true` verified |
| **A (BoringSSL)** | TLS 1.3 Keep-Alive (`c=32`, 15s, `EL=true`, Docker 4C/4G) | **43,127.5 QPS** (P50 `0.61 ms`, P99 `2.31 ms`, CPU `158.4%`) | Matrix E steady-state reached **45,961.3 QPS** (P99 `2.06 ms`); on tiny 11B payloads under `EL=false` 15s, `A1-OPENSSL-ELF` (`30.97k`) trailed JDK (`35.38k`) due to biz-hop + JNI variance (`EL=true` recommended for TLS) |
| **B1 (Docker 4C/4G Epoll)** | Netty EventLoop `ExtPluginClient` → Python TCP (`c=32`, 15s / 10k) | **27,954.5 QPS** (15s, P99 `3.69 ms`) / **25,174.3 QPS** (`roverctl` 10k) | **+7.9%–+27.6%** vs Wave 1 (`23.3k`) / Wave 2 (`19.7k`) old JDK Selector client; **0 errors** across 419k reqs/round |
| **B2 (macOS Host KQueue, non-Docker)** | Netty `KQueueDomainSocketChannel` Real UDS → `rover-rust-runner` (`c=32`, 15s) | **54,888.5 QPS** (P50 `0.55 ms`, P99 `1.45 ms`) | **+71.3% QPS / -69.4% P99** vs Rust TCP (`32,040.9 QPS`, P99 `4.73 ms`); **82.8%** of native 0-plugin (`66,301.8 QPS`). Strictly separated from Docker 4C/4G metrics |
| **C1 (Access Log)** | Async Structured JSONL File ON vs OFF (`c=32`, 15s, `sampleRate=1.0`, Docker 4C/4G) | **40,107.6** vs **50,247.4 QPS** (`-20.2%`, P50 `+0.10 ms`) | Exact **2,116,121 / 2,116,121** lines on disk (`589.27 MB`), **`dropped = 0`** |
| **C2 (Compression)** | `response-compress` (`gzip` L6 on 6 KB JSON, `c=32`, 15s, Docker 4C/4G) | **30,380.1** vs **45,144.8 QPS** (`-32.7%`, P99 `3.57 ms`) | `6,076 B → 645 B` (**89.38% saved / 9.42×**), egress `264.74 → 22.66 MB/s`. Supports **`gzip` / `deflate` only** (no `brotli`/`zstd`) |
| **C3 (Proxy Cache)** | 1 KB JSON Direct vs Memory HIT vs Redis 7.4 Lettuce HIT (`c=32`, 15s, Docker 4C/4G) | Direct **40,669.6** / Mem **44,502.5** / Redis **39,546.6 QPS** | Memory HIT **+9.4% QPS, -24.3% CPU**; Redis 7.4.11 (`io.lettuce:lettuce-core:6.3.2.RELEASE`) HIT **39.5k QPS** |
| **C4 (Rate Limit)** | Local GCRA vs Redis 7.4 Lettuce Lua (`c=32`, 15s, Docker 4C/4G) | Local **46,427.9** / Redis Lua **33,792.4 QPS** (`-27.2%`) | P50 `+0.27 ms` (`0.58 → 0.85 ms`); Redis verified `1,731,726` `EVALSHA` calls (`9.00 µs/call`) |
| **C5 (JWT RS256 Dual-Metric)** | Hot 100% Cache Hit vs Cold 20,000 Unique 0% Hit RSA-2048 (`c=32`, 15s, Docker 4C/4G) | Hot **43,131.6 QPS** / Cold RSA-2048 **36,405.4 QPS** | `20,000 >> 4,096` ring cache forces pure `SHA256withRSA` 2048-bit verification on every request (`304.9%` CPU, 0 errors) |
| **D (ZGC vs G1GC)** | `c=256` × 20 ms Slow Upstream (20s, `-Xlog:gc*`, Docker 4C/4G) | ZGC **10,761.6** vs G1 **10,827.4 QPS** (`0.6%` delta) | ZGC Max STW **`0.040 ms` (40 µs)** vs G1 **`6.788 ms`** (**170× shorter**; total STW **-97.4%**: `1.215 ms` vs `46.286 ms`); lower CPU (`50.4%` vs `54.3%`) |

### 2.2 Same-Machine Docker 4C/4G 1v1 Showdown: Rover Gateway vs Nginx (`nginx/1.31.11`)

Identical `--cpus=4 --memory=4g`, identical network, upstream, TLS cert, and clients; Nginx configured with `worker_processes 4; use epoll; worker_connections 4096; access_log off; keepalive 128; proxy_http_version 1.1; proxy_set_header Connection ""; proxy_buffering off;` and TLS session cache (`20m`).

| Dimension (Docker 4C/4G Epoll) | Rover Gateway (Netty Epoll + BoringSSL) | Nginx 1.31.11 (4 Workers Epoll + OpenSSL) | Honest Verdict |
| --- | --- | --- | --- |
| **E1 HTTP/1.1 Pass-Through (`c=64`, 15s)** | **50,787.7 QPS**, P50 `0.71 ms`, P99 **`2.82 ms`**, CPU `224.1%`, RSS `1,175.5 MiB` | 46,822.4 QPS, P50 `0.72 ms`, P99 `3.36 ms`, CPU **`136.5%`**, RSS **`15.6 MiB`** | **Rover wins QPS (`+8.5%`) & P99 (`-16.1%`)**; **Nginx wins CPU & RSS (`75×` smaller)** |
| **E2 HTTPS/TLS 1.3 Proxy (`c=32`, 15s)** | 45,961.3 QPS, P50 `0.59 ms`, P99 **`2.06 ms`**, CPU `216.2%`, RSS `1,182.7 MiB` | **47,359.8 QPS**, P50 **`0.55 ms`**, P99 `2.11 ms`, CPU **`145.3%`**, RSS **`14.2 MiB`** | **Nginx wins QPS (`+3.1%`), P50, CPU & RSS (`83×` smaller)**; **Rover reaches `97.0%` of Nginx OpenSSL TLS** with tighter P99 |
| **E3 1 MB Streaming GET (`c=20`, 12s)** | **6,659.8 QPS / 6.50 GiB/s**, P50 **`2.30 ms`**, P99 **`6.70 ms`**, CPU **`228.3%`**, RSS `1,197.1 MiB` | 3,500.5 QPS / 3.42 GiB/s, P50 `4.90 ms`, P99 `14.60 ms`, CPU `340.4%`, RSS **`13.2 MiB`** | **Rover wins throughput (`+90.3%`), P99 (`-54.1%`) & CPU (`-32.9%`)** (Netty 64 KB pooled direct buffers vs Nginx unbuffered default 4 KB/8 KB); **Nginx wins RSS (`90×` smaller)** |

> **Stage 3A Real Multi-Container E2E Verification**: Before Phase 3 benchmarking, 6 zero-mock suites passed 100% against real Docker `redis:7.4-alpine`, `postgres:16-alpine`, Linux ARM64 Temurin 25 (BoringSSL + mTLS + gzip/deflate), HTTP OIDC/JWKS rotation (`kid-v2`), Netty HTTP/2 gRPC transcode, and `rover-rust-runner` UDS—catching and fixing 2 production bugs on-site (`27c28fe` embedded `storage.path` derivation; `5471275` streaming body inspection via `InboundBodyPipe` under `dispatchOnEventLoop: false`).

---

## 3. Wave 2 (`f7bfebc`) Docker 4C/4G + 2C/2G Linux Epoll 54-Tier & JFR Summary

- **Build under test**: `master@f7bfebc` (8 cumulative Wave 1 + Wave 2 optimization commits on top of `1d36c40`, **1,298/1,298 unit tests passing, 0 Checkstyle violations**), `rover-gateway-bootstrap/target/app.jar`, startup log verified **`ioTransport=epoll, workerThreads=4`**.
- **Containers & JVM**: `maven:3.9-eclipse-temurin-25` (Ubuntu 24.04.5 LTS glibc, `linux/arm64`, Temurin 25.0.4.1 LTS) + `pilot-state-ui-linux:latest` (Python 3.11.2) on isolated bridge `rover-bench-net`; Upstream `--cpus=4 --memory=2g` (Netty Epoll 8 workers); Gateway 4C/4G (`-Xms1g -Xmx1g -XX:+UseG1GC -XX:MaxGCPauseMillis=20 -XX:+AlwaysPreTouch -XX:MaxDirectMemorySize=1g -Dio.netty.allocator.type=pooled -Dio.netty.leakDetection.level=disabled`) and 2C/2G (`-Xms512m -Xmx512m -XX:MaxDirectMemorySize=512m`).
- **Scope & Reliability**: **54/54 tiers × 3 rounds = 162 rounds achieved 100.000% 2xx (0 4xx / 0 5xx / 0 connection errors)** — including Tier 9 Python TCP Runner (**60,000/60,000 = 100.000% 2xx**) — plus 7 × 15s sustained JFR steady-state runs. Cumulative GC counts dropped by roughly half across the suite (`EL=false` **95 → 45, -52.6%**; 2C `EL=true` **70 → 38, -45.7%**).

### 3.1 Wave 2 Core Scenarios (15s Steady-State + 54-Tier 3-Round Medians)

> See [PERFORMANCE_BENCHMARK.zh-CN.md §5](./PERFORMANCE_BENCHMARK.zh-CN.md#5-wave-1--wave-2-极致压榨实战三代实测对比--三轮-jfr-极限-cpu-归因--8-笔核心优化代码对照) for the complete 3-generation (`1d36c40` → `365a79b` → `f7bfebc`) 54-tier comparison table and Pass-3 JFR breakdowns.

| Tier / Workload | Concurrency | Wave 2 QPS / Throughput | Latency / Efficiency | Baseline → Wave 2 Gain | Reliability |
| --- | ---: | --- | --- | --- | --- |
| **T1 0-Plugin Pass-Through** (15s steady, `EL=true`) | 64 | **59,557 QPS** (**98.6%** of direct) | GW CPU **157.6%**, alloc **385 MB/s**, 7 locks (0.55 ms) | CPU **-20.9%** (-36.1% vs ELF), alloc **-41.1%**, locks **-98.4%**, GC 9→6 | 100.000% 2xx |
| **T2 5-Plugin Prod Chain** (54-tier median) | 32 / 64 | `EL=false`: **51,121 / 48,372**<br>`EL=true`: **50,862 / 47,414** | P50 0.54–0.70 ms / P99 1.83–2.81 ms | `T2-T32` **+75.5%**, `T2-F64` **+21.5%** | 100.000% 2xx |
| **T3 7+1-Plugin WAF+JWT+W3C** (15s steady, `EL=true`) | 32 | **50,867 ~ 54,430 QPS** *(W2 / W1 steady)* | GW CPU **163.7%**, alloc **562 MB/s**, 10 locks (1.14 ms) | CPU **-34.3%**, alloc **-51.6%**, locks **-98.8%**, GC 13→6, 8 plugins `<1.6%` CPU | 100.000% 2xx |
| **T4 1,000 Radix Routes #1000 `:id`** (54-tier) | 32 | `EL=true`: **50,840 QPS** | P50 0.50 ms / P99 1.81 ms | Flat $O(L)$ scaling at 1,000 routes, RSS 1,176 MiB | 100.000% 2xx |
| **T5-H2C End-to-End `h2c://`** (15s steady) | 32 | `EL=true`: **55,392 QPS**<br>`EL=false`: **54,030 QPS** | P99 **1.57–1.59 ms**, CPU **181.3% / 231.2%** | **+44.4%~+53.8%** vs 54-tier baseline, alloc **-85.9%**, Pipeline locks **13,838→0** | 100.000% 2xx |
| **T5-gRPC End-to-End `grpc://`** (15s steady) | 32 | `EL=false`: **49,822 QPS**<br>`EL=true`: **48,388 QPS** | P99 **1.70–1.85 ms**, CPU **271.2% / 203.3%** | **+47.0%~+70.0%** vs 54-tier baseline, alloc **-77.2%**, Pipeline locks **9,137→0** | 100.000% 2xx |
| **T5-TLS Inbound HTTPS/TLS** (54-tier / R1 steady) | 32 | 54-tier: **31.1k** (`EL=false`, W1 **35.3k**); steady **42.2k** | P50 0.71 ms / P99 2.87 ms | Pure JDK `SSLEngineImpl`; optional `netty-tcnative-boringssl-static` yields +10–20% | 100.000% 2xx |
| **T6 ReDoS 1,910B Adversarial WAF** (54-tier) | 32 | `EL=false`: **37,388 QPS** | P50 0.73 ms / P99 2.83 ms | Compact `char[]` Aho-Corasick DFA, zero backtracking stalls | 100.000% 2xx |
| **T7 `mock-response` Short-Circuit** (54-tier) | 64 | `EL=false`: **65,461 QPS** | P50 0.49 ms / P99 1.71 ms | +1.8% vs baseline, GC 40→27 | 100.000% 2xx |
| **T8 Streaming GET 1 MB / 4 MB** (54-tier) | 20 | 1 MB: **6,978 QPS (6.98 GB/s)**<br>4 MB: **1,603 QPS (6.41 GB/s)** | 1 MB CPU **221%** (-33%)<br>4 MB CPU **179%** (**-47.2%**) | 4 MB GET **+17.0%** QPS (93.0% of direct), RSS 1,205–1,237 MiB | 100.000% 2xx |
| **T8 Streaming POST 4 MB** (15s steady) | 20 | `EL=false`: **1,130 QPS (4.52 GB/s, 92.7% direct)**<br>`EL=true` (W1): **1,245 QPS (4.98 GB/s, 98.8% direct)** | `EL=false` CPU **238.6%** (54-tier **197%**, **-52.0%**), alloc **32.1 MB/s**, **0 GC** | Alloc **-78×** (2,494→32.1 MB/s), locks **-1,365×** (879→0.64 ms), **0 GC** | 100.000% 2xx |
| **T9 Built-in Java vs Python TCP Runner** (54-tier) | 16 / 32 | Java: **32.8k / 31.4k** (W1 45.0k)<br>Python: **18.1k / 19.7k** (W1 23.3k) | Py P50 0.76 / 1.18 ms; Py RSS 11.0 MiB | **Baseline 0.015% 4xx eliminated**: **60,000/60,000 = 100.000% 2xx** | **100.000% 2xx** |
| **2C/2G Fair Match** (`c=50` vs legacy 6,800 QPS) | 50 | `2C-RF`: **49,523 QPS (7.3×)**<br>`2C-HT` 15s `hey`: **35,594 QPS** (CPU **105%**) | P50 **0.61–0.80 ms**, P99 **2.88–3.30 ms** | `2C-RF` **+24.3%** vs baseline, `2C-HT` CPU **133%→105%**, GC **70→38** | 100.000% 2xx |

### 3.2 Pass-3 JFR CPU Ceiling Proof & Operational Notes

1. **Rover business code has hit the hard diminishing-returns ceiling (`1.21%–8.04%` of total CPU)**:
   - Under JDK 25 `jdk.CPUTimeSample` (POSIX SIGPROF true CPU time including JNI/kernel syscalls), **92%–99% of CPU is spent in the Linux kernel (`33.9%–88.8%`), Netty codecs/multiplexing (`8.2%–49.1%`), and JDK runtime (`1.8%–13.0%`)**:
     - `T1 0-Plugin` (59.6k QPS): Kernel **61.01%** | Netty **22.54%** | JDK **10.33%** | **Rover `6.12%`**
     - `T3 7+1-Plugin + W3C` (50.9k QPS): Kernel **55.26%** | Netty **26.09%** | JDK **10.62%** | **Rover `8.04%`** *(all 8 plugins combined `<1.6%`)*
     - `T8 4 MB POST EL=false` (4.52 GB/s): Kernel **88.79%** | Netty **8.19%** | JDK **1.82%** | **Rover `1.21%`**
     - `T5 h2c://` (54.0k–55.4k) & `grpc://` (48.4k–49.8k): Kernel **33.9%–37.4%** | Netty H2 **44.0%–49.1%** | JDK **10.5%–13.0%** | **Rover `5.19%–6.87%`**
   - **Native BoringSSL now bundled by default (Phase 3)**: `io.netty:netty-tcnative-boringssl-static:2.0.69.Final` is now built in and active automatically (`sslProvider=OPENSSL`), delivering the verified **+87.1% fresh TLS 1.3 handshake** and **43.1k–46.0k QPS** sustained TLS proxy throughput in §2.1.
2. **Tier 9 Python TCP Runner 0.015% 4xx fully resolved**: The non-`volatile` `GatewayRequestContext.route` cross-thread visibility edge identified in baseline (`1d36c40`) was fixed in Wave 1 (`63446a8`). Both Wave 1 (`365a79b`) and Wave 2 (`f7bfebc`) verified **60,000/60,000 = 100.000% 2xx (0 4xx / 0 5xx / 0 errors)**, and Phase 3 migrated `ExtPluginClient` to Netty EventLoop non-blocking TCP/UDS (`27,954.5 QPS` Docker Python TCP; `54,888.5 QPS` macOS native Rust UDS).
3. **Short-burst bridge jitter vs sustained steady-state**: 40k-request bursts complete in ~0.7s on 4C/4G Linux Epoll and occasionally hit 1–3.5s virtual bridge TCP SYN stalls; sustained 15s runs (tables above and [§5.1](./PERFORMANCE_BENCHMARK.zh-CN.md#51-三代-15s-稳态长压核心突破零建连抖动真实吞吐--cpu--分配--锁争用)) reflect true steady-state capacity and accurate `docker stats` CPU%. Container RSS includes `-XX:+AlwaysPreTouch` pre-touched heap pages (`1,163–1,253 MiB` on 4C/4G, `621–624 MiB` on 2C/2G).

---

## 4. Summary of Core Optimization Waves

### 4.1 Foundation Data-Plane Optimizations (7 Core Changes, `3dd888f`..`962f499`)

Full Before/After code diffs in [PERFORMANCE_BENCHMARK.zh-CN.md §4](./PERFORMANCE_BENCHMARK.zh-CN.md#4-核心性能优化关键代码前后对比7-项核心改动):

| # | Commit | Key Change | Impact & Root Cause |
| --- | --- | --- | --- |
| **1** | `3dd888f` | Bundled default `INFO` `logback.xml` (`io.netty` / `com.zaxxer.hikari` at `WARN`) | Eliminated fallback synchronous `DEBUG` stdout logging (**+2.3–2.5× QPS**) |
| **2** | `a3fe619` | Lock-free `FinalResponseWindow` (`SecondBucket` swap + `LongAdder` + O(1) bit-op buckets) & `LongAdder` inflight counter | Removed per-request `synchronized (slot)` serialization and `AtomicInteger` cache-line bouncing |
| **3** | `0520305`, `dea3047` | Per-connection `InboundRequestStall` deadline slot + lazy `GatewayRequestContext` collections + `workerThreads=0` clamped to `[2, 16]` | Eliminated tens of thousands of per-request EventLoop timer nodes and empty collection allocations |
| **4** | `e564db8`, `dea3047` | Lock-free single-EventLoop `EventLoopChannelPool` + `UpstreamTimeoutWheel` + `ParsedTarget` + single-shot empty-body write | Replaced `FixedChannelPool` Future overhead, `URI.create` regex parsing, and double header copy |
| **5** | `d639d57` | Explicit `FullHttpRequest` release & `HttpRequest` consumption guard in `GatewayHttpServerHandler` | Eliminated direct-memory leak warnings and RSS creep under high concurrency |
| **6** | `e695dc3`, `60904b0`, `1468a17` | $O(L)$ `RadixRouteMatcher` + linear Aho-Corasick anti-ReDoS WAF + pre-compiled `CompiledRoutePluginChain` | Flat scaling at 1,000 routes, zero ReDoS stalls, `+0.736 µs/req` for 5 plugins |
| **7** | `af288f2`, `962f499` | `CleartextHttp2Detector` + `NettyHttp2OutboundPool` / `NettyHttp2ProxyClient` | Same-port HTTP/1.1 + `h2`/`h2c` + `grpc`/`grpcs` multiplexing, bidirectional streaming, and trailers |

### 4.2 Wave 1 + Wave 2 Extreme JFR-Driven Optimizations (8 Commits, `f7cce32`..`f7bfebc`)

Full code diffs and JFR before/after proofs in [PERFORMANCE_BENCHMARK.zh-CN.md §5.4](./PERFORMANCE_BENCHMARK.zh-CN.md#54-wave-1--wave-2-八笔核心优化提交关键代码对照f7cce32f7bfebc):

| Wave | Commit | Key Change | Measured JFR / Benchmark Impact |
| --- | --- | --- | --- |
| **W1-1** | `f7cce32` | Striped lock-free `StripedPermitGate`, `FastThreadLocal` `RequestIds`, lock-free rate limiters & metrics | Eliminated global AQS `Semaphore` / CAS bouncing; lock contention down **98.4%–99.1%** |
| **W1-2** | `9d435ba` | Bounded JWT verified-signature cache + streaming `JsonParser`, compact `char[]` WAF DFA, EventLoop-safe ext-plugin RPC | JWT CPU **-25×**, alloc **-150×**; `T3` 7+1 plugins steady up to **54.4k QPS** |
| **W1-3** | `63446a8` | `volatile` `GatewayRequestContext` cross-thread fields, lock-free `InboundBodyPipe` drain, CAS keep-alive slot release, socket/TLS tuning | **Tier 9 Python Runner 4xx → 0 (60,000/60,000 100% 2xx)**; 4 MB POST alloc **-52×**, locks **-149×** |
| **W1-4** | `8dcf6c7` | Eliminated eager URL redaction & redundant `nanoTime`, zero-alloc Radix/UpstreamSelector/W3C hot paths | Cut per-request string/collection churn; contributed to suite-wide GC halving |
| **W1-5** | `365a79b` | 1 MiB/4 MiB H2 flow windows, `@Sharable` server codec, cached H2 `Bootstrap`, single-flush frames | `h2c` alloc **-82.7%** (2,261→392 MB/s), steady QPS 43.9k→50.7k |
| **W2-1** | `d11a95e` | 2-level direct-mapped `ParsedTarget` cache (2,048 URL + 512 authority slots) & precompiled `AsciiString` header values | Eliminated 302 MB `tryFastParse` & `writeAsciiCharSequence` from JFR Top 25 |
| **W2-2** | `d75556d` | Outbound direct `Http2Frame` streaming (bypass HTTP/1 codec & `toLowercaseMap`) + shared zero-alloc stream `RecvByteBufAllocator` | Eliminated **3.44 GB** `toLowercaseMap`, allocator alloc **-34×**, `h2c` **55.4k** / `grpc` **49.8k** |
| **W2-3** | `f7bfebc` | EventLoop-resident `GatewayHttpServerHandler` (body chunks stay on EventLoop even when `EL=false`), `withValidation(false)`, `voidPromise()`, typed hot context slots | Eliminated **13,838 / 9,137** H2 Pipeline locks (**→0**); 4 MB POST alloc **-78×** / locks **-1,365×** / **0 GC**; `HeaderEntry` **-78.7%** |

---

## 5. Current Protocol & Outbound Capabilities

- The default Netty outbound client (`rover.gateway.proxy.outbound: netty`) **natively supports** `http://`, `https://` (TLS/SNI, custom CA trust & outbound mTLS), `ws://`, `wss://`, HTTP/2 (`h2://`, `h2c://`), and gRPC (`grpc://`, `grpcs://`), paired with native BoringSSL inbound TLS/SNI, inbound mTLS (`NONE`/`OPTIONAL`/`REQUIRE`), and ALPN `h2` / `http/1.1` negotiation.
- The legacy JDK `HttpClient` outbound path (`rover.gateway.proxy.outbound: jdk`) is kept strictly for HTTP/1.1 / `https://` rollback and A/B comparison; it does **not** support HTTP/2 or gRPC and runs at significantly lower throughput.

---

## 6. Historical Archive (2026-08 Local Docker Desktop 2C/2G Baseline)

> Preserved as a historical record of the earliest 6 optimization waves (2026-08-24 to 2026-08-26, Apple Silicon Mac, Docker Desktop `perf-fair` 2C/2G, `hey`). For current capacity references, use §1–§3 above.

### 6.1 Early Six Waves (`GET /api/hello`, 2C/2G)

| Wave | Change | Steady c=50 (success QPS / errors) | High load c=100 (success QPS / errors) | Takeaway |
| --- | --- | --- | --- | --- |
| 1 | Stream upstream responses (JDK outbound) | ~**2,576→2,088 (−19%)**, all 200 | ~**1,795→2,347 (+31%)**; 503 **~90%→2%** | Cut 4 MB memory 55%–65%; fewer overload 503s |
| 2 | Config-time static upstream snapshot | Retention **11.97%→12.13%** (~2,025→2,215) | — | Hot-reload correctness; no QPS lift |
| 3 | Observability off + constant headers + early EventLoop test | Retention **12.13%→12.53%** (~2,215→2,138) | Early EventLoop test: 503 **~2%→12%** | Still bottlenecked by JDK outbound |
| 4 | Switch outbound to Netty (`outbound: netty`) | ~**2,100→6,800 (~3.2×)**; vs direct **12%→40%**; all 200 | Success ~**8,830**; 503 ~**5.6%** | Broke the historical 12% JDK-outbound ceiling |
| 5 | Remove inbound `HttpObjectAggregator`; pipe request body | ~**6,610**, all 200; 4 MB POST memory ~302 MiB | Success ~**8,300–8,400**; 503 ~**4%** | >60% lower 4 MB POST memory vs JDK (~790 MiB) |
| 6 | Default `ioTransport=auto` (container Epoll) vs pinned NIO | Median **6,190→6,405 (+3.5%)**, all 200 | Success **7,544→8,003**; 503 **7.6%→6.4%** | Confirmed automatic Linux Epoll selection |

### 6.2 Early Large-Body Samples (2026-08-25, 2C/2G, c=20)

- **GET `/api/payload` (256 KB / 1 MB / 4 MB)**: `918 / 228 / 70 QPS`; 4 MB Gateway memory dropped from `~1.2 GiB` (buffered) → `~440 MiB` (wave 1) → `~278 MiB` (wave 5).
- **POST `/api/ingest` (256 KB / 1 MB / 4 MB)**: `808 / 239 / 66 QPS` (`66% / 84% / 78%` of direct), memory `267 / 267 / 302 MiB`.
- Compare with current 4C/4G Linux Epoll streaming (§2.2 & §3.1 Tier 8): 1 MB / 4 MB GET reaches **6.66–6.98 / 6.41 GB/s** (4 MB CPU **179%**) and 4 MB POST reaches **4.52–4.98 GB/s (92.7%–98.8% of direct)** with **0 GC** and `< 90 MiB` RSS delta.

---

## 7. Producing Credible Benchmarks in Your Environment

1. Keep raw output (`roverctl bench` / `hey`) and YAML config snapshots; run at least 3–5 rounds (plus 15s steady-state runs for container bridges) and report median plus per-round spread.
2. Collect CPU, container RSS, JVM heap, GC count, and active connections (`/_manage/metrics`) for Gateway, Nameserver, and upstream.
3. Verify startup logs for `ioTransport=epoll` (on Linux), `workerThreads`, `dispatchOnEventLoop`, and `INFO` log level.
4. Re-run on target Linux hosts rather than treating local desktop VM numbers as production SLA, and never mix non-2xx responses into successful throughput.
5. Follow step-by-step instructions in [Benchmark Guide](./benchmark-guide.md) and tuning checklists in [Performance Tuning & Troubleshooting](./troubleshooting-performance.md).
