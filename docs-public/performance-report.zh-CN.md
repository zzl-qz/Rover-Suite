# 性能报告与压测总览

> **完整基准与代码对比请见**：[Rover Gateway Netty 数据面性能基准与生产调优指南](./PERFORMANCE_BENCHMARK.zh-CN.md)（包含全部 54 档 × 3 轮明细表、原生 macOS A–H 矩阵与 7 项核心优化完整前后代码对比）。  
> **关联文档**：[性能测试指南](./benchmark-guide.zh-CN.md) · [性能调优与排障](./troubleshooting-performance.zh-CN.md) · [English Version](./performance-report.md)

---

## 1. 核心结论一览

Rover-Suite 不做脱离环境的“通用 QPS 承诺”——吞吐始终取决于 CPU 核数、JDK 版本、容器 cgroup 限额、传输层（Linux Epoll / macOS KQueue）、路由与插件配置以及上游耗时。本文汇总 **2026-12 最新实测（Docker 4C/4G & 2C/2G Linux 原生 Epoll 全档位 + 原生宿主机跨进程 A–H）** 以及 **2026-08 历史演进基线**，便于按档位做容量评估与性能归因。

### 1.1 跨越式演进：从历史 2C/2G 基线到最新实测

| 阶段 / 拓扑 | 环境与口径 | 小包稳态吞吐（QPS） | 中位延迟 P50 | 相对历史 6,800 QPS | 关键里程碑 |
| --- | --- | ---: | ---: | ---: | --- |
| **历史早期（2026-08）** | Docker 2C/2G，`c=50` `hey`，JDK `HttpClient` 出站 | ~2,100 | ~14.0 ms | 0.31× | 响应流式回写降 4MB 内存 55%–65% |
| **历史 Netty 初版（2026-08）** | Docker 2C/2G，`c=50` `hey`，Netty 出站初版 | ~6,800 | ~5.6 ms | 1.00× | 切换 Netty 出站 + 入站流式管道 |
| **当前 2C/2G 公平对照（2026-12）** | Docker 2C/2G Linux Epoll，`c=50` `hey` 15s，`EL=false` | **37,879.0** | **0.80 ms** | **5.57×** | 默认 `INFO` 日志 + 无锁指标/连接池/时间轮，568,221 次请求 100% 2xx |
| **当前 2C/2G 公平对照（2026-12）** | Docker 2C/2G Linux Epoll，`c=50` `hey` 15s，`EL=true` | **41,940.0** | **0.80 ms** | **6.17×** | 同口径 P99 `3.30 ms`，629,149 次请求 100% 2xx，容器 RSS `624 MiB` |
| **当前 4C/4G 全档位（2026-12）** | Docker 4C/4G Linux Epoll，54 档 × 3 轮 = 162 轮 | **55,786**（透传）/ **64,281**（短路） | **0.36–0.69 ms** | — | 1MB 流式 GET **6.87 GB/s**（直连 88.1%），4MB 流式 POST **3.44 GB/s** |
| **当前原生跨进程（2026-12）** | macOS 18C 原生 KQueue，`roverctl bench c=32` | **72,492**（透传）/ **147,813**（短路） | **0.21–0.46 ms** | — | 7 插件安全可观测链 **67,992 QPS / P99 0.61 ms** |

---

## 2. 最新 Docker 4C/4G + 2C/2G Linux 原生 Epoll 全档位总览（2026-12-17）

- **源码与构建产物**：`master@03a0ecd`，`rover-gateway-bootstrap/target/app.jar`（30 MB），启动日志强制核验 **`ioTransport=epoll, workerThreads=4`**。
- **容器与 JVM**：`maven:3.9-eclipse-temurin-25`（Ubuntu 24.04.5 LTS glibc, `linux/arm64`, Temurin 25.0.4.1 LTS）+ `pilot-state-ui-linux:latest`（Python 3.11.2）；独立隔离网桥 `rover-bench-net`，Upstream `--cpus=4 --memory=2g`（Netty Epoll 8 workers），Gateway 4C/4G（`-Xms1g -Xmx1g -XX:+UseG1GC -XX:MaxGCPauseMillis=20 -XX:+AlwaysPreTouch -XX:MaxDirectMemorySize=1g -Dio.netty.allocator.type=pooled -Dio.netty.leakDetection.level=disabled`）与 2C/2G（`-Xms512m -Xmx512m -XX:MaxDirectMemorySize=512m`）。
- **总体规模**：共 **54 档 × 3 轮 = 162 轮**，累计 **11,962,087 次 2xx 请求**、**0 个 5xx**、**0 个连接错误**；压测前 `--smoke` 全路径功能探针 100% PASS。

### 2.1 核心场景 3 轮中位数汇总

> 全部 54 档完整明细（含每档 3 轮原始 QPS、P90/P95/P99/Max、Heap/GC）详见 [PERFORMANCE_BENCHMARK.zh-CN.md §3](./PERFORMANCE_BENCHMARK.zh-CN.md#3-docker-4c4g-linux-原生-epoll-全档位压测tier-09--2c2g-公平对照)。

| 档位 | 实测场景 | 并发 c | 中位 QPS（`EL=false` / `EL=true`） | P50 / P99 (ms) | 吞吐 (MB/s) | 2xx / 错误 | GW 容器 RSS / CPU% |
| --- | --- | ---: | --- | --- | ---: | --- | --- |
| **T0** | 直连上游裸基线（小包 JSON） | 16 / 32 / 64 / 128 | **57,623 / 59,928 / 60,385 / 49,772** | P50 0.25–0.49 / P99 0.70–2.55 | 6.36–7.72 | 100% 2xx / 0 | — |
| **T1** | 4C/4G 0 插件透传（`c=32 / 64`） | 32 / 64 | `EL=false`: **52,913 / 55,786**<br>`EL=true`: **47,165 / 48,531** | P50 0.49–0.72 / P99 1.75–2.98 | 4.95–5.85 | 100% 2xx / 0 | 1,166–1,171 MiB |
| **T2** | 4C/4G 5 插件生产链（`c=32 / 64`） | 32 / 64 | `EL=false`: **56,733 / 39,800**<br>`EL=true`: **28,977 / 39,764** | P50 0.50–0.74 / P99 1.66–4.10 | 2.87–5.63 | 100% 2xx / 0 | 1,172–1,181 MiB |
| **T3** | 4C/4G 7 插件 WAF+JWT+W3C（`c=32 / 64`） | 32 / 64 | `EL=false`: **50,367 / 46,780**<br>`EL=true`: **47,512 / 47,067** | P50 0.53–0.73 / P99 1.78–3.00 | 4.68–5.04 | 100% 2xx / 0 | 1,185–1,196 MiB |
| **T4** | 4C/4G 1,000 Radix 路由命中 #1000 `:id` | 32 | `EL=false`: **45,584** / `EL=true`: **53,865** | P50 0.56 / 0.50；P99 2.01 / 1.68 | 4.78 / 5.65 | 100% 2xx / 0 | 1,178 / 1,165 MiB |
| **T5-TLS** | 4C/4G 入站 HTTPS/TLS 代理 | 32 | `EL=false`: **32,318** / `EL=true`: **38,295** | P50 0.63 / 0.64；P99 3.48 / 2.29 | 3.39 / 4.02 | 100% 2xx / 0 | 1,193 / 1,190 MiB（CPU 115%） |
| **T5-H2C** | 4C/4G 端到端 `h2c://` 多路复用 | 32 | `EL=false`: **37,419** / `EL=true`: **36,026** | P50 0.75 / 0.74；P99 2.34 / 2.35 | 0.89 / 0.86 | 100% 2xx / 0 | 1,209 / 1,204 MiB |
| **T5-gRPC** | 4C/4G 端到端 `grpc://`（`grpc-status:0`） | 32 | `EL=false`: **33,903** / `EL=true`: **28,460** | P50 0.83 / 0.92；P99 2.65 / 3.25 | 1.00 / 0.84 | 100% 2xx / 0 | 1,215 / 1,207 MiB |
| **T6** | 4C/4G ReDoS 1,910B 对抗载荷 WAF | 32 | `EL=false`: **37,202** / `EL=true`: **36,650** | P50 0.65 / 0.75；P99 2.29 / 2.67 | 3.90 / 3.84 | 100% 2xx / 0 | 1,217 / 1,208 MiB |
| **T7** | 4C/4G `mock-response` 短路极限（`c=32 / 64`） | 32 / 64 | `EL=false`: **60,647 / 64,281**<br>`EL=true`: **61,997 / 58,573** | P50 0.36–0.51 / P99 1.14–1.81 | 4.58–5.03 | 100% 2xx / 0 | 1,208–1,217 MiB |
| **T8-GET** | 4C/4G 大包流式 GET 256K / 1M / 4M | 20 | **20,134 / 6,871 / 1,371**（直连 **77.5% / 88.1% / 78.6%**） | P50 0.9 / 2.4 / 9.9 | **5,034 / 6,870 / 5,483** | 100% 2xx / 0 | 1,218–1,252 MiB（CPU **268–339%**） |
| **T8-POST** | 4C/4G 大包流式 POST 256K / 1M / 4M | 20 | **8,638 / 2,648 / 859**（直连 **54.6% / 48.9% / 62.5%**） | P50 1.6 / 4.4 / 13.8 | **2,160 / 2,648 / 3,436** | 100% 2xx / 0 | 1,250–1,251 MiB（CPU **250–410%**） |
| **T9** | 内置 Java vs Docker Python TCP Runner | 16 / 32 | Java: **35,326 / 47,665**<br>Python: **24,237 / 19,333** | Java P50 0.42/0.58<br>Py P50 0.57/1.32 | 4.55–6.14 / 2.53–3.17 | Py 99.985% 2xx（见 §2.2） | GW 1,278 MiB / Py 11.0 MiB |
| **2C/2G** | **2C/2G 0-Plugin `hey` 15s（对标 6,800）** | 50 | `EL=false`: **37,879**（**5.57×**）<br>`EL=true`: **41,940**（**6.17×**） | P50 0.80 / 0.80<br>P99 5.20 / 3.30 | 0.40 / 0.44 | 568k / 629k 2xx，0 错 | **624 MiB**（CPU **188% / 133%**） |

### 2.2 异常排查与口径透明说明

1. **Tier 9 Python TCP Runner 极少量 4xx（0.015%）**：全部 54 档中 **52 档达成 100.000% 2xx（0 4xx / 0 5xx / 0 Err）**；仅 Tier 9 Python TCP Runner 累计 60,000 次请求出现 9 个 4xx（`T9-P16` `[4,0,0]`、`T9-P32` `[1,2,2]`，0 个 5xx，0 个连接错误），同步观测到 `gateway_errors.routeUnmatched` 增加 12（含预热）。代码排查定位到 `GatewayRequestContext.java:128` 的 `private RouteConfig route;` 非 `volatile`，在 ARM64 弱内存模型 + `ext-plugin-pre-req` 跨线程切换（`rover-biz-*` → `rover-ext-plugin-*`）存在极小概率可见性边界导致 `UpstreamSelectFilter:59` 判空返回 404，已完整记录待后续修复。
2. **`docker stats` CPU 采样与预触达 RSS**：短时 40k 请求在 4C/4G Epoll 下仅 ~0.7s 即完成，1s 采样窗口落在空闲期（~0.2%）；所有持续 >1s 的档位（Tier 8 12s 大包 250%–410%、2C/2G 15s `hey` 188%/133%、TLS 115%）均准确采得真实满载 CPU%。容器 RSS 含 `-XX:+AlwaysPreTouch` 预触达 1 GiB / 512 MiB 堆页，4C/4G 满载 4MB 流式增量 **< 90 MiB**。

---

## 3. 核心性能优化关键改动摘要

从 2026-08 2C/2G 6,800 QPS 跃升至当前 2C/2G 37.9k–41.9k QPS 与 4C/4G 55.8k–64.3k QPS，主要归因于 7 项核心数据面优化（完整逐行 Before/After 代码对比见 [PERFORMANCE_BENCHMARK.zh-CN.md §4](./PERFORMANCE_BENCHMARK.zh-CN.md#4-核心性能优化关键代码前后对比7-项核心改动)）：

| 编号 | 提交 | 核心改动 | 性能收益与根因 |
| --- | --- | --- | --- |
| **1** | `3dd888f` | 内置默认 `INFO` 级别 `logback.xml`，`io.netty` / `com.zaxxer.hikari` 降噪为 `WARN` | 消除 shaded jar 缺省 `DEBUG` 同步 stdout 刷写，吞吐直接 **+2.3–2.5×** |
| **2** | `a3fe619` | `FinalResponseWindow` 秒桶 `volatile` 不可变切换 + `LongAdder` + O(1) 位运算分桶；`MetricsRegistry.inflightRequests` 改 `LongAdder` | 消除高并发每请求 `synchronized (slot)` 与 `AtomicInteger` cache-line 乒乓 |
| **3** | `0520305`、`dea3047` | `InboundRequestStall` 连接级截止时间戳替代每请求 `ScheduledFuture`；`GatewayRequestContext` 集合懒分配；`workerThreads` 默认 `0` 自动收敛 `[2, 16]` | 消除每秒数万定时堆节点与空态集合分配，避免高核数 2×CPU 过度抢占 |
| **4** | `e564db8`、`dea3047` | 单 EventLoop 无锁 `EventLoopChannelPool` + `UpstreamTimeoutWheel` O(1) 时间轮 + `ParsedTarget` + 空 Body 一次直发 | 替代 `FixedChannelPool` 同步开销、`URI.create` 正则与二次头拷贝 |
| **5** | `d639d57` | `GatewayHttpServerHandler` 显式释放 `FullHttpRequest` 原帧与 `HttpRequest` 消费守卫 | 杜绝高并发堆外直接内存泄漏与 RSS 持续爬升 |
| **6** | `e695dc3`、`60904b0`、`1468a17` | `RadixRouteMatcher` $O(L)$ 前缀树 + Aho-Corasick 线性防 ReDoS WAF + `CompiledRoutePluginChain` 编译态插件链 | 1,000 路由零退化（53.9k/73.0k QPS），1,910B ReDoS 对抗 0 阻塞，5 插件纯 CPU 开销仅 `+0.736 µs/req` |
| **7** | `af288f2`、`962f499` | `CleartextHttp2Detector` + `NettyHttp2OutboundPool` / `NettyHttp2ProxyClient` | 同端口原生支持 HTTP/1.1 + `h2`/`h2c` + `grpc`/`grpcs` 端到端多路复用与双向流/Trailers |

---

## 4. 协议与出站能力现状

- 默认出站 `rover.gateway.proxy.outbound: netty` **已全面原生支持** `http://`、`https://`（含出站 TLS/SNI、自定义 CA 信任链）、`ws://`、`wss://`、HTTP/2（`h2://`、`h2c://`）以及 gRPC（`grpc://`、`grpcs://`），并支持入站原生 TLS/SNI 与 ALPN `h2` / `http/1.1` 协商。
- 旧版 JDK `HttpClient` 出站（`rover.gateway.proxy.outbound: jdk`）仅保留用于 HTTP/1.1 与 `https://` 的兼容回滚及 A/B 对比，**不支持 HTTP/2 与 gRPC**，吞吐显著低于 Netty 出站。

---

## 5. 历史演进存档（2026-08 本地 Docker Desktop 2C/2G 基线）

> 以下记录为 **2026-08-24 ~ 2026-08-26** 早期优化阶段的原始参考样本（同一台 Apple Silicon Mac、Docker Desktop、`perf-fair` 2C/2G、`hey`），保留用于追溯各波次改动对小包与大包路径的历史贡献。最新数据请以上方 §1–§2 为准。

### 5.1 早期六波次演进汇总（`GET /api/hello`，2C/2G）

| 波次 | 改了什么 | 稳态 c=50（成功 QPS / 错误） | 高压 c=100（成功 QPS / 错误） | 阶段结论 |
| --- | --- | --- | --- | --- |
| 第一波 | 上游响应改流式回写（出站仍是 JDK） | 约 **2,576→2,088（−19%）**，全 200 | 约 **1,795→2,347（+31%）**；503 **约 90%→2%** | 降大包内存 55%–65%，大幅减少高压 503 |
| 第二波 | 静态上游改配置期快照 | 保留率 **11.97%→12.13%**（约 2,025→2,215） | — | 对齐热更新正确性，不抬 QPS |
| 第三波 | 关观测 + hop-by-hop 常量 + EventLoop 早期试验 | 保留率 **12.13%→12.53%**（约 2,215→2,138） | EventLoop 早期试验：503 **约 2%→12%** | 当时瓶颈仍在 JDK 出站 |
| 第四波 | 出站切换 Netty（`outbound: netty`） | 约 **2,100→6,800（约 3.2×）**；直连保留 **12%→40%**；全 200 | 成功约 **8,830**；503 约 **5.6%** | 早期阶段突破 JDK 出站 12% 天花板 |
| 第五波 | 入站移除 `HttpObjectAggregator`，请求体改流式管道 | 约 **6,610**，全 200；大包 POST 4MB 内存降至 ~302 MiB | 成功约 **8,300–8,400**；503 约 **4%** | 大包 POST 内存比 JDK 出站（~790 MiB）降低超 60% |
| 第六波 | 默认 `ioTransport=auto`（容器自动选 Epoll）对比强制 NIO | 中位 **6,190→6,405（+3.5%）**，全 200 | 成功中位 **7,544→8,003**；503 **7.6%→6.4%** | 验证容器内自动激活 Linux 原生 Epoll |

### 5.2 早期大包对比（2026-08-25，2C/2G，c=20）

- **GET `/api/payload`（256 KB / 1 MB / 4 MB）**：QPS `918 / 228 / 70`，4 MB 内存从整包 `~1.2 GiB` → 第一波流式 `~440 MiB` → 第五波 `~278 MiB`。
- **POST `/api/ingest`（256 KB / 1 MB / 4 MB）**：QPS `808 / 239 / 66`（相对直连 `66% / 84% / 78%`），内存 `267 / 267 / 302 MiB`。
- 对比当前 4C/4G Linux Epoll 实测（§2.1 Tier 8）：大包流式 GET 已达 **20,134 / 6,871 / 1,371 QPS（5.03 / 6.87 / 5.48 GB/s）**，POST 达 **8,638 / 2,648 / 859 QPS（2.16 / 2.65 / 3.44 GB/s）**，4MB 满载 RSS 增量 `< 90 MiB`。

---

## 6. 如何构建你自己的可信压测报告

1. 保存每轮原始输出（`roverctl bench` / `hey`）与网关配置快照，至少运行 3–5 轮并报告中位数与原始波动区间。
2. 同步采集 Gateway、Nameserver 与上游的 CPU、容器 RSS、JVM Heap、GC 次数与活跃连接数（`/_manage/metrics`）。
3. 核验启动日志中的真实 `ioTransport`（Linux 确认 `epoll`）、`workerThreads`、`dispatchOnEventLoop` 与日志级别（`INFO`）。
4. 在目标 Linux 物理机或云主机复测容量上限，不直接用开发机数据作为生产 SLA；切勿将非 2xx 错误响应混入成功 QPS。
5. 详细操作步骤与脚本清单请参见 [性能测试指南](./benchmark-guide.zh-CN.md)，常见性能问题定位请参见 [性能调优与排障](./troubleshooting-performance.zh-CN.md)。
