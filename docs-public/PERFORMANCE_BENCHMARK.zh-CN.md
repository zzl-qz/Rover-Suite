# Rover Gateway Netty 数据面性能基准与生产调优指南

> 本文档完整沉淀 Rover Gateway 的三层真实实测证据：**原生 macOS 进程内/跨进程数据面基准（A–H）**、**Docker 4C/4G Linux 原生 Epoll 全档位压测（Tier 0~9 + 2C/2G 公平对照，共 54 档 × 3 轮 = 162 轮、11,962,087 次 2xx 请求）**、**7 项核心性能优化关键代码前后对比**，以及**生产级 JVM / Netty / 存储调优建议**。所有数字均直接来自可复现的实测输出，不含估算值。
>
> **关联文档**：[性能报告与压测总览（中文）](./performance-report.zh-CN.md) · [Performance Report (EN)](./performance-report.md) · [性能测试指南](./benchmark-guide.zh-CN.md) · [性能调优与排障](./troubleshooting-performance.zh-CN.md)

---

## 1. 测试环境与压测拓扑（原生 macOS 进程内 / 跨进程基线）

| 项目 | 实测配置 |
| --- | --- |
| 宿主机硬件 | Apple M5 Pro（18 逻辑核，ARM64），48 GB 内存 |
| 操作系统 | macOS 26.4（`Darwin 25.4.0`, `aarch64`） |
| JDK 运行时 | OpenJDK `17.0.19`（Microsoft Build `17.0.19+10-LTS`，64-Bit Server VM） |
| Netty 版本与传输层 | Netty `4.1.115.Final`，`ioTransport=auto`（本机自动激活原生 **KQueue**） |
| 网关被测实例 | 真实 `GatewayHttpServer`（`127.0.0.1` 临时端口、`accessLog=false`、`adminEnabled=false`、`metricsEnabled=true`、`traceEnabled=false`、`routeOverlayPath` 隔离在 `@TempDir`、出站 `proxyOutbound=netty`、默认 `dispatchOnEventLoop=false`） |
| 本地高速上游 | `FastNettyUpstreamServer`（Netty HTTP/1.1 Keep-Alive、预分配只读 `ByteBuf` 响应体 `{"ok":true}` + `X-Upstream-Secret: drop-me`） |
| 压测客户端 | `KeepAliveBenchClient`（16 并发工作线程，每线程独占 `TCP_NODELAY` HTTP/1.1 Keep-Alive 长连接，逐请求纳秒级延迟采样） |
| 采样方法 | 统一全局 C2 JIT + 连接池预热（每路由 `300 × 16 = 4,800` 次）+ 场景独立预热（`100 × 16 = 1,600` 次）；场景 1 与场景 2 采用 **ABBA 对称轮次**（各 `2 × 750 × 16 = 24,000` 次实测请求）以抵消 JIT 顺序与宿主机调度漂移；场景 3 实测 `24,000` 次 |

> **说明**：本地回环压测中，客户端、Gateway 服务端与上游桩共享同一台宿主机和同一 JVM 进程，因此单机回环 QPS 偏保守；跨机独立部署且网关独占 CPU 时，同硬件绝对吞吐通常更高。容器化 Linux 原生 Epoll 资源限额压测结果见 [§3](#3-docker-4c4g-linux-原生-epoll-全档位压测tier-09--2c2g-公平对照)。

---

## 2. 真实 Netty 数据面基准实测结果（原生 macOS）

### 2.1 四大核心场景实测汇总

#### A. 真实 Netty HTTP/1.1 Keep-Alive 端到端数据面（进程内隔离套件：16 并发，每场景 24,000 请求）

| 场景 | 链路描述 | QPS | Avg 延迟 (µs) | P50 (ms) | P95 (ms) | P99 (ms) | 非 200 错误 |
| --- | --- | ---: | ---: | ---: | ---: | ---: | ---: |
| **1. Baseline Pass-Through** | 0 插件纯透传代理至 Netty 上游 | **53,931.5** | 286.6 | 0.270 | 0.373 | 0.506 | 0 |
| **2. Multi-Plugin Pipeline** | `ip-restriction` + `key-auth` + `rate-limit` + `header-rewrite` + `response-rewrite` | **55,377.5** | 279.3 | 0.274 | 0.343 | 0.423 | 0 |
| **3. Short-Circuit Mock** | `mock-response` 网关入口直接短路（0 上游往返） | **81,764.1** | 177.1 | 0.167 | 0.263 | 0.550 | 0 |

**5 插件生产链路相对 0 插件透传基线的端到端开销差值（ABBA 对称采样）：**
- **平均延迟差值**：`-7.3 µs/req`（与 0 插件透传持平，5 插件纯 CPU 成本已完全淹没在网络回环抖动中）
- **P50 中位延迟差值**：`+4.3 µs/req`（均稳定在 `~0.27 ms` 亚毫秒档位，P99 降至 `0.423 ms`）
- **吞吐变化**：`+2.68%`（53,931.5 → 55,377.5 QPS，全部 24,000 请求 100% 200 OK；对比优化前 Baseline 48,568.7 / 5-Plugin 45,192.0 QPS 分别提升 `+11.0%` 与 `+22.5%`）
- **短路入口能力**：剥离上游网络往返后，`mock-response` 单节点进程内回环吞吐达到 **81,764.1 QPS**，P50 **0.167 ms**、P99 **0.550 ms**（优化前 0.771 ms），且上游命中数严格为 `0`。

#### B. `RoutePluginFilter` 进程内热路径微基准（纯 CPU 路径隔离）

| 基准项 | 执行次数 | 吞吐（ops/sec） | 单次耗时（ns/op） | 总耗时（ms） | 设计验证 |
| --- | ---: | ---: | ---: | ---: | --- |
| **0-Plugin Fast-Path** | 1,000,000 | **128,725,675** | **7.77 ns/op** | 7.8 ms | `IdentityHashMap` O(1) 定位 + 共享 `RoutePluginSnapshot.EMPTY` 零分配直接透传 |
| **5-Plugin Chain** | 200,000 | **1,345,051** | **743.47 ns/op** | 148.7 ms | 预编译 `CompiledPlugin[]` 数组下标推进，依次执行 5 个内置插件完整逻辑 |
| **5 插件编译链净开销** | — | — | **+735.70 ns/op（0.736 µs/req）** | — | 5 个插件完整执行（CIDR 匹配 + 恒定时间 API Key 比对 + 令牌桶 + 头/URI 改写 + 响应头登记）合计不到 **0.8 µs** |

### 2.2 真实跨进程端到端性能摸底矩阵（A–H 全场景，串行独占 CPU）

为消除同 JVM 线程与 GC 争抢，采用 **3 个独立操作系统进程** 串行独占 CPU 实测：
- **独立高速上游进程**：基于 Netty 4.1 原生 KQueue 的 HTTP/1.1 Keep-Alive 服务（预分配直写 `ByteBuf`，直连裸基线 **147,082 QPS**）。
- **独立被测网关进程**：打包后的 shaded jar（`-Xms512m -Xmx512m -XX:+UseG1GC -XX:MaxGCPauseMillis=20 -Dio.netty.allocator.type=pooled -Dio.netty.leakDetection.level=disabled`，`ioTransport=auto`（KQueue）、`workerThreads=0`（自动收敛 `[2, 16]`）、`outbound=netty`、`accessLog=false`、`metrics=true`、`maxInflight=1024`、`maxConnectionsPerEventLoop=128`、默认 `INFO` 级别 `logback.xml`；当前 `rover-gateway-bootstrap/pom.xml` 已统一 `<finalName>app</finalName>` 产出 `rover-gateway-bootstrap/target/app.jar`）。
- **独立压测进程**：HTTP 场景全部使用编译后的零依赖 Rust CLI `./roverctl/target/release/roverctl bench`（`c=32`，HTTP/1.1 Keep-Alive，每组先做 25,000 次冷启动 C2 JIT 预热 + 10,000–15,000 次场景预热）；HTTPS/TLS 入站场景使用独立 JVM 的 `TlsKeepAliveBench`（`c=32`，TLS 1.3 Keep-Alive）；每次实测完成后通过 `ps -o rss=` 采样网关真实物理内存（RSS）。

#### 最新实测矩阵（数据面深度优化后）

| 编号 | 实测场景 | 并发 | 实测请求数 | QPS | Avg (ms) | P50 (ms) | P95 (ms) | P99 (ms) | 错误/5xx | Gateway RSS |
| --- | --- | ---: | ---: | ---: | ---: | ---: | ---: | ---: | ---: | ---: |
| **A** | Direct Upstream（直连 Netty KQueue 裸基线） | 32 | 50,000 | **147,082.4** | 0.22 | 0.21 | 0.27 | **0.32** | 0 | — |
| **B1** | Gateway 0 插件透传（`dispatchOnEventLoop=false` 默认） | 32 | 50,000 | **65,824.2** | 0.48 | 0.47 | 0.58 | 0.99 | 0 | 536.4 MiB |
| **B2** | Gateway 0 插件透传（`dispatchOnEventLoop=true`） | 32 | 50,000 | **72,492.2** | 0.44 | **0.38** | 0.74 | **1.83** | 0 | 532.1 MiB |
| **C1** | Gateway 5 插件生产链（`EL=false`） | 32 | 50,000 | **66,433.1** | 0.48 | 0.47 | 0.55 | **0.63** | 0 | 538.4 MiB |
| **C2** | Gateway 5 插件生产链（`EL=true`） | 32 | 50,000 | **68,136.6** | 0.47 | **0.45** | 0.57 | **0.89** | 0 | 535.2 MiB |
| **D1** | Gateway 全安全可观测链（5 插件 + `waf` + `jwt-auth` + W3C `traceparent`，`EL=false`） | 32 | 50,000 | **65,723.1** | 0.49 | 0.48 | 0.55 | **0.61** | 0 | 546.5 MiB |
| **D2** | Gateway 全安全可观测链（同上，`EL=true`） | 32 | 50,000 | **67,991.6** | 0.47 | **0.46** | 0.56 | **0.61** | 0 | 539.2 MiB |
| **E1** | 1,000 条 Radix Tree 路由规模透传（命中第 1,000 条 `:id` 路由，`EL=false`） | 32 | 50,000 | **65,797.2** | 0.48 | **0.40** | 0.90 | **2.15** | 0 | 537.5 MiB |
| **E2** | 1,000 条 Radix Tree 路由规模透传（命中第 1,000 条 `:id` 路由，`EL=true`） | 32 | 50,000 | **73,028.6** | 0.44 | 0.41 | 0.66 | **1.33** | 0 | 529.8 MiB |
| **F1** | HTTPS/TLS 入站代理（`EL=false`） | 32 | 50,000 | **42,577.4** | 0.73 | 0.53 | 1.50 | **4.37** | 0 | 609.7 MiB |
| **F2** | HTTPS/TLS 入站代理（`EL=true`） | 32 | 50,000 | **62,389.9** | 0.50 | **0.37** | 0.97 | **2.76** | 0 | 639.4 MiB |
| **G** | ReDoS 对抗载荷高并发压测（`waf` 开启 + 1,910B 近似回溯攻击载荷，`EL=true`） | 32 | 10,000 | **65,830.1** | 0.48 | **0.46** | 0.56 | **1.28** | 0 | 542.5 MiB |
| **H1** | `mock-response` 网关纯入口短路极限（`EL=false`） | 32 | 100,000 | **124,043.2** | 0.26 | 0.25 | 0.30 | **0.34** | 0 | 547.4 MiB |
| **H2** | `mock-response` 网关纯入口短路极限（`EL=true`） | 32 | 100,000 | **147,812.8** | 0.22 | **0.21** | 0.26 | **0.30** | 0 | 546.5 MiB |

#### 优化前后全矩阵对比（同机同口径串行压测）

本次数据面优化聚焦三类热路径瓶颈（关键代码对比见 [§4](#4-核心性能优化关键代码前后对比7-项核心改动)）：
1. **无锁指标与计数器**（`FinalResponseWindow` 秒桶 `volatile` + `LongAdder` + O(1) 直方图定位；`MetricsRegistry.inflightRequests` 改 `LongAdder`）；
2. **入站定时、上下文零分配与线程收敛**（`InboundRequestStall` 连接级截止时间戳 + 单守护线程扫描替代每请求 EventLoop 定时堆；`GatewayRequestContext` `attributes`/`phases`/`attempts` 懒分配；`workerThreads` 默认自动收敛至 `[2, 16]` 避免高核数机器 2×CPU 过度抢占）；
3. **出站单线程无锁连接池与空体零二次拷贝**（`EventLoopChannelPool` 同步快路径替代 `FixedChannelPool`；共享 `UpstreamTimeoutWheel` O(1) 时间轮；`ParsedTarget` 单趟 ASCII 解析 + `buildEmptyOutboundRequest` 一步构建 + `InboundBodyPipe` 懒分配队列与无锁快路径）。

| 编号 | 场景 | 优化前 QPS | 优化后 QPS | QPS 增幅 | 优化前 P99 | 优化后 P99 | P99 变化 |
| --- | --- | ---: | ---: | ---: | ---: | ---: | ---: |
| **A** | Direct Upstream（裸基线） | 137,425.1 | **147,082.4** | +7.0% | 0.82 ms | **0.32 ms** | -61.0% |
| **B1** | 0 插件透传（`EL=false`） | 60,668.0 | **65,824.2** | **+8.5%** | 0.74 ms | 0.99 ms | +0.25 ms |
| **B2** | 0 插件透传（`EL=true`） | 50,785.6 | **72,492.2** | **+42.7%** | 5.96 ms | **1.83 ms** | **-69.3%** |
| **C1** | 5 插件生产链（`EL=false`） | 60,812.6 | **66,433.1** | **+9.2%** | 0.65 ms | **0.63 ms** | -3.1% |
| **C2** | 5 插件生产链（`EL=true`） | 52,171.7 | **68,136.6** | **+30.6%** | 7.50 ms | **0.89 ms** | **-88.1%** |
| **D1** | 7 插件全安全可观测链（`EL=false`） | 60,494.6 | **65,723.1** | **+8.6%** | 0.65 ms | **0.61 ms** | -6.2% |
| **D2** | 7 插件全安全可观测链（`EL=true`） | 46,714.5 | **67,991.6** | **+45.5%** | 6.25 ms | **0.61 ms** | **-90.2%** |
| **E1** | 1,000 条 Radix 路由（`EL=false`） | 42,536.1 | **65,797.2** | **+54.7%** | 4.95 ms | **2.15 ms** | **-56.6%** |
| **E2** | 1,000 条 Radix 路由（`EL=true`） | 56,483.9 | **73,028.6** | **+29.3%** | 4.64 ms | **1.33 ms** | **-71.3%** |
| **F1** | HTTPS/TLS 入站代理（`EL=false`） | 28,139.9 | **42,577.4** | **+51.3%** | 7.40 ms | **4.37 ms** | **-40.9%** |
| **F2** | HTTPS/TLS 入站代理（`EL=true`） | 31,003.8 | **62,389.9** | **+101.2%** | 7.96 ms | **2.76 ms** | **-65.3%** |
| **G** | ReDoS 对抗 WAF（1,910B，`EL=true`） | 52,702.3 | **65,830.1** | **+24.9%** | 6.05 ms | **1.28 ms** | **-78.8%** |
| **H1** | `mock-response` 短路极限（`EL=false`） | 113,600.6 | **124,043.2** | **+9.2%** | 0.36 ms | **0.34 ms** | -5.6% |
| **H2** | `mock-response` 短路极限（`EL=true`） | 90,512.1 | **147,812.8** | **+63.3%** | 3.29 ms | **0.30 ms** | **-90.9%** |

> **与历史参考样本对比**（参见 [performance-report.zh-CN.md](./performance-report.zh-CN.md)）：历史上在 2 核 Docker Desktop 容器内，旧版 JDK 出站约 `2,100 QPS`（直连保留率 `12%`），切换 Netty 出站后升至约 `6,800 QPS`（直连保留率 `40%`）；当前同口径 2C/2G Docker Linux Epoll 实测已达 **37,879 QPS（`EL=false`，`5.57×`）/ 41,940 QPS（`EL=true`，`6.17×`）**（见 §3.2.6）；原生宿主机跨进程实测下，0 插件透传（`B2`）直连保留率达 **`49.3%`**（**72,492 / 147,082 QPS**），完整 7 插件安全可观测链路（`D2`）直连保留率达 **`46.2%`**（**67,992 / 147,082 QPS**），入口短路极限（`H2`）达 **147,813 QPS / P99 0.30 ms**，710,000 次原生矩阵压测请求 **0 错误、0 5xx、0 超时**。

### 2.3 热路径开销拆解与选型结论

1. **零插件路由与全安全链几乎无感**：`RoutePluginFilter` 零插件快路径仅 **7.77 ns/op**（1.29 亿 ops/s）；完整 5 插件编译链纯 CPU 成本仅 **+0.736 µs/req**。在原生跨进程压测中，默认模式下从 0 插件（`B1`: 65,824 QPS）叠加到 7 插件全安全可观测链（`D1`: `ip-restriction` + `waf` + `key-auth` + `jwt-auth` + `rate-limit` + `header-rewrite` + `response-rewrite` + W3C `traceparent`，65,723 QPS），端到端吞吐变化仅 **-0.15%**，P99 稳定在 **0.61 ms**；在 `EL=true` 下 7 插件全安全链同样维持 **67,992 QPS / P99 0.61 ms**。
2. **`dispatchOnEventLoop=false` vs `true` 实测权衡**：
   - 在原生高核宿主机上，消除 `FinalResponseWindow` 锁争用、每请求 EventLoop 定时堆操作、连接池跨线程 Promise 与 2×CPU 过度抢占后，**`dispatchOnEventLoop=true` 在全部 6 对原生对比场景中全面领先 `EL=false`**：纯透传（`B2` 72.5k vs `B1` 65.8k，+10.1%）、7 插件安全链（`D2` 68.0k vs `D1` 65.7k，P99 同为 **0.61 ms**）、1,000 路由规模（`E2` 73.0k vs `E1` 65.8k，+11.0%）、HTTPS/TLS（`F2` 62.4k vs `F1` 42.6k，**+46.5%**）以及入口短路（`H2` **147.8k / P99 0.30 ms** vs `H1` 124.0k / P99 0.34 ms，+19.2%）；
   - 在 4C/4G 容器限额下（见 §3），`EL=true` 在 1,000 Radix（`53.9k` vs `45.6k`）、HTTPS/TLS（`38.3k` vs `32.3k`）、`mock-response` c=32（`62.0k` vs `60.6k`）与 2C/2G `hey`（`41.9k` vs `37.9k`）领先；而 `EL=false` 在 4C/4G 部分多核 HTTP/1.1 与 gRPC 场景（`T1-F64` `55.8k` vs `48.5k`、`T2-F32` `56.7k` vs `29.0k`、`T5-gRPC` `33.9k` vs `28.5k`）更具优势。
   - **选型建议**：纯内置非阻塞插件链路建议结合目标环境实测评估开启 `dispatchOnEventLoop: true`（尤其是 2C 紧算力、TLS 与大规模 Radix 路由场景）；若加载了包含同步 JDBC、阻塞 HTTP 客户端或长耗时计算的第三方插件，务必保持默认 `dispatchOnEventLoop: false`。
3. **1,000 条 Radix 路由与 ReDoS 抗性验证**：1,000 条动态 `:id` 路由下 `O(L)` 查表维持 **73,029 QPS**（原生 `E2`，P99 1.33 ms）与 **53,865 QPS**（4C/4G `T4-T32`，P99 1.68 ms）；面对 1,910 字节 SQLi/XSS 近似回溯对抗载荷，Aho-Corasick 自动机 WAF 在 32 并发下维持 **65,830 QPS / P99 1.28 ms**（原生）与 **37,202 QPS / P99 2.29 ms**（4C/4G），0 阻塞、0 5xx。
4. **日志级别对数据面吞吐影响巨大**：默认生产包已内置 `INFO` 级别 `logback.xml`（抑制 `io.netty` / `com.zaxxer.hikari` 为 `WARN`）；压测前排查曾发现无 `logback.xml` 时 Logback 退化为同步 `DEBUG` stdout 输出，导致吞吐被腰斩至 24–27k QPS，修复后直接提升 **2.3–2.5 倍**。

---

## 3. Docker 4C/4G Linux 原生 Epoll 全档位压测（Tier 0~9 + 2C/2G 公平对照）

为验证 Rover Gateway 在**严格 cgroup CPU/内存限额 + Linux 原生 Epoll 传输层**下的真实生产表现，在独占零噪音容器拓扑中完成了 **Tier 0~9 + 2C/2G 同口径公平对照** 共 **54 档 × 3 轮 = 162 轮** 全覆盖压测，累计执行 **11,962,087 次 2xx 请求**、**0 个 5xx**、**0 个连接错误**。

### 3.1 容器环境、镜像、资源限额与隔离方法

| 项目 | 实测真值配置 |
| --- | --- |
| 实测时间戳与源码基线 | `2026-12-17 09:03:27 +0800`，`master@03a0ecd` |
| 被测构建产物 | `rover-gateway-bootstrap/target/app.jar`（shaded fat jar，30 MB，含默认 `INFO` `logback.xml`） |
| 容器运行时与宿主 | OrbStack（Linux VM：18 CPUs / 15.66 GiB），独立隔离网桥 `rover-bench-net` |
| Java 基础镜像 | `maven:3.9-eclipse-temurin-25`（Ubuntu 24.04.5 LTS glibc, `linux/arm64`, Eclipse Temurin 25.0.4.1 LTS） |
| Python Runner 镜像（Tier 9） | `pilot-state-ui-linux:latest`（Debian 12, Python 3.11.2），限额 `--memory=1g`（实测 RSS `11.01 MiB`） |
| 上游桩容器（`rover-bench-upstream`） | `--cpus=4 --memory=2g`，Netty Epoll 8 workers，同时监听 HTTP `18101` / HTTPS `18102` / h2c `18103` / h2 `18104`（启动日志：`DOCKER_UPSTREAM_READY transport=epoll workers=8`） |
| 网关 4C/4G 容器（`rover-bench-gateway`） | `--cpus=4 --memory=4g`，JVM：`-Xms1g -Xmx1g -XX:+UseG1GC -XX:MaxGCPauseMillis=20 -XX:+AlwaysPreTouch -XX:MaxDirectMemorySize=1g -Dio.netty.allocator.type=pooled -Dio.netty.leakDetection.level=disabled` |
| 网关 2C/2G 对照容器 | `--cpus=2 --memory=2g`，JVM：`-Xms512m -Xmx512m -XX:+UseG1GC -XX:MaxGCPauseMillis=20 -XX:+AlwaysPreTouch -XX:MaxDirectMemorySize=512m -Dio.netty.allocator.type=pooled -Dio.netty.leakDetection.level=disabled` |
| 传输层与线程启动核验 | 强制校验网关启动日志：`ioTransport=epoll, workerThreads=4, discovery=STATIC, adminEnabled=true, managePrefix=/_manage`（4C/4G `EL=false` / `EL=true` 均精确激活 Linux 原生 Epoll） |
| 零作弊与零噪音隔离 | 全程串行独占执行（压测期间关闭所有无关任务，宿主机仅保留静默无关容器），每档运行 **3 轮** 取中位数并保留全部 3 轮原始 QPS、`docker stats` 及 Gateway `/_manage/metrics` 快照；压测前运行 `--smoke` 端到端功能校验 100% PASS（覆盖 WAF 403 真实 SQLi 拦截、5 插件头改写、h2c/gRPC `grpc-status: 0`、Python Runner `x-ext-plugin-lang: python`、TLS、1,000 Radix 路由）；压测结束后自动清理所有 `rover-bench-*` 容器与网络 |

### 3.2 全部 54 档位实测明细（3 轮中位数 + 3 轮原始 QPS）

> 下表所有 QPS 与延迟均为 **3 轮中位数**，括号 `[R1, R2, R3]` 为 3 轮原始 QPS（四舍五入取整），吞吐单位为 `MB/s`，`2xx` 为中位轮次 2xx 数，`Err` 为非 2xx / 连接错误汇总（除 Tier 9 Python Runner 见 §3.3 诚实备注外，其余 52 档 3 轮全部 **0 4xx / 0 5xx / 0 连接错误**）。

#### 3.2.1 Tier 0：直连上游裸基线（4C/2G Netty Epoll 上游，10 档）

| 档位 | 场景 | c | 中位 QPS `[R1, R2, R3]` | Avg / P50 / P90 / P95 / P99 / Max (ms) | MB/s | 2xx / Err | Upstream Mem / CPU% |
| --- | --- | ---: | --- | --- | ---: | --- | --- |
| `T0-c16` | Direct Small JSON | 16 | **57,622.8** `[52895, 57623, 57648]` | 0.28 / 0.25 / 0.41 / 0.49 / 0.70 / 3.53 | 7.36 | 40,000 / 0 | 187.0 MiB / — |
| `T0-c32` | Direct Small JSON | 32 | **59,927.8** `[54157, 59928, 75041]` | 0.45 / 0.37 / 0.62 / 0.73 / 1.00 / 200.85 | 7.66 | 40,000 / 0 | 282.2 MiB / — |
| `T0-c64` | Direct Small JSON | 64 | **60,384.8** `[58250, 60385, 63497]` | 0.84 / 0.47 / 0.82 / 0.98 / 1.48 / 203.99 | 7.72 | 40,000 / 0 | 325.2 MiB / — |
| `T0-c128` | Direct Small JSON | 128 | **49,771.8** `[49630, 49772, 52429]` | 1.72 / 0.49 / 1.05 / 1.32 / 2.55 / 1003.42 | 6.36 | 50,000 / 0 | 363.6 MiB / — |
| `T0-G256KB` | Direct Streaming GET 256KB | 20 | **25,968.1** `[26766, 25968, 25471]` | 0.80 / 0.70 / 1.10 / 1.20 / 1.50 / 203.40 | **6,492.03** | 311,641 / 0 | 431.0 MiB / 113.5% |
| `T0-G1MB` | Direct Streaming GET 1MB | 20 | **7,798.0** `[7798, 7909, 7780]` | 2.60 / 1.60 / 2.60 / 3.00 / 4.50 / 602.00 | **7,798.04** | 94,679 / 0 | 429.0 MiB / 106.2% |
| `T0-G4MB` | Direct Streaming GET 4MB | 20 | **1,744.3** `[1744, 1768, 1733]` | 11.40 / 7.00 / 11.80 / 14.30 / 208.10 / 608.80 | **6,977.02** | 21,119 / 0 | 431.3 MiB / 102.0% |
| `T0-P256KB` | Direct Streaming POST 256KB | 20 | **15,811.8** `[14296, 15812, 16683]` | 1.20 / 0.80 / 1.30 / 1.50 / 2.20 / 643.40 | **3,953.30** | 193,544 / 0 | 433.8 MiB / 119.7% |
| `T0-P1MB` | Direct Streaming POST 1MB | 20 | **5,410.6** `[5296, 5411, 5506]` | 3.60 / 1.80 / 3.60 / 4.40 / 9.00 / 1700.90 | **5,410.69** | 65,964 / 0 | 433.8 MiB / 141.0% |
| `T0-P4MB` | Direct Streaming POST 4MB | 20 | **1,375.3** `[1344, 1375, 1378]` | 14.40 / 6.10 / 14.50 / 22.40 / 254.10 / 763.20 | **5,501.39** | 16,656 / 0 | 433.6 MiB / 159.5% |

#### 3.2.2 Tier 1~3：4C/4G 小包 0 插件透传、5 插件生产链、7 插件 WAF+JWT+W3C（`EL=false` vs `EL=true`，16 档）

| 档位 | 场景 | c | 中位 QPS `[R1, R2, R3]` | Avg / P50 / P90 / P95 / P99 / Max (ms) | MB/s | 2xx / Err | GW RSS / Heap / GC# / CPU% |
| --- | --- | ---: | --- | --- | ---: | --- | --- |
| `T1-F16` | 0-Plugin Pass-Through (`EL=false`) | 16 | **41,570.4** `[41570, 40727, 43914]` | 0.38 / 0.35 / 0.55 / 0.64 / 0.90 / 4.81 | 4.36 | 40,000 / 0 | 1165.3 MiB / 250.3 MB / 11 / 0.25%* |
| `T1-F32` | 0-Plugin Pass-Through (`EL=false`) | 32 | **52,912.7** `[52913, 54549, 45014]` | 0.60 / 0.53 / 0.92 / 1.13 / 1.81 / 5.61 | 5.55 | 40,000 / 0 | 1166.3 MiB / 334.7 MB / 13 / 0.28%* |
| `T1-F64` | 0-Plugin Pass-Through (`EL=false`) | 64 | **55,785.8** `[55786, 43791, 60513]` | 1.08 / 0.69 / 1.30 / 1.62 / 2.83 / 201.73 | 5.85 | 40,000 / 0 | 1171.5 MiB / 365.4 MB / 15 / 0.24%* |
| `T1-F128` | 0-Plugin Pass-Through (`EL=false`) | 128 | **49,608.8** `[49609, 49600, 53552]` | 2.18 / 0.81 / 1.59 / 2.03 / 5.50 / 210.88 | 5.20 | 50,000 / 0 | 1172.5 MiB / 78.9 MB / 18 / 0.19%* |
| `T1-T16` | 0-Plugin Pass-Through (`EL=true`) | 16 | **35,565.2** `[31533, 35565, 35595]` | 0.45 / 0.41 / 0.68 / 0.80 / 1.14 / 7.47 | 3.73 | 40,000 / 0 | 1166.3 MiB / 373.0 MB / 11 / 10.26%* |
| `T1-T32` | 0-Plugin Pass-Through (`EL=true`) | 32 | **47,164.6** `[45744, 47165, 56382]` | 0.64 / 0.49 / 0.90 / 1.10 / 1.75 / 6.34 | 4.95 | 40,000 / 0 | 1168.4 MiB / 560.6 MB / 13 / 0.25%* |
| `T1-T64` | 0-Plugin Pass-Through (`EL=true`) | 64 | **48,531.0** `[48531, 53113, 39241]` | 1.10 / 0.72 / 1.41 / 1.80 / 2.98 / 201.80 | 5.09 | 40,000 / 0 | 1169.4 MiB / 512.3 MB / 15 / 0.20%* |
| `T1-T128` | 0-Plugin Pass-Through (`EL=true`) | 128 | **46,656.3** `[46656, 46805, 12477]` | 2.37 / 0.82 / 1.93 / 2.51 / 5.78 / 601.84 | 4.89 | 50,000 / 0 | 1170.4 MiB / 131.6 MB / 18 / 0.25%* |
| `T2-F32` | 5-Plugin Prod Chain (`EL=false`) | 32 | **56,733.3** `[53084, 56733, 57030]` | 0.56 / 0.50 / 0.86 / 1.06 / 1.66 / 4.41 | 5.63 | 40,000 / 0 | 1176.6 MiB / 182.5 MB / 20 / 0.22%* |
| `T2-F64` | 5-Plugin Prod Chain (`EL=false`) | 64 | **39,799.8** `[39799, 39800, 54947]` | 1.06 / 0.63 / 1.16 / 1.43 / 2.58 / 1004.01 | 3.95 | 40,000 / 0 | 1172.5 MiB / 277.7 MB / 22 / 0.19%* |
| `T2-T32` | 5-Plugin Prod Chain (`EL=true`) | 32 | **28,976.7** `[41807, 25834, 28977]` | 1.08 / 0.63 / 1.30 / 1.84 / 4.10 / 204.73 | 2.87 | 40,000 / 0 | 1180.7 MiB / 150.5 MB / 20 / 0.26%* |
| `T2-T64` | 5-Plugin Prod Chain (`EL=true`) | 64 | **39,764.4** `[39454, 49110, 39764]` | 1.21 / 0.74 / 1.41 / 1.77 / 2.82 / 202.55 | 3.94 | 40,000 / 0 | 1180.7 MiB / 166.4 MB / 22 / 0.16%* |
| `T3-F32` | 7-Plugin WAF+JWT+W3C (`EL=false`) | 32 | **50,366.8** `[44424, 50367, 51905]` | 0.63 / 0.53 / 0.92 / 1.13 / 1.78 / 201.30 | 5.04 | 40,000 / 0 | 1195.0 MiB / 346.7 MB / 25 / 0.25%* |
| `T3-F64` | 7-Plugin WAF+JWT+W3C (`EL=false`) | 64 | **46,779.8** `[48092, 39844, 46780]` | 1.17 / 0.68 / 1.28 / 1.60 / 2.85 / 204.47 | 4.68 | 40,000 / 0 | 1196.0 MiB / 418.8 MB / 28 / 0.21%* |
| `T3-T32` | 7-Plugin WAF+JWT+W3C (`EL=true`) | 32 | **47,511.5** `[50055, 47511, 44300]` | 0.67 / 0.55 / 1.02 / 1.26 / 1.95 / 202.60 | 4.76 | 40,000 / 0 | 1184.8 MiB / 156.6 MB / 25 / 0.15%* |
| `T3-T64` | 7-Plugin WAF+JWT+W3C (`EL=true`) | 64 | **47,066.6** `[47067, 39826, 51321]` | 1.20 / 0.73 / 1.49 / 1.91 / 3.00 / 203.42 | 4.71 | 40,000 / 0 | 1184.8 MiB / 134.9 MB / 28 / 0.20%* |

#### 3.2.3 Tier 4~7：1,000 Radix 路由、TLS、端到端 h2c/gRPC、ReDoS 1,910B WAF、`mock-response` 短路（14 档）

| 档位 | 场景 | c | 中位 QPS `[R1, R2, R3]` | Avg / P50 / P90 / P95 / P99 / Max (ms) | MB/s | 2xx / Err | GW RSS / Heap / GC# / CPU% |
| --- | --- | ---: | --- | --- | ---: | --- | --- |
| `T4-F32` | 1,000 Radix Routes #1000 `:id` (`EL=false`) | 32 | **45,584.1** `[49088, 45584, 43339]` | 0.70 / 0.56 / 0.97 / 1.21 / 2.01 / 203.20 | 4.78 | 40,000 / 0 | 1177.6 MiB / 181.7 MB / 11 / 0.24%* |
| `T4-T32` | 1,000 Radix Routes #1000 `:id` (`EL=true`) | 32 | **53,865.0** `[49903, 53865, 54337]` | 0.59 / 0.50 / 0.89 / 1.10 / 1.68 / 201.00 | 5.65 | 40,000 / 0 | 1165.3 MiB / 424.8 MB / 10 / 0.22%* |
| `T5-TLF` | Inbound HTTPS/TLS Proxy (`EL=false`) | 32 | **32,318.1** `[18966, 39419, 32318]` | 0.86 / 0.63 / 1.28 / 1.72 / 3.48 / 201.63 | 3.39 | 40,000 / 0 | 1193.0 MiB / 404.4 MB / 10 / 0.20%* |
| `T5-TLT` | Inbound HTTPS/TLS Proxy (`EL=true`) | 32 | **38,295.3** `[22655, 43290, 38295]` | 0.74 / 0.64 / 1.15 / 1.41 / 2.29 / 37.77 | 4.02 | 40,000 / 0 | 1189.9 MiB / 448.4 MB / 10 / **115.04%** |
| `T5-H2F` | End-to-End `h2c://` Multiplex (`EL=false`) | 32 | **37,418.5** `[15519, 37737, 37419]` | 0.84 / 0.75 / 1.22 / 1.53 / 2.34 / 7.60 | 0.89 | 30,000 / 0 | 1209.3 MiB / 479.1 MB / 31 / 28.19%* |
| `T5-H2T` | End-to-End `h2c://` Multiplex (`EL=true`) | 32 | **36,026.1** `[16144, 40397, 36026]` | 0.84 / 0.74 / 1.31 / 1.59 / 2.35 / 8.57 | 0.86 | 30,000 / 0 | 1204.2 MiB / 131.8 MB / 31 / 30.66%* |
| `T5-GRF` | End-to-End `grpc://` (`grpc-status:0`, `EL=false`) | 32 | **33,902.9** `[26250, 35120, 33903]` | 0.93 / 0.83 / 1.35 / 1.66 / 2.65 / 7.17 | 1.00 | 30,000 / 0 | 1215.5 MiB / 121.6 MB / 35 / 0.20%* |
| `T5-GRT` | End-to-End `grpc://` (`grpc-status:0`, `EL=true`) | 32 | **28,459.9** `[26842, 32798, 28460]` | 1.09 / 0.92 / 1.70 / 2.13 / 3.25 / 21.23 | 0.84 | 30,000 / 0 | 1207.3 MiB / 307.6 MB / 34 / 0.15%* |
| `T6-F32` | ReDoS WAF 1,910B Adversarial (`EL=false`) | 32 | **37,202.3** `[37202, 28378, 42249]` | 0.77 / 0.65 / 1.11 / 1.41 / 2.29 / 241.86 | 3.90 | 15,000 / 0 | 1216.5 MiB / 324.0 MB / 37 / 0.21%* |
| `T6-T32` | ReDoS WAF 1,910B Adversarial (`EL=true`) | 32 | **36,650.0** `[32024, 39154, 36650]` | 0.87 / 0.75 / 1.42 / 1.78 / 2.67 / 5.79 | 3.84 | 15,000 / 0 | 1208.3 MiB / 463.0 MB / 36 / 0.15%* |
| `T7-F32` | `mock-response` Short-Circuit (`EL=false`) | 32 | **60,647.1** `[65968, 59744, 60647]` | 0.47 / 0.40 / 0.68 / 0.80 / 1.14 / 202.73 | 4.74 | 80,000 / 0 | 1216.5 MiB / 581.6 MB / 38 / 21.09%* |
| `T7-F64` | `mock-response` Short-Circuit (`EL=false`) | 64 | **64,280.5** `[58279, 64280, 67968]` | 0.96 / 0.46 / 0.84 / 1.03 / 1.62 / 202.41 | 5.03 | 80,000 / 0 | 1216.5 MiB / 232.0 MB / 40 / 0.24%* |
| `T7-T32` | `mock-response` Short-Circuit (`EL=true`) | 32 | **61,996.7** `[55922, 67755, 61997]` | 0.47 / 0.36 / 0.66 / 0.79 / 1.14 / 202.42 | 4.85 | 80,000 / 0 | 1208.3 MiB / 46.9 MB / 38 / 0.24%* |
| `T7-T64` | `mock-response` Short-Circuit (`EL=true`) | 64 | **58,573.2** `[60131, 58573, 57596]` | 0.98 / 0.51 / 0.98 / 1.18 / 1.81 / 202.11 | 4.58 | 80,000 / 0 | 1208.3 MiB / 239.9 MB / 39 / 0.20%* |

#### 3.2.4 Tier 8：4C/4G 大包流式 GET / POST（256KB / 1MB / 4MB，12s 持续压测，6 档）

| 档位 | 场景 | c | 中位 QPS `[R1, R2, R3]` | 相对直连保留率 | Avg / P50 / P90 / P95 / P99 / Max (ms) | MB/s | 2xx / Err | GW RSS / Heap / GC# / CPU% |
| --- | --- | ---: | --- | ---: | --- | ---: | --- | --- |
| `T8-G256KB` | Streaming GET 256KB (`EL=false`) | 20 | **20,134.0** `[19913, 20134, 20362]` | **77.5%** | 1.00 / 0.90 / 1.40 / 1.60 / 2.20 / 202.90 | **5,033.50** | 241,633 / 0 | 1217.5 MiB / 313.7 MB / 56 / **268.01%** |
| `T8-G1MB` | Streaming GET 1MB (`EL=false`) | 20 | **6,870.5** `[7273, 6870, 5876]` | **88.1%** | 2.90 / 2.40 / 3.90 / 4.80 / 6.50 / 207.90 | **6,870.46** | 83,469 / 0 | 1232.9 MiB / 138.2 MB / 66 / **330.79%** |
| `T8-G4MB` | Streaming GET 4MB (`EL=false`) | 20 | **1,370.6** `[1285, 1371, 1601]` | **78.6%** | 14.50 / 9.90 / 18.00 / 24.00 / 209.80 / 606.90 | **5,482.51** | 16,551 / 0 | 1252.4 MiB / 201.4 MB / 72 / **338.77%** |
| `T8-P256KB` | Streaming POST 256KB (`EL=false`) | 20 | **8,637.7** `[8638, 8840, 8100]` | **54.6%** | 2.30 / 1.60 / 2.90 / 3.60 / 5.50 / 408.30 | **2,159.63** | 103,682 / 0 | 1250.3 MiB / 303.8 MB / 80 / **249.73%** |
| `T8-P1MB` | Streaming POST 1MB (`EL=false`) | 20 | **2,647.7** `[2648, 2708, 2309]` | **48.9%** | 7.50 / 4.40 / 7.70 / 9.60 / 205.60 / 704.50 | **2,647.77** | 32,092 / 0 | 1251.3 MiB / 385.2 MB / 85 / **309.70%** |
| `T8-P4MB` | Streaming POST 4MB (`EL=false`) | 20 | **859.1** `[899, 859, 856]` | **62.5%** | 23.10 / 13.80 / 26.20 / 34.30 / 258.90 / 812.50 | **3,436.49** | 10,417 / 0 | 1250.3 MiB / 111.6 MB / 91 / **409.58%** |

> 4C/4G 网关在 1MB 大包流式 GET 达到 **6.87 GB/s（6,870.46 MB/s，直连保留率 88.1%）**，4MB 流式 POST 达到 **3.44 GB/s（3,436.49 MB/s）**；从 0 插件稳态（1,165 MiB）到 4MB 满载流式（1,252 MiB），容器 RSS 增量 **< 90 MiB**，验证零整包堆缓冲与稳定背压。

#### 3.2.5 Tier 9：内置 Java 插件 vs Docker Python TCP Runner（4 档）

| 档位 | 场景 | c | 中位 QPS `[R1, R2, R3]` | Avg / P50 / P90 / P95 / P99 / Max (ms) | MB/s | 2xx / 4xx(3轮) / 5xx | GW RSS / Heap / GC# / Runner RSS |
| --- | --- | ---: | --- | --- | ---: | --- | --- |
| `T9-J16` | 内置 Java Tag Plugin (`EL=false`) | 16 | **35,325.5** `[35326, 27324, 41908]` | 0.45 / 0.42 / 0.66 / 0.76 / 1.03 / 5.09 | 4.55 | 30,000 / `[0,0,0]` / 0 | 1249.3 MiB / 425.1 MB / 92 / — |
| `T9-P16` | Docker Python TCP Runner (`EL=false`) | 16 | **24,237.2** `[20120, 24237, 24280]` | 0.66 / 0.57 / 1.09 / 1.31 / 1.94 / 4.03 | 3.17 | 10,000 / `[4,0,0]` / 0 | 1276.9 MiB / 303.4 MB / 93 / 11.01 MiB |
| `T9-J32` | 内置 Java Tag Plugin (`EL=false`) | 32 | **47,664.6** `[47665, 50494, 32881]` | 0.67 / 0.58 / 1.03 / 1.29 / 2.02 / 204.18 | 6.14 | 30,000 / `[0,0,0]` / 0 | 1278.0 MiB / 618.8 MB / 94 / — |
| `T9-P32` | Docker Python TCP Runner (`EL=false`) | 32 | **19,332.8** `[19333, 21349, 15571]` | 1.65 / 1.32 / 3.13 / 3.86 / 5.52 / 29.28 | 2.53 | 9,998 / `[1,2,2]` / 0 | 1278.0 MiB / 481.1 MB / 95 / 11.01 MiB |

#### 3.2.6 2C/2G 同口径公平对照（对标历史 2C/2G `c=50` 6,800 QPS 基线，4 档）

| 档位 | 场景 | c | 中位 QPS `[R1, R2, R3]` | 相对历史 6,800 QPS | Avg / P50 / P90 / P95 / P99 / Max (ms) | MB/s | 2xx / Err | GW RSS / Heap / GC# / CPU% |
| --- | --- | ---: | --- | ---: | --- | ---: | --- | --- |
| `2C-HF` | 2C/2G 0-Plugin `hey` 15s (`EL=false`) | 50 | **37,879.0** `[38311, 37879, 35406]` | **5.57×** | 1.30 / 0.80 / 1.90 / 2.30 / 5.20 / 215.80 | 0.40 | 568,221 / 0 | 623.9 MiB / 242.2 MB / 61 / **188.14%** |
| `2C-HT` | 2C/2G 0-Plugin `hey` 15s (`EL=true`) | 50 | **41,940.0** `[43224, 41940, 39259]` | **6.17×** | 1.20 / 0.80 / 1.80 / 2.20 / 3.30 / 208.40 | 0.44 | 629,149 / 0 | 624.1 MiB / 99.0 MB / 66 / **133.23%** |
| `2C-RF` | 2C/2G 0-Plugin `roverctl` (`EL=false`) | 50 | **39,845.3** `[37552, 39845, 44270]` | 5.86× | 1.17 / 0.69 / 1.47 / 1.96 / 2.92 / 203.15 | 4.18 | 40,000 / 0 | 624.8 MiB / 202.5 MB / 65 / 0.21%* |
| `2C-RT` | 2C/2G 0-Plugin `roverctl` (`EL=true`) | 50 | **41,303.4** `[41496, 9987, 41303]` | 6.07× | 1.02 / 0.72 / 1.35 / 1.64 / 2.37 / 202.57 | 4.33 | 40,000 / 0 | 624.2 MiB / 19.1 MB / 70 / 0.23%* |

> **公平对照里程碑**：同样 `2 CPU / 2 GB`、`c=50`、`hey` 持续压测口径下，Gateway 吞吐从 2026-08 Netty 初版 **6,800 QPS**（以及更早 JDK 出站 **2,100 QPS**）跃升至 **37,879 QPS（`EL=false`，5.57×）** 与 **41,940 QPS（`EL=true`，6.17×）**，P50 从 `5.6 ms` 降至 **`0.80 ms`**，15 秒持续压测 56.8 万~62.9 万次请求 **100.000% 2xx、0 错误**。

### 3.3 实测异常排查与诚实备注（零掩盖）

1. **Tier 9 Python TCP Runner 极少量 4xx（0.015%）定位说明**：
   - 全部 54 档中，**52 档全部达成 100.000% 2xx（0 4xx / 0 5xx / 0 连接错误）**；仅在 Tier 9 的外部 Python TCP Runner 场景累计 60,000 次请求中出现 **9 次 4xx（0.015%）**——`T9-P16` 3 轮 30,000 次请求出现 4 个 4xx（`[4, 0, 0]`），`T9-P32` 3 轮 30,000 次请求出现 5 个 4xx（`[1, 2, 2]`），全程 **0 个 5xx、0 个连接错误**。
   - 同步在 Gateway `/_manage/metrics` 观测到 `gateway_errors.routeUnmatched` 精确增加 12（含预热）。排查代码定位到 `GatewayRequestContext.java:128` 的 `private RouteConfig route;` 字段非 `volatile`，在 ARM64 弱内存模型叠加 `ext-plugin-pre-req` 异步跨线程切换（`rover-biz-*` → `rover-ext-plugin-*`）时存在极小概率可见性边界，导致 `UpstreamSelectFilter:59` 判空返回 404。该边界已如实记录，供后续热路径线程安全加固修复。
2. **`docker stats` CPU 采样口径与容器 RSS 说明（表中 `*` 标注项）**：
   - `roverctl bench` 在 4C/4G Linux Epoll 下的短时 40k 请求仅耗时 `~0.7s` 即结束，1 秒后触发的 `docker stats` 采样落在空闲窗口（因此显示 `~0.2%`）；所有持续时长超过 1 秒的档位均准确采得真实满载 CPU%：**Tier 8 大包流式 12s 持续压测 `249.7%–409.6%`**、**2C/2G `hey` 15s 持续压测 `188.1%`（`EL=false`）/ `133.2%`（`EL=true`）**、**TLS 入站 `115.0%`**。
   - 容器 RSS 因显式配置 `-XX:+AlwaysPreTouch` 预先触达 1 GiB（4C/4G）或 512 MiB（2C/2G）堆内存页，因此 4C/4G 稳态 RSS 为 `1,165–1,278 MiB`（占 4 GiB 限额 `~29%–31%`），2C/2G 稳态 RSS 为 `624 MiB`（占 2 GiB 限额 `~30.5%`）。
3. **跨容器 `EL=false` vs `EL=true` 表现差异**：
   - 2C/2G 紧算力、1,000 Radix 路由（`53.9k` vs `45.6k`）、HTTPS/TLS（`38.3k` vs `32.3k`）和 `mock-response` c=32（`62.0k` vs `60.6k`）下，`EL=true` 消除线程切换收益显著；
   - 4C/4G 部分多核 HTTP/1.1 透传/插件及 gRPC 场景（`T1-F64` `55.8k` vs `48.5k`、`T2-F32` `56.7k` vs `29.0k`、`T5-gRPC` `33.9k` vs `28.5k`）下，默认的 `EL=false` 将过滤链执行与 4 个 Epoll EventLoop 流水线化并行，吞吐反而更高且波动更小。

---

## 4. 核心性能优化关键代码前后对比（7 项核心改动）

以下 7 项核心改动完整串联了 Rover Gateway 从早期 2C/2G 约 `6,800 QPS` 跃升至当前 2C/2G `37.9k–41.9k QPS`、4C/4G `55.8k–64.3k QPS`（原生 `72.5k–147.8k QPS`）的真实演进路径，所有代码片段均逐行核对自 `master` 真实提交历史。

### 4.1 默认 `INFO` 日志与 Netty/Hikari 降噪（`3dd888f`，+2.3~2.5× QPS）

- **改动文件**：`rover-gateway-bootstrap/src/main/resources/logback.xml`、`rover-nameserver-bootstrap/src/main/resources/logback.xml`
- **优化前瓶颈**：shaded fat jar 未内置 `logback.xml`，SLF4J + Logback 退回默认 `DEBUG` 级别；每次请求均触发 Netty `ByteBuf` / `HttpObjectDecoder` / `PooledByteBufAllocator` 等 `DEBUG` 级别字符串拼接与同步控制台刷写，将吞吐腰斩至 24–27k QPS。
- **优化后**：内置默认 `INFO` 级别配置（支持 `-Drover.log.level=DEBUG` 按需打开），并将 `io.netty` 与 `com.zaxxer.hikari` 压低至 `WARN`：

```xml
<!-- After (3dd888f) -->
<configuration>
    <appender name="CONSOLE" class="ch.qos.logback.core.ConsoleAppender">
        <encoder>
            <pattern>%d{HH:mm:ss.SSS} [%thread] %-5level %logger{36} - %msg%n</pattern>
        </encoder>
    </appender>
    <logger name="io.netty" level="WARN"/>
    <logger name="com.zaxxer.hikari" level="WARN"/>
    <root level="${rover.log.level:-INFO}">
        <appender-ref ref="CONSOLE"/>
    </root>
</configuration>
```

### 4.2 `FinalResponseWindow` 热路径去锁 + `LongAdder` 在途计数（`a3fe619`）

- **改动文件**：
  - `rover-gateway-core/src/main/java/com/rover/gateway/core/metrics/FinalResponseWindow.java`
  - `rover-gateway-core/src/main/java/com/rover/gateway/core/metrics/MetricsRegistry.java`
- **优化前瓶颈**：所有 EventLoop 线程完成请求时争抢同一秒槽的 `synchronized (slot)` 锁，同时 `MetricsRegistry.inflightRequests` 与 `NettyUpstreamClient.inFlight` 使用单变量 `AtomicInteger` 做 CAS 自增/自减，在多核高并发下引发严重 CPU cache-line 乒乓。
- **前后代码对比**：

```java
// Before: 每请求进入 synchronized (slot) 串行化
public void record(long completedAtMillis, int status, long durationMillis, ResponseObservation observation) {
    long second = Math.floorDiv(completedAtMillis, MILLIS_PER_SECOND);
    Slot slot = slots[(int) Math.floorMod(second, slots.length)];
    synchronized (slot) {
        if (slot.second > second) return;
        if (slot.second != second) slot.reset(second);
        Counts counts = slot.rows.computeIfAbsent(Key.of(observation), k -> new Counts());
        counts.add(status, durationMillis, observation);
    }
}

// After (a3fe619): 仅秒切换瞬间双重检查替换不可变 SecondBucket，热路径全 LongAdder 无锁 + O(1) 前导零分桶
public void record(long completedAtMillis, int status, long durationMillis, ResponseObservation observation) {
    long second = Math.floorDiv(completedAtMillis, MILLIS_PER_SECOND);
    Slot slot = slots[(int) Math.floorMod(second, slots.length)];
    SecondBucket bucket = slot.getOrAdvance(second);
    if (bucket == null) return;
    BucketCounts counts = bucket.resolveOrDrop(Key.of(observation));
    if (counts == null) return;
    counts.add(status, durationMillis, observation); // 内部使用 LongAdder + histogramIndex() 位运算 O(1)
}
```

```java
// MetricsRegistry.java — Before: 单变量 AtomicInteger 跨核 CAS 争用
final AtomicInteger inflightRequests = new AtomicInteger();
inflightRequests.incrementAndGet();
inflightRequests.updateAndGet(v -> Math.max(0, v - 1));

// After (a3fe619): 分片 LongAdder 写入无争用，读快照时再夹零
final InflightCounter inflightRequests = new InflightCounter(); // 内部持有 LongAdder
inflightRequests.increment();
inflightRequests.decrement();
```

### 4.3 `InboundRequestStall` 零每请求定时任务 + `GatewayRequestContext` 懒分配（`0520305`、`dea3047`）

- **改动文件**：
  - `rover-gateway-core/src/main/java/com/rover/gateway/core/server/InboundRequestStall.java`
  - `rover-gateway-core/src/main/java/com/rover/gateway/core/filter/GatewayRequestContext.java`
  - `rover-gateway-core/src/main/java/com/rover/gateway/core/server/GatewayHttpServer.java`
- **优化前瓶颈**：
  1. 每条入站请求都要在 EventLoop 优先级队列里 `schedule(...)` + `cancel(...)` 一个 `ScheduledFuture`，高 QPS 下每秒制造并取消数万定时任务节点；
  2. 每个 `GatewayRequestContext` 构造阶段无条件 `new HashMap<>()` + 2 个 `new ArrayList<>()`（`attributes`、`phases`、`attempts`），即使 0 插件透传或短路请求根本不用；
  3. Worker 线程数写死默认 `2 * CPU`，容器与高核环境下无法按 `[2, 16]` 收敛或按需调优 `workerThreads`。
- **前后代码对比**：

```java
// InboundRequestStall.java — Before: 每请求创建并取消一个 Netty ScheduledFuture
ScheduledFuture<?> future = channel.eventLoop().schedule(() -> ..., timeoutMillis, TimeUnit.MILLISECONDS);
// cancel 时: future.cancel(false);

// After (0520305 + dea3047): 每连接复用一个 Watch 槽位 + 单次无锁 deadlineNanos 写入 + 后台低频 Sweeper
Watch watch = channel.attr(STALL).get();
if (watch != null) {
    watch.cancel(); // 仅一次 volatile/AtomicLongFieldUpdater 写 0，热路径零对象分配
}
```

```java
// GatewayRequestContext.java — Before: 构造时即分配 3 个集合
private final Map<String, Object> attributes = new HashMap<>();
private final List<Phase> phases = new ArrayList<>();
private final List<ResponseObservation.Attempt> attempts = new ArrayList<>();

// After (0520305): 全部按需懒分配，读取空态零分配返回 null / List.of()
private Map<String, Object> attributes; // setAttribute() / getAttributes() 时才初始化
private List<Phase> phases;             // markPhase() 开启时才初始化
private List<ResponseObservation.Attempt> attempts; // recordAttempt() 时才初始化
```

### 4.4 单 EventLoop 无锁出站连接池 `EventLoopChannelPool` + 时间轮 `UpstreamTimeoutWheel` + 零拷贝空 Body 路径（`e564db8`、`dea3047`）

- **改动文件**：
  - `rover-gateway-core/src/main/java/com/rover/gateway/core/proxy/EventLoopChannelPool.java`
  - `rover-gateway-core/src/main/java/com/rover/gateway/core/proxy/UpstreamTimeoutWheel.java`
  - `rover-gateway-core/src/main/java/com/rover/gateway/core/proxy/NettyUpstreamClient.java`
  - `rover-gateway-core/src/main/java/com/rover/gateway/core/proxy/ParsedTarget.java`
  - `rover-gateway-core/src/main/java/com/rover/gateway/core/proxy/ProxyHeaderSupport.java`
  - `rover-gateway-core/src/main/java/com/rover/gateway/core/proxy/InboundBodyPipe.java`
- **优化前瓶颈**：
  1. Netty 标准 `FixedChannelPool` 即使在同一 EventLoop 上也执行 `Future` 分配、健康检查任务与同步封装；
  2. 每次出站请求调用 `URI.create(targetUrl)` 触发正则解析与多对象分配；
  3. 每次出站请求在 EventLoop 调度 `ScheduledFuture` 做流超时控制；
  4. 空请求体（`GET` / `HEAD` / `Content-Length: 0`）先构造 `DefaultHttpRequest` 再全量复制 headers 到 `DefaultFullHttpRequest` 两次拷贝，并挂载 `InboundBodyPipe` Lambda 回调。
- **前后代码对比**：

```java
// NettyUpstreamClient.java — Before: FixedChannelPool + URI.create + EventLoop ScheduledFuture + 双重头拷贝
private final ConcurrentHashMap<PoolKey, FixedChannelPool> pools = new ConcurrentHashMap<>();
URI uri = parseHttpTarget(effectiveTargetUrl);
FixedChannelPool pool = pools.computeIfAbsent(new PoolKey(loop, uri.getHost(), port, tls), this::newPool);
exchange.streamIdleTimeout = exchange.upstream.eventLoop().schedule(..., idleSeconds, TimeUnit.SECONDS);

HttpRequest outbound = ProxyHeaderSupport.buildOutboundRequest(...);
if (emptyBody) {
    DefaultFullHttpRequest full = new DefaultFullHttpRequest(..., Unpooled.EMPTY_BUFFER);
    full.headers().set(outbound.headers()); // 第二次全量头拷贝
    write = exchange.upstream.writeAndFlush(full);
    body.attach(HttpContent::release);
}

// After (e564db8): 单 EventLoop 无锁 ArrayDeque 连接池 + HashedWheelTimer + ParsedTarget + 一次构造直发
private final ConcurrentHashMap<PoolKey, EventLoopChannelPool> pools = new ConcurrentHashMap<>();
private final UpstreamTimeoutWheel timeoutWheel;
ParsedTarget target = ParsedTarget.parse(effectiveTargetUrl); // 无 URI 正则开销
EventLoopChannelPool pool = pools.get(poolKey); // 先无锁读，miss 再 computeIfAbsent
exchange.streamIdleTimeout = scheduleExchangeTimeout(exchange, idleSeconds, TimeUnit.SECONDS, ...); // O(1) 时间轮

if (ProxyHeaderSupport.isEmptyBodyRequest(request)) {
    DefaultFullHttpRequest full = ProxyHeaderSupport.buildEmptyOutboundRequest(
            exchange.clientCtx, request, target, exchange.options.requestContext());
    write = exchange.upstream.writeAndFlush(full); // 一次分配直接落盘发送
    body.attachDiscard();                          // 零 Lambda 分配丢弃空尾帧
}
```

### 4.5 `FullHttpRequest` 显式释放与 `HttpRequest` 消费守卫（`d639d57`）

- **改动文件**：`rover-gateway-core/src/main/java/com/rover/gateway/core/server/GatewayHttpServerHandler.java`
- **问题与修复**：入站 `FullHttpRequest` 在拷贝 `retainedDuplicate()` 交给流式管道后未释放原对象，高并发下引发 Netty 堆外直接内存泄漏告警与内存攀升。修复后 `onHeaders` 处理非 `HttpContent` 帧后直接 `return`；处理 `FullHttpRequest` 时在 `try { onContent(ctx, copy); } finally { ReferenceCountUtil.safeRelease(content); }` 中确保原帧零泄漏。

### 4.6 Radix Tree $O(L)$ 路由 + Aho-Corasick 线性防 ReDoS WAF + 编译态插件链（`e695dc3`、`60904b0`、`1468a17`）

- **核心架构升级**：
  - 路由匹配从 $O(N)$ 线性遍历升级为压缩前缀树 `RadixRouteMatcher`（1,000 条路由命中第 1,000 条动态 `:id` 路由仍保持原生 **73,029 QPS**、4C/4G **53,865 QPS**，与单路由几乎无差异）；
  - `waf` 插件使用 Aho-Corasick 自动机执行 $O(N)$ 线性多模式扫描，面对 1,910B 恶意 ReDoS 载荷无正则回溯退化（原生 **65,830 QPS**、4C/4G **37,202 QPS**，0 阻塞）；
  - 路由插件配置在应用时一次性编译为不可变 `CompiledRoutePluginChain`，热路径仅按优先级数组下标顺序推进（0 插件快路径 `7.77 ns/op`，5 插件链净开销 `+0.736 µs/req`），零 JSON 反序列化。

### 4.7 端到端多路复用 HTTP/2（`h2` / `h2c`）与 gRPC（`grpc` / `grpcs`）（`af288f2`、`962f499`）

- **核心架构升级**：
  - 入站新增 `CleartextHttp2Detector`，在同一端口自动识别 HTTP/1.1 与明文 HTTP/2（`h2c` prior-knowledge），TLS 端口通过 ALPN 同时支持 `h2` 与 `http/1.1`；
  - 出站新增 `NettyHttp2OutboundPool` + `NettyHttp2ProxyClient`，按 `(EventLoop, host, port, tls)` 维护单连接多路复用 HTTP/2 连接，完整透传 gRPC `5-byte` 帧、双向流式正文、`Trailers`（含 `grpc-status` / `grpc-message`）与 `Trailers-Only` 响应。4C/4G 端到端实测 `h2c://` **37,419 QPS / P99 2.34 ms**、`grpc://` **33,903 QPS / P99 2.65 ms**（100% 2xx）。

---

## 5. 一键复现基准测试

### 5.1 进程内 Netty 数据面回归基准套件（8–12 秒）

基准套件已集成在 `rover-gateway-core` 的 JUnit 5 测试中（含端到端功能探针校验与回归保护阈值）：

```bash
# 1. 若本地仓库尚未安装最新依赖模块，先离线安装公共模块（仅首次需要）
mvn -o install -DskipTests -pl rover-common,rover-nameserver-client -am

# 2. 运行 Checkstyle 门禁 + 真实 Netty 数据面基准套件
mvn -o checkstyle:check test -pl rover-gateway-core \
  -Dtest=GatewayDataPlaneBenchmarkTest \
  -Dsurefire.failIfNoSpecifiedTests=false
```

### 5.2 Docker 4C/4G 与跨进程压测复现

若需要在 Docker 4C/4G（或 2C/2G）Linux Epoll 隔离环境下复现完整 54 档压测、大包流式 GET/POST 或 `roverctl bench` / `hey` 长稳压测，请参见 [性能测试指南](./benchmark-guide.zh-CN.md) 与 [性能报告与压测总览](./performance-report.zh-CN.md)。

---

## 6. 生产调优建议

### 6.1 Netty 传输层与线程/连接池参数（`rover-gateway.yml`）

```yaml
rover:
  gateway:
    server:
      # 生产 Linux 推荐 auto（自动加载 Epoll 原生传输）；显式锁死可用 epoll，macOS 自动选 kqueue
      ioTransport: auto
      # Netty Worker EventLoop 线程数；0 表示按 CPU 核数自动收敛至 [2, 16]，避免高核数机器 2×CPU 过度抢占
      workerThreads: 0
      # 默认 false（使用独立业务线程池隔离潜在阻塞 Filter）。
      # 若确认全链路均为纯非阻塞内置插件（无 JDBC/同步 HTTP/Thread.sleep），可按目标场景实测评估开启 true（2C 紧算力、TLS、大路由表收益明显）
      dispatchOnEventLoop: false
      # 在途并发闸门：默认 max(64, CPU*8)。按「目标峰值 QPS × 上游平均 RT(秒) × 1.5~2」设置，避免过小误报 503 或过大拖垮内存
      maxInflight: 512
      idleTimeoutSeconds: 60
      requestIdleTimeoutSeconds: 30
    proxy:
      # 强制 HTTP/HTTPS/WSS/HTTP2(h2/h2c)/gRPC(grpc/grpcs) 上游全部走 Netty 异步流式出站（已原生支持出站 TLS/SNI、ALPN h2、多路复用与 gRPC 双向流/Trailers）
      outbound: netty
      # 按「每条 EventLoop × 每个后端 host:port」建池，默认 64。高并发少上游场景可调至 128~256，注意同时放开 OS ulimit -n
      maxConnectionsPerEventLoop: 128
      # 单池耗尽时排队上限，默认 256；建议与 maxInflight 同量级，避免无界堆积放大尾延迟
      maxPendingAcquires: 512
      idleTimeoutSeconds: 60
    filters:
      # 高吞吐压测或生产由外围采集器（Envoy/LB/Prometheus）承接访问日志时设为 false，彻底摘除 AccessLogFilter
      accessLog: false
    metrics:
      enabled: true
      windowSeconds: 300
    trace:
      # 默认 sampleRate=0.0 仅抓慢请求；生产切勿在万级 QPS 下将 sampleRate 设为 1.0
      enabled: true
      slowThresholdMillis: 100
      sampleRate: 0.0
```

关键 JVM `-D` 覆盖项（对应 `GatewaySystemProperties`）：
- `-Drover.gateway.ioTransport=auto`（或 `epoll`）
- `-Drover.gateway.workerThreads=0`（0=自动收敛 `[2, 16]`，可显式指定 `1~256`）
- `-Drover.gateway.bizThreads=<核数或 2×核数>`（默认 `max(4, CPU)`）
- `-Drover.gateway.maxInflight=512`
- `-Drover.gateway.dispatchOnEventLoop=true`（仅纯非阻塞插件链路按需开启）
- `-Drover.gateway.proxy.maxConnectionsPerEventLoop=128`

### 6.2 JVM 生产启动参数（Java 17+ / 25）

```bash
java \
  -Xms2g -Xmx2g \
  -XX:+UseG1GC \
  -XX:MaxGCPauseMillis=20 \
  -XX:+ParallelRefProcEnabled \
  -XX:+AlwaysPreTouch \
  -XX:MaxDirectMemorySize=1g \
  -Dio.netty.allocator.type=pooled \
  -Dio.netty.leakDetection.level=disabled \
  -jar rover-gateway-bootstrap/target/app.jar
```

调优要点：
1. **堆与堆外分离规划**：Netty 默认使用池化直接内存（`PooledByteBufAllocator`），大响应/高并发流式代理场景需为容器预留至少 `30%~40%` 堆外内存，并显式设置 `-XX:MaxDirectMemorySize` 防止容器 OOMKilled（如 4C/4G 容器采用 `-Xms1g -Xmx1g -XX:MaxDirectMemorySize=1g`，实测 4MB 满载流式稳态 RSS `1,252 MiB` 远低于 4 GiB 上限）。
2. **低延迟 GC 选择**：中小堆（1–8 GB）首选 G1GC + `-XX:MaxGCPauseMillis=20`；若追求极低 P999 尾延迟且内存充裕（>= 8 GB），可评估 `-XX:+UseZGC`。
3. **启动预触页与泄漏检测**：生产开启 `-XX:+AlwaysPreTouch` 避免流量冷启动缺页抖动；压测与生产保持 `-Dio.netty.leakDetection.level=disabled`（默认 `simple` 会抽样捕获堆栈，仅灰度排查内存泄漏时开 `paranoid`）。

### 6.3 存储层调优（SQLite / MySQL / PostgreSQL）

Gateway 运行时配置变更、路由版本历史与实例隔离状态通过 `DatabaseConfig` 持久化（**仅管理面读写，不参与数据面热路径**），不同规模部署建议如下：

| 存储后端 | 适用场景 | 核心配置与调优建议 |
| --- | --- | --- |
| **SQLite（默认嵌入式）** | 单节点边缘网关、开发/测试、中小团队轻量上线 | Gateway 默认单文件事务库，Admin 默认 SQLite WAL；单实例写并发天然串行，默认连接池 `maxPoolSize=4`（单节点写入密集可设为 `1~2` 减少 `SQLITE_BUSY` 竞争）；确保 `.db` 位于本地 SSD 而非 NFS/网络盘 |
| **MySQL 8.x** | 多节点集群部署、共享路由与运维审计表空间 | 使用 `jdbc:mysql://host:3306/rover?useUnicode=true&characterEncoding=utf8&useSSL=true&rewriteBatchedStatements=true&cachePrepStmts=true&prepStmtCacheSize=250`；`maxPoolSize` 按单实例控制面并发设为 `8~16`（默认 `10`），避免多网关实例把数据库总连接数打满；InnoDB `innodb_flush_log_at_trx_commit=1` 保障配置变更强持久 |
| **PostgreSQL 14+** | 云原生集群、高并发 Admin 审计与查询场景 | 使用 `jdbc:postgresql://host:5432/rover?reWriteBatchedInserts=true&prepareThreshold=3`；网关控制面连接池保持 `8~16`，集群超过 20 个网关实例时建议前置 PgBouncer（transaction pooling）统一收敛数据库连接 |

### 6.4 零分配自定义插件开发清单（Zero-Allocation Plugin Checklist）

在扩展自定义 `RoutePluginFactory` / `RoutePlugin` 时，请遵循与内置插件一致的热路径规范：

- [ ] **配置解析全前置到 `create(Map<String, Object>)`**：正则 `Pattern.compile`、CIDR 网段解析、密钥 `byte[]` 预编码、Header 白名单校验、`Set`/`Map` 不可变快照必须在编译期完成，禁止在 `execute()` 中反复解析配置或 `String.split()`。
- [ ] **热路径严禁阻塞调用**：禁止在 `execute()` 中执行 `Thread.sleep`、同步 JDBC、阻塞 `HttpClient.send()` 或锁竞争 I/O；异步延迟/旁路调用应使用 Netty `EventLoop` 定时任务或有界异步池并返回 `CompletableFuture<Void>`。
- [ ] **复用不可变常量与预编码对象**：静态响应头、拒绝状态码与正文、常量 `CompletableFuture.completedFuture(null)` 抽离为 `static final` 字段，避免每次请求构造临时 `HashMap` / `ArrayList`。
- [ ] **避免无意义的字节/字符串拷贝**：优先按需读取指定 `context.requestHeader(name)`，未命中条件尽早直接 `return chain.doFilter(context)`；需要校验密钥/签名时使用 `MessageDigest.isEqual` 兼顾恒定时间安全与低开销。
- [ ] **按需登记响应头改写**：`GatewayRequestContext` 的 `responseHeaderOps` 为懒分配；无响应改写需求的插件不要调用 `addResponseHeaderOp`，保持零分配快速路径。
- [ ] **实现 `close()` 释放托管资源**：若插件在 `create()` 中持有独立线程池、缓存或网络连接，务必覆写 `RoutePlugin.close()`，确保热更新回滚或快照切换时零资源泄漏。
