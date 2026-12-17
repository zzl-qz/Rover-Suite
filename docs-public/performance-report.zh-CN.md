# 性能报告与压测总览

> **完整三代 54 档实测明细、Phase 3 企业特性与 Nginx 1v1 横评、Pass-3 JFR 极限 CPU 归因与逐行代码对比请见**：[Rover Gateway Netty 数据面性能基准与生产调优指南](./PERFORMANCE_BENCHMARK.zh-CN.md)（重点推荐 [§5 Wave 1 + Wave 2 极致压榨实战](./PERFORMANCE_BENCHMARK.zh-CN.md#5-wave-1--wave-2-极致压榨实战三代实测对比--三轮-jfr-极限-cpu-归因--8-笔核心优化代码对照) 与 [§6 Phase 3 性能桂冠与 Nginx 1v1 横评](./PERFORMANCE_BENCHMARK.zh-CN.md#6-phase-3-性能桂冠与企业级全功能真机压测boringssl--netty-uds--企业插件开销--zgc-vs-g1gc--rover-vs-nginx-1v1-同机横评)）。  
> **关联文档**：[性能测试指南](./benchmark-guide.zh-CN.md) · [性能调优与排障](./troubleshooting-performance.zh-CN.md) · [English Version](./performance-report.md)

---

## 1. 核心结论一览

Rover-Suite 不做脱离环境的“通用 QPS 承诺”——吞吐始终取决于 CPU 核数、JDK 版本、容器 cgroup 限额、传输层（Linux Epoll / macOS KQueue）、路由与插件配置以及上游耗时。本文汇总 **Phase 3 (`5471275`) BoringSSL + Netty UDS + 企业插件开销 + ZGC + Nginx 1.31.11 1v1 同机横评**、**Wave 2 (`f7bfebc`) Docker 4C/4G & 2C/2G Linux 原生 Epoll 全档位实测与 Pass-3 JFR 极限归因**、**原生宿主机跨进程 A–H 矩阵** 以及 **2026-08 历史演进基线**，便于按档位做容量评估与性能归因。

### 1.1 跨越式演进：从历史 2C/2G 基线到 Phase 3 (`5471275`)

| 阶段 / 拓扑 | 环境与口径 | 吞吐（QPS） | 中位延迟 P50 | 相对历史 6,800 QPS | 关键里程碑 |
| --- | --- | ---: | ---: | ---: | --- |
| **历史早期（2026-08）** | Docker 2C/2G，`c=50` `hey`，JDK `HttpClient` 出站 | ~2,100 | ~14.0 ms | 0.31× | 响应流式回写降 4MB 内存 55%–65% |
| **历史 Netty 初版（2026-08）** | Docker 2C/2G，`c=50` `hey`，Netty 出站初版 | ~6,800 | ~5.6 ms | 1.00× | 切换 Netty 出站 + 入站流式管道 |
| **Linux Epoll 基线（2026-12，`1d36c40`）** | Docker 2C/2G（`c=50` `hey`）/ 4C/4G（54 档 × 3 轮） | 2C: **37.9k–41.9k**<br>4C: **55.8k**（0 插件） | **0.50–0.80 ms** | **5.57×–6.17×** | 默认 `INFO` 日志 + 无锁指标/连接池/时间轮 |
| **Wave 2 (`f7bfebc`) 2C/2G** | Docker 2C/2G Linux Epoll，`c=50`（`roverctl` / `hey` 15s） | 最高 **49,523 QPS**（`2C-RF`）<br>`hey` 15s: **35.1k–35.6k**（CPU **105%**） | **0.61–0.80 ms** | **最高 7.3×** | GC 次数降 **-41.5% / -45.7%**（70→38），`2C-HT` CPU 133%→**105%**，**100.000% 2xx** |
| **Wave 2 (`f7bfebc`) 4C/4G 稳态与 54 档** | Docker 4C/4G Linux Epoll，15s 稳态 + 54 档 × 3 轮 | **59,557**（0 插件，**98.6%** 直连）<br>**50.9k–54.4k**（7+1 插件）<br>**55,392**（`h2c`）/ **49,822**（`grpc`）<br>**65,461**（`mock-response`） | **0.44–0.91 ms** | — | **54/54 档 100.000% 2xx（0 错误）**；4MB POST **4.52–4.98 GB/s（92.7%–98.8% 直连）**；1MB GET **6.98 GB/s**；Rover 代码 CPU 仅 **1.2%–8.0%** |
| **Phase 3 (`5471275`) 企业能力与 Nginx 1v1** | Docker 4C/4G Linux Epoll + BoringSSL（30 场景 × 3 轮，0 错误） | **4,247.5 hs/s** TLS 1.3 握手（**+87.1%**）<br>**43.1k–46.0k** BoringSSL TLS<br>**50.8k vs 46.8k** Nginx H1（**+8.5%**） | **0.55–0.96 ms** | — | BoringSSL + mTLS、Lettuce Redis Lua **33.8k**、RS256 **43.1k 热 / 36.4k 冷 RSA-2048**、ZGC 最大 STW **40 µs**（170× 缩短）、1MB 流式 **6.66 vs 3.50 GB/s**（**+90.3%**） |
| **原生跨进程（2026-12）** | macOS 18C 原生 KQueue（非 Docker） | **72,492**（透传）/ **147,813**（短路）<br>**54,889**（`rover-rust-runner` 真 UDS） | **0.21–0.55 ms** | — | 原生 `KQueueDomainSocketChannel` 真 UDS **+71.3%** vs Rust TCP（`32.0k`），达原生 0 插件的 **82.8%** |

---

## 2. Phase 3 (`5471275`) 企业级能力、BoringSSL、ZGC 与 Nginx 1.31.11 1v1 横评

全部 30 组场景均在独占零噪音模式下串行执行（每档 **3 轮取中位数**，**0 错误**）。Docker 4C/4G Linux Epoll（`maven:3.9-eclipse-temurin-25`，`--cpus=4 --memory=4g`，`-Xms1g -Xmx1g -XX:+AlwaysPreTouch -XX:MaxDirectMemorySize=1g`）与宿主机 macOS 原生 KQueue（仅矩阵 B2）严格分栏、绝不混标。

### 2.1 企业特性与原生传输层核心压测汇总

| 矩阵 | 场景与运行环境 | 3 轮中位实测 | 对比与诚实说明 |
| --- | --- | --- | --- |
| **A (BoringSSL)** | 新建 TLS 1.3 全握手（`c=16`, 10s, 0% 复用，Docker 4C/4G） | **4,247.5 hs/s**，P99 **8.34 ms**，CPU **171.2%** | 对比 JDK `SSLEngine`（`2,270.4 hs/s`，P99 `22.89 ms`，CPU `224.9%`）：**+87.1% 握手、-63.6% P99、-23.9% CPU**；已校验 `sslProvider=OPENSSL, openSslAvailable=true` |
| **A (BoringSSL)** | TLS 1.3 Keep-Alive 代理（`c=32`, 15s, `EL=true`, Docker 4C/4G） | **43,127.5 QPS**（P50 `0.61 ms`，P99 `2.31 ms`，CPU `158.4%`） | 矩阵 E 稳态达 **45,961.3 QPS**（P99 `2.06 ms`）；`EL=false` 11B 极小包 15s 稳态 `30.97k` 略低于 JDK `35.38k`（业务线程切换+JNI 边界抖动），TLS 入口建议开启 `EL=true` |
| **B1 (Docker 4C/4G Epoll)** | Netty EventLoop `ExtPluginClient` → Python TCP（`c=32`, 15s / 10k） | **27,954.5 QPS**（15s，P99 `3.69 ms`）/ **25,174.3 QPS**（`roverctl` 10k） | 较旧版 JDK Selector 客户端（Wave 1 `23.3k` / Wave 2 `19.7k`）提升 **+7.9% ~ +27.6%**，单轮 419k 请求 **0 错误** |
| **B2 (macOS 宿主机 KQueue，非 Docker)** | Netty `KQueueDomainSocketChannel` 真 UDS → `rover-rust-runner`（`c=32`, 15s） | **54,888.5 QPS**（P50 `0.55 ms`，P99 `1.45 ms`） | 对比同机 Rust TCP（`32,040.9 QPS`，P99 `4.73 ms`）**+71.3% QPS / -69.4% P99**，达原生 0 插件（`66,301.8`）的 **82.8%**；与 Docker 4C/4G 严格分栏 |
| **C1 (异步访问日志)** | 异步结构化 JSONL 真写盘 ON vs OFF（`c=32`, 15s, `sampleRate=1.0`, Docker 4C/4G） | **40,107.6** vs **50,247.4 QPS**（`-20.2%`，P50 `+0.10 ms`） | 磁盘实测精确 **2,116,121 / 2,116,121** 行（`589.27 MB`），**`dropped = 0`** |
| **C2 (流式压缩)** | `response-compress`（`gzip` L6 压缩 6KB JSON，`c=32`, 15s, Docker 4C/4G） | **30,380.1** vs **45,144.8 QPS**（`-32.7%`，P99 `3.57 ms`） | `6,076 B → 645 B`（**节省 89.38% / 9.42×**），出口流量 `264.74 → 22.66 MB/s`；**明确仅支持 `gzip` / `deflate`**（不含 `brotli`/`zstd`） |
| **C3 (代理缓存)** | 1KB JSON 直连 vs 内存 HIT vs Redis 7.4 Lettuce HIT（`c=32`, 15s, Docker 4C/4G） | 直连 **40,669.6** / 内存 **44,502.5** / Redis **39,546.6 QPS** | 内存 HIT **+9.4% QPS、-24.3% CPU**；真 Docker Redis 7.4.11（`io.lettuce:lettuce-core:6.3.2.RELEASE`）HIT **39.5k QPS** |
| **C4 (分布式限流)** | 本地无锁 GCRA vs Redis 7.4 Lettuce Lua（`c=32`, 15s, Docker 4C/4G） | 本地 **46,427.9** / Redis Lua **33,792.4 QPS**（`-27.2%`） | P50 `+0.27 ms`（`0.58 → 0.85 ms`）；Redis 实证 `1,731,726` 次 `EVALSHA`（`9.00 µs/次`） |
| **C5 (JWT RS256 双口径)** | 热令牌 100% 命中 vs 20,000 唯一令牌 0% 命中纯 RSA-2048（`c=32`, 15s, Docker 4C/4G） | 热缓存 **43,131.6 QPS** / 冷请求纯 RSA-2048 **36,405.4 QPS** | `20,000 >> 4,096` 环形缓存彻底击穿，全量真 `SHA256withRSA` 2048-bit 验签上限 **36.4k/s**（CPU `304.9%`，0 错误） |
| **D (ZGC vs G1GC)** | `c=256` × 20ms 慢上游（20s，`-Xlog:gc*`，Docker 4C/4G） | ZGC **10,761.6** vs G1 **10,827.4 QPS**（差值 `0.6%`） | ZGC 最大 STW **`0.040 ms`（40 µs）** vs G1 **`6.788 ms`**（**170× 缩短**；总 STW **-97.4%**：`1.215 ms` vs `46.286 ms`），CPU 更低（`50.4%` vs `54.3%`） |

### 2.2 同机 Docker 4C/4G 1v1 公平横评：Rover Gateway vs Nginx (`nginx/1.31.11`)

同为 `--cpus=4 --memory=4g`、同网桥/上游/TLS 证书/压测客户端；Nginx 开启 `worker_processes 4; use epoll; worker_connections 4096; access_log off; keepalive 128; proxy_http_version 1.1; proxy_set_header Connection ""; proxy_buffering off;` 及 `ssl_session_cache shared:SSL:20m`。

| 对比维度（Docker 4C/4G Epoll） | Rover Gateway (Netty Epoll + BoringSSL) | Nginx 1.31.11 (4 Workers Epoll + OpenSSL) | 诚实胜负判定 |
| --- | --- | --- | --- |
| **E1 HTTP/1.1 透传 (`c=64`, 15s)** | **50,787.7 QPS**，P50 `0.71 ms`，P99 **`2.82 ms`**，CPU `224.1%`，RSS `1,175.5 MiB` | 46,822.4 QPS，P50 `0.72 ms`，P99 `3.36 ms`，CPU **`136.5%`**，RSS **`15.6 MiB`** | **Rover 胜 QPS（`+8.5%`）与 P99（`-16.1%`）**；**Nginx 胜 CPU 与内存 RSS（小 `75×`）** |
| **E2 HTTPS/TLS 1.3 代理 (`c=32`, 15s)** | 45,961.3 QPS，P50 `0.59 ms`，P99 **`2.06 ms`**，CPU `216.2%`，RSS `1,182.7 MiB` | **47,359.8 QPS**，P50 **`0.55 ms`**，P99 `2.11 ms`，CPU **`145.3%`**，RSS **`14.2 MiB`** | **Nginx 胜 QPS（`+3.1%`）、P50、CPU 与 RSS（小 `83×`）**；**Rover 达 Nginx OpenSSL TLS 吞吐的 `97.0%`** 且 P99 更紧 |
| **E3 1MB 流式 GET (`c=20`, 12s)** | **6,659.8 QPS / 6.50 GiB/s**，P50 **`2.30 ms`**，P99 **`6.70 ms`**，CPU **`228.3%`**，RSS `1,197.1 MiB` | 3,500.5 QPS / 3.42 GiB/s，P50 `4.90 ms`，P99 `14.60 ms`，CPU `340.4%`，RSS **`13.2 MiB`** | **Rover 胜带宽（`+90.3%`）、P99（`-54.1%`）与 CPU（`-32.9%`）**（Netty 64KB 池化直接缓冲 vs Nginx `proxy_buffering off` 默认 4KB/8KB）；**Nginx 胜 RSS（小 `90×`）** |

> **Stage 3A 全真多容器 E2E 验证**：压测前已完成 6 大零 Mock 真实容器/进程套件 100% 通过（真 `redis:7.4-alpine`、真 `postgres:16-alpine` 双 GW `LISTEN/NOTIFY` + Admin HA `kill -9` 抢主、真 Linux ARM64 BoringSSL + mTLS + gzip/deflate、真 HTTP OIDC/JWKS `kid-v2` 轮转、真 Netty HTTP/2 gRPC 转码、真 `rover-rust-runner` UDS），并现场捕获修复 2 个真实生产 Bug（`27c28fe` 嵌入式 `storage.path` 派生；`5471275` `dispatchOnEventLoop: false` 下经 `InboundBodyPipe` 的流式请求体校验/WAF/gRPC 封装）。

---

## 3. Wave 2 (`f7bfebc`) Docker 4C/4G + 2C/2G Linux Epoll 54 档与 JFR 总览

- **源码与构建产物**：`master@f7bfebc`（在 `1d36c40` 基础上累计完成 Wave 1 + Wave 2 共 8 笔极限性能优化提交，**1,298/1,298 单测全绿 + 0 Checkstyle**），`rover-gateway-bootstrap/target/app.jar`，启动日志强制核验 **`ioTransport=epoll, workerThreads=4`**。
- **容器与 JVM**：`maven:3.9-eclipse-temurin-25`（Ubuntu 24.04.5 LTS glibc, `linux/arm64`, Temurin 25.0.4.1 LTS）+ `pilot-state-ui-linux:latest`（Python 3.11.2）；独立隔离网桥 `rover-bench-net`，Upstream `--cpus=4 --memory=2g`（Netty Epoll 8 workers），Gateway 4C/4G（`-Xms1g -Xmx1g -XX:+UseG1GC -XX:MaxGCPauseMillis=20 -XX:+AlwaysPreTouch -XX:MaxDirectMemorySize=1g -Dio.netty.allocator.type=pooled -Dio.netty.leakDetection.level=disabled`）与 2C/2G（`-Xms512m -Xmx512m -XX:MaxDirectMemorySize=512m`）。
- **总体规模与零错战绩**：**全部 54/54 档 × 3 轮 = 162 轮 100.000% 2xx（0 4xx / 0 5xx / 0 连接错误）**——含 Tier 9 Python TCP Runner **60,000/60,000 全绿**——叠加 7 组 15s 稳态长压 JFR 审计。全套累计 GC 次数全面腰斩（`EL=false` **95 → 45，-52.6%**；2C `EL=true` **70 → 38，-45.7%**）。

### 3.1 Wave 2 核心场景总览（15s 稳态长压 + 54 档 3 轮中位数）

> 完整三代（`1d36c40` → `365a79b` → `f7bfebc`）54 档全量对比表与 Pass-3 JFR 详表见 [PERFORMANCE_BENCHMARK.zh-CN.md §5](./PERFORMANCE_BENCHMARK.zh-CN.md#5-wave-1--wave-2-极致压榨实战三代实测对比--三轮-jfr-极限-cpu-归因--8-笔核心优化代码对照)。

| 档位 / 负载 | 并发 c | Wave 2 吞吐 / QPS | 延迟与资源效率 | Baseline → Wave 2 累计收益 | 稳定性 |
| --- | ---: | --- | --- | --- | --- |
| **T1 0 插件透传**（15s 稳态，`EL=true`） | 64 | **59,557 QPS**（直连 **98.6%**） | GW CPU **157.6%**，分配 **385 MB/s**，7 锁(0.55ms) | CPU **-20.9%**（较 ELF -36.1%）、分配 **-41.1%**、锁 **-98.4%**、GC 9→6 | 100.000% 2xx |
| **T2 5 插件生产链**（54 档中位） | 32 / 64 | `EL=false`: **51,121 / 48,372**<br>`EL=true`: **50,862 / 47,414** | P50 0.54–0.70 ms / P99 1.83–2.81 ms | `T2-T32` **+75.5%**，`T2-F64` **+21.5%** | 100.000% 2xx |
| **T3 7+1 插件 WAF+JWT+W3C**（15s 稳态，`EL=true`） | 32 | **50,867 ~ 54,430 QPS** *(W2 / W1 稳态)* | GW CPU **163.7%**，分配 **562 MB/s**，10 锁(1.14ms) | CPU **-34.3%**、分配 **-51.6%**、锁 **-98.8%**、GC 13→6，8 插件合计 `<1.6%` CPU | 100.000% 2xx |
| **T4 1,000 Radix 路由命中 #1000 `:id`**（54 档） | 32 | `EL=true`: **50,840 QPS** | P50 0.50 ms / P99 1.81 ms | 1,000 路由 $O(L)$ 无退化，RSS 1,176 MiB | 100.000% 2xx |
| **T5-H2C 端到端 `h2c://`**（15s 稳态） | 32 | `EL=true`: **55,392 QPS**<br>`EL=false`: **54,030 QPS** | P99 **1.57–1.59 ms**，CPU **181.3% / 231.2%** | 较 54 档基线 **+44.4%~+53.8%**，分配 **-85.9%**，Pipeline 锁 **13,838→0** | 100.000% 2xx |
| **T5-gRPC 端到端 `grpc://`**（15s 稳态） | 32 | `EL=false`: **49,822 QPS**<br>`EL=true`: **48,388 QPS** | P99 **1.70–1.85 ms**，CPU **271.2% / 203.3%** | 较 54 档基线 **+47.0%~+70.0%**，分配 **-77.2%**，Pipeline 锁 **9,137→0** | 100.000% 2xx |
| **T5-TLS 入站 HTTPS/TLS**（54 档 / R1 稳态） | 32 | 54 档 **31.1k**（`EL=false`，W1 **35.3k**）；稳态 **42.2k** | P50 0.71 ms / P99 2.87 ms | 纯 JDK `SSLEngineImpl`；可选引入 `netty-tcnative-boringssl-static` 提速 +10%~20% | 100.000% 2xx |
| **T6 ReDoS 1,910B 对抗载荷 WAF**（54 档） | 32 | `EL=false`: **37,388 QPS** | P50 0.73 ms / P99 2.83 ms | 紧凑 `char[]` Aho-Corasick DFA，0 回溯阻塞 | 100.000% 2xx |
| **T7 `mock-response` 短路极限**（54 档） | 64 | `EL=false`: **65,461 QPS** | P50 0.49 ms / P99 1.71 ms | 较基线 +1.8%，GC 40→27 | 100.000% 2xx |
| **T8 大包流式 GET 1MB / 4MB**（54 档） | 20 | 1MB: **6,978 QPS（6.98 GB/s）**<br>4MB: **1,603 QPS（6.41 GB/s）** | 1MB CPU **221%**（-33%）<br>4MB CPU **179%**（**-47.2%**） | 4MB GET **+17.0%** QPS（直连 93.0%），RSS 1,205–1,237 MiB | 100.000% 2xx |
| **T8 大包流式 POST 4MB**（15s 稳态） | 20 | `EL=false`: **1,130 QPS（4.52 GB/s，92.7% 直连）**<br>`EL=true`（W1）: **1,245 QPS（4.98 GB/s，98.8% 直连）** | `EL=false` CPU **238.6%**（54 档 **197%**，**-52.0%**），分配 **32.1 MB/s**，**0 GC** | 分配降 **78×**（2,494→32.1 MB/s），锁降 **1,365×**（879→0.64 ms），**0 GC** | 100.000% 2xx |
| **T9 内置 Java vs Python TCP Runner**（54 档） | 16 / 32 | Java: **32.8k / 31.4k**（W1 45.0k）<br>Python: **18.1k / 19.7k**（W1 23.3k） | Py P50 0.76 / 1.18 ms；Py RSS 11.0 MiB | **基线 0.015% 4xx 已根治清零**：**60,000/60,000 = 100.000% 2xx** | **100.000% 2xx** |
| **2C/2G 公平对照**（`c=50` 对标旧版 6,800） | 50 | `2C-RF`: **49,523 QPS（7.3×）**<br>`2C-HT` 15s `hey`: **35,594 QPS**（CPU **105%**） | P50 **0.61–0.80 ms**，P99 **2.88–3.30 ms** | `2C-RF` 较基线 **+24.3%**，`2C-HT` CPU **133%→105%**，GC **70→38** | 100.000% 2xx |

### 3.2 Pass-3 JFR 极限 CPU 归因与口径透明说明

1. **业务源码侧已触及硬天花板（Rover 自研代码仅占总 CPU `1.21%–8.04%`）**：
   - 基于 JDK 25 `jdk.CPUTimeSample`（POSIX SIGPROF 真实 CPU 采样，含 JNI 与内核 syscall），全链路 **92%–99% CPU 已被 Linux 内核（`33.9%–88.8%`）、Netty 编解码/多路复用（`8.2%–49.1%`）与 JDK Runtime（`1.8%–13.0%`）占据**：
     - `T1 0-Plugin`（59.6k QPS）：内核 **61.01%** | Netty **22.54%** | JDK **10.33%** | **Rover `6.12%`**
     - `T3 7+1-Plugin + W3C`（50.9k QPS）：内核 **55.26%** | Netty **26.09%** | JDK **10.62%** | **Rover `8.04%`** *（8 插件合计 `<1.6%`）*
     - `T8 4MB POST EL=false`（4.52 GB/s）：内核 **88.79%** | Netty **8.19%** | JDK **1.82%** | **Rover `1.21%`**
     - `T5 h2c://`（54.0k–55.4k）与 `grpc://`（48.4k–49.8k）：内核 **33.9%–37.4%** | Netty H2 **44.0%–49.1%** | JDK **10.5%–13.0%** | **Rover `5.19%–6.87%`**
   - **原生 BoringSSL 已在 Phase 3 默认内置激活**：`io.netty:netty-tcnative-boringssl-static:2.0.69.Final` 已自动生效（`sslProvider=OPENSSL`），实测实现 **+87.1% TLS 1.3 新建握手**与 **43.1k–46.0k QPS** TLS 长连接吞吐（见 §2.1）。
2. **Tier 9 Python TCP Runner 基线 0.015% 4xx 已根治清零**：基线轮次定位的 `GatewayRequestContext.route` 非 `volatile` 跨线程可见性边界已于 Wave 1 (`63446a8`) 修复并补齐并发单测，Wave 1 与 Wave 2 连续两代验收均实现 **60,000/60,000 = 100.000% 2xx（0 4xx / 0 5xx / 0 错误）**；Phase 3 进一步将 `ExtPluginClient` 迁移至 Netty EventLoop 非阻塞 TCP/UDS（Docker Python TCP `27,954.5 QPS`；macOS 宿主机 Rust UDS `54,888.5 QPS`）。
3. **短突发桥接抖动与 15s 稳态长压口径**：40k 短突发请求在 4C/4G Epoll 下仅 ~0.7s 即结束，偶发 1~3.5s 虚拟网桥 TCP SYN 毛刺；15s 稳态长压（见上表及 [§5.1](./PERFORMANCE_BENCHMARK.zh-CN.md#51-三代-15s-稳态长压核心突破零建连抖动真实吞吐--cpu--分配--锁争用)）真实反映满载吞吐与 `docker stats` CPU%。容器 RSS 含 `-XX:+AlwaysPreTouch` 预触达堆页（4C/4G `1,163–1,253 MiB`，2C/2G `621–624 MiB`）。

---

## 4. 核心性能优化波次汇总

### 4.1 基础数据面重构（7 项核心改动，`3dd888f`..`962f499`）

完整逐行 Before/After 代码对比见 [PERFORMANCE_BENCHMARK.zh-CN.md §4](./PERFORMANCE_BENCHMARK.zh-CN.md#4-核心性能优化关键代码前后对比7-项核心改动)：

| 编号 | 提交 | 核心改动 | 性能收益与根因 |
| --- | --- | --- | --- |
| **1** | `3dd888f` | 内置默认 `INFO` 级别 `logback.xml`，`io.netty` / `com.zaxxer.hikari` 降噪为 `WARN` | 消除 shaded jar 缺省 `DEBUG` 同步 stdout 刷写，吞吐直接 **+2.3–2.5×** |
| **2** | `a3fe619` | `FinalResponseWindow` 秒桶 `volatile` 不可变切换 + `LongAdder` + O(1) 位运算分桶；`MetricsRegistry.inflightRequests` 改 `LongAdder` | 消除高并发每请求 `synchronized (slot)` 与 `AtomicInteger` cache-line 乒乓 |
| **3** | `0520305`、`dea3047` | `InboundRequestStall` 连接级截止时间戳替代每请求 `ScheduledFuture`；`GatewayRequestContext` 集合懒分配；`workerThreads` 默认 `0` 自动收敛 `[2, 16]` | 消除每秒数万定时堆节点与空态集合分配，避免高核数 2×CPU 过度抢占 |
| **4** | `e564db8`、`dea3047` | 单 EventLoop 无锁 `EventLoopChannelPool` + `UpstreamTimeoutWheel` O(1) 时间轮 + `ParsedTarget` + 空 Body 一次直发 | 替代 `FixedChannelPool` 同步开销、`URI.create` 正则与二次头拷贝 |
| **5** | `d639d57` | `GatewayHttpServerHandler` 显式释放 `FullHttpRequest` 原帧与 `HttpRequest` 消费守卫 | 杜绝高并发堆外直接内存泄漏与 RSS 持续爬升 |
| **6** | `e695dc3`、`60904b0`、`1468a17` | `RadixRouteMatcher` $O(L)$ 前缀树 + Aho-Corasick 线性防 ReDoS WAF + `CompiledRoutePluginChain` 编译态插件链 | 1,000 路由零退化，1,910B ReDoS 对抗 0 阻塞，5 插件纯 CPU 开销仅 `+0.736 µs/req` |
| **7** | `af288f2`、`962f499` | `CleartextHttp2Detector` + `NettyHttp2OutboundPool` / `NettyHttp2ProxyClient` | 同端口原生支持 HTTP/1.1 + `h2`/`h2c` + `grpc`/`grpcs` 端到端多路复用与双向流/Trailers |

### 4.2 Wave 1 + Wave 2 JFR 驱动极致压榨（8 笔提交，`f7cce32`..`f7bfebc`）

完整代码对比与三轮 JFR 实锤见 [PERFORMANCE_BENCHMARK.zh-CN.md §5.4](./PERFORMANCE_BENCHMARK.zh-CN.md#54-wave-1--wave-2-八笔核心优化提交关键代码对照f7cce32f7bfebc)：

| 波次 | 提交 | 核心改动 | 实测 JFR / 压测收益 |
| --- | --- | --- | --- |
| **W1-1** | `f7cce32` | 分片无锁准入闸门 `StripedPermitGate`、`FastThreadLocal` `RequestIds`、无锁限流与指标 | 彻底消除全局 AQS `Semaphore` 与 CAS 乒乓，锁争用降 **98.4%–99.1%** |
| **W1-2** | `9d435ba` | 有界 JWT 验签缓存 + 流式 `JsonParser`、紧凑 `char[]` WAF DFA、EventLoop 安全外部插件 RPC | JWT CPU 降 **25×**、分配降 **150×**；`T3` 7+1 插件稳态飙至 **54.4k QPS** |
| **W1-3** | `63446a8` | `GatewayRequestContext` 跨线程字段 `volatile`、`InboundBodyPipe` 锁外排空、CAS 槽位归属、Socket/TLS 调优 | **Tier 9 Python Runner 4xx 彻底清零（60,000/60,000 100% 2xx）**；4MB POST 分配降 **52×**、锁降 **149×** |
| **W1-4** | `8dcf6c7` | 消除热路径 eager URL 脱敏与冗余 `nanoTime`、Radix / `UpstreamSelector` / W3C 零分配热路径 | 消除每请求字符串与集合抖动，全套 GC 减半 |
| **W1-5** | `365a79b` | 1 MiB / 4 MiB H2 流控窗口、`@Sharable` 编解码器复用、缓存 H2 `Bootstrap`、单次 flush 合并 | `h2c` 分配降 **82.7%**（2,261→392 MB/s），稳态 QPS 43.9k→50.7k |
| **W2-1** | `d11a95e` | 两级直接映射 `ParsedTarget` 无锁缓存（2,048 URL + 512 权威段槽）+ 预编译 `AsciiString` 头值 | 302 MB `tryFastParse` 与 `writeAsciiCharSequence` 彻底掉出 JFR Top 25 |
| **W2-2** | `d75556d` | 出站直通 `Http2Frame`（绕过 HTTP/1 编解码与 `toLowercaseMap`）+ 共享零分配子流 `RecvByteBufAllocator` | 消灭 **3.44 GB** `toLowercaseMap`，Allocator 分配降 **34×**，`h2c` **55.4k** / `grpc` **49.8k** |
| **W2-3** | `f7bfebc` | `GatewayHttpServerHandler` 常驻 EventLoop（`EL=false` 仅过滤链/管理 API 投递 `bizGroup`，body 留守 EventLoop）、`withValidation(false)`、`voidPromise()`、6 个热点强类型上下文槽位 | 消灭 H2 `EL=false` **13,838 / 9,137 次 Pipeline 锁（归 0）**；4MB POST 分配降 **78×** / 锁降 **1,365×** / **0 GC**；`HeaderEntry` 降 **78.7%** |

---

## 5. 协议与出站能力现状

- 默认出站 `rover.gateway.proxy.outbound: netty` **已全面原生支持** `http://`、`https://`（含出站 TLS/SNI、自定义 CA 信任链与出站 mTLS）、`ws://`、`wss://`、HTTP/2（`h2://`、`h2c://`）以及 gRPC（`grpc://`、`grpcs://`），并支持入站原生 BoringSSL TLS/SNI、入站 mTLS（`NONE`/`OPTIONAL`/`REQUIRE`）与 ALPN `h2` / `http/1.1` 协商。
- 旧版 JDK `HttpClient` 出站（`rover.gateway.proxy.outbound: jdk`）仅保留用于 HTTP/1.1 与 `https://` 的兼容回滚及 A/B 对比，**不支持 HTTP/2 与 gRPC**，吞吐显著低于 Netty 出站。

---

## 6. 历史演进存档（2026-08 本地 Docker Desktop 2C/2G 基线）

> 以下记录为 **2026-08-24 ~ 2026-08-26** 早期优化阶段的原始参考样本（同一台 Apple Silicon Mac、Docker Desktop、`perf-fair` 2C/2G、`hey`），保留用于追溯各波次改动对小包与大包路径的历史贡献。最新数据请以上方 §1–§3 为准。

### 6.1 早期六波次演进汇总（`GET /api/hello`，2C/2G）

| 波次 | 改了什么 | 稳态 c=50（成功 QPS / 错误） | 高压 c=100（成功 QPS / 错误） | 阶段结论 |
| --- | --- | --- | --- | --- |
| 第一波 | 上游响应改流式回写（出站仍是 JDK） | 约 **2,576→2,088（−19%）**，全 200 | 约 **1,795→2,347（+31%）**；503 **约 90%→2%** | 降大包内存 55%–65%，大幅减少高压 503 |
| 第二波 | 静态上游改配置期快照 | 保留率 **11.97%→12.13%**（约 2,025→2,215） | — | 对齐热更新正确性，不抬 QPS |
| 第三波 | 关观测 + hop-by-hop 常量 + EventLoop 早期试验 | 保留率 **12.13%→12.53%**（约 2,215→2,138） | EventLoop 早期试验：503 **约 2%→12%** | 当时瓶颈仍在 JDK 出站 |
| 第四波 | 出站切换 Netty（`outbound: netty`） | 约 **2,100→6,800（约 3.2×）**；直连保留 **12%→40%**；全 200 | 成功约 **8,830**；503 约 **5.6%** | 早期阶段突破 JDK 出站 12% 天花板 |
| 第五波 | 入站移除 `HttpObjectAggregator`，请求体改流式管道 | 约 **6,610**，全 200；大包 POST 4MB 内存降至 ~302 MiB | 成功约 **8,300–8,400**；503 约 **4%** | 大包 POST 内存比 JDK 出站（~790 MiB）降低超 60% |
| 第六波 | 默认 `ioTransport=auto`（容器自动选 Epoll）对比强制 NIO | 中位 **6,190→6,405（+3.5%）**，全 200 | 成功中位 **7,544→8,003**；503 **7.6%→6.4%** | 验证容器内自动激活 Linux 原生 Epoll |

### 6.2 早期大包对比（2026-08-25，2C/2G，c=20）

- **GET `/api/payload`（256 KB / 1 MB / 4 MB）**：QPS `918 / 228 / 70`，4 MB 内存从整包 `~1.2 GiB` → 第一波流式 `~440 MiB` → 第五波 `~278 MiB`。
- **POST `/api/ingest`（256 KB / 1 MB / 4 MB）**：QPS `808 / 239 / 66`（相对直连 `66% / 84% / 78%`），内存 `267 / 267 / 302 MiB`。
- 对比当前 4C/4G Linux Epoll 实测（§2.2 & §3.1 Tier 8）：1MB / 4MB 大包流式 GET 已达 **6.66–6.98 / 6.41 GB/s**（4MB CPU **179%**），4MB POST 达 **4.52–4.98 GB/s（92.7%–98.8% 直连）**，**0 GC** 且满载 RSS 增量 `< 90 MiB`。

---

## 7. 如何构建你自己的可信压测报告

1. 保存每轮原始输出（`roverctl bench` / `hey`）与网关配置快照，至少运行 3–5 轮（容器网桥环境建议增加 15s 稳态长压）并报告中位数与原始波动区间。
2. 同步采集 Gateway、Nameserver 与上游的 CPU、容器 RSS、JVM Heap、GC 次数与活跃连接数（`/_manage/metrics`）。
3. 核验启动日志中的真实 `ioTransport`（Linux 确认 `epoll`）、`workerThreads`、`dispatchOnEventLoop` 与日志级别（`INFO`）。
4. 在目标 Linux 物理机或云主机复测容量上限，不直接用开发机数据作为生产 SLA；切勿将非 2xx 错误响应混入成功 QPS。
5. 详细操作步骤与脚本清单请参见 [性能测试指南](./benchmark-guide.zh-CN.md)，常见性能问题定位请参见 [性能调优与排障](./troubleshooting-performance.zh-CN.md)。
