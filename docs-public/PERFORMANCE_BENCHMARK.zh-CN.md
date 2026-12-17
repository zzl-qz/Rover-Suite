# Rover Gateway Netty 数据面性能基准与生产调优指南

> 本文档完整沉淀 Rover Gateway 的五层真实实测证据：**原生 macOS 进程内/跨进程数据面基准（A–H）**、**Docker 4C/4G Linux 原生 Epoll 全档位基线压测（Tier 0~9 + 2C/2G 公平对照，54 档 × 3 轮 = 162 轮）**、**Wave 1 + Wave 2 极致压榨实战（Baseline `1d36c40` → Wave 1 `365a79b` → Wave 2 `f7bfebc` 三代全量 54 档 + 15s 稳态长压 + 三轮 JFR 极限 CPU 归因 + 8 笔核心提交代码对照，Wave 2 全部 54/54 档达成 100.000% 2xx / 0 错误）**、**Phase 3 性能桂冠与企业级全功能真机压测（原生 BoringSSL +87.1% 握手 / Netty EventLoop + 原生 UDS / 异步访问日志・Gzip・Proxy-Cache・Lettuce Redis 限流・RS256 双口径 / Generational ZGC 40µs 最大 STW / Rover vs Nginx 1.31.11 1v1 同机横评 + 6 大全真多容器 E2E 验证）**，以及**生产级 JVM / Netty / 存储调优建议**。所有数字均直接来自可复现的实测输出，不含估算值。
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

1. **Tier 9 Python TCP Runner 基线 4xx（0.015%）——已在 Wave 1 (`63446a8`) 根治清零（60,000/60,000 = 100.000% 2xx）**：
   - 在 `master@03a0ecd` / `1d36c40` 基线轮次中，全部 54 档有 **52 档达成 100.000% 2xx**；仅 Tier 9 外部 Python TCP Runner 累计 60,000 次请求出现 **9 次 4xx（0.015%）**——`T9-P16` 3 轮 30,000 次请求出现 4 个 4xx（`[4, 0, 0]`），`T9-P32` 3 轮 30,000 次请求出现 5 个 4xx（`[1, 2, 2]`），全程 **0 个 5xx、0 个连接错误**。
   - 同步在 Gateway `/_manage/metrics` 观测到 `gateway_errors.routeUnmatched` 精确增加 12（含预热）。排查定位到 `GatewayRequestContext` 的 `private RouteConfig route;`（及关联上下文字段）非 `volatile`，在 ARM64 弱内存模型叠加 `ext-plugin-pre-req` 异步跨线程切换（`rover-biz-*` → `rover-ext-plugin-*`）时存在极小概率可见性边界，导致 `UpstreamSelectFilter` 判空返回 404。
   - **修复验证（已闭环）**：Wave 1 提交 `63446a8` 将 `GatewayRequestContext` 跨线程共享字段（`route`、`chosenUpstream`、`routeTarget`、`targetUrl`、`statusCode` 等）统一升级为 `volatile` 并补齐 `RequestContextConcurrencyVisibilityTest` 并发回归单测；在随后的 Wave 1 (`365a79b`) 与 Wave 2 (`f7bfebc`) 连续两代 Docker 4C/4G 真机验收中，`T9-P16`（`30,000/0/0`）与 `T9-P32`（`30,000/0/0`）均达成 **60,000/60,000 = 100.000% 2xx / 0 4xx / 0 5xx / 0 连接错误**（详见 [§5](#5-wave-1--wave-2-极致压榨实战三代实测对比--三轮-jfr-极限-cpu-归因--8-笔核心优化代码对照)）。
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

## 5. Wave 1 + Wave 2 极致压榨实战（三代实测对比 + 三轮 JFR 极限 CPU 归因 + 8 笔核心优化代码对照）

在 §3 基线（`1d36c40`）基础上，团队结合 JDK 25 `jdk.CPUTimeSample`（POSIX SIGPROF 真实 CPU 采样，无 safepoint 偏差，含 JNI/内核系统调用）、对象分配采样与 `JavaMonitorEnter` 锁争用追踪，连续推进 **Wave 1（5 笔提交，`f7cce32`..`365a79b`）** 与 **Wave 2（3 笔提交，`d11a95e`..`f7bfebc`）** 共 **8 笔极致性能优化提交**，全部通过 **1,298/1,298 单元测试 + 0 Checkstyle 违规**，并在完全相同的 Docker `--cpus=4 --memory=4g` / `--cpus=2 --memory=2g`（`maven:3.9-eclipse-temurin-25` Temurin `25.0.4.1`，Linux Native Epoll，`workerThreads=4`）环境中完成 **三代全量 54 档 × 3 轮 A/B 验收 + 三轮 15s 稳态长压 JFR 极限审计**。

### 5.1 三代 15s 稳态长压核心突破（零建连抖动真实吞吐 + CPU + 分配 + 锁争用）

相比 0.6~0.8s 短突发压测，15s 稳态长压能够彻底消除容器桥接冷建连抖动，真实反映网关稳态 CPU、内存分配速率与锁争用。三代演进实测如下：

| 稳态场景（15s 长压） | R1 Baseline (`1d36c40`) | R2 Wave 1 (`365a79b`) | R3 Wave 2 (`f7bfebc`) | 累计收益（Baseline → Wave 2） |
| --- | --- | --- | --- | --- |
| **T1 0-Plugin `c=64` `EL=true`** | 57,791 QPS / 199.2% CPU / 654 MB/s / 232 锁(35ms) | 58,843 QPS / 181.9% CPU / 454 MB/s / 5 锁 | **59,557 QPS（98.6% 直连）/ 157.6% CPU / 385 MB/s / 7 锁(0.55ms)** | **CPU -20.9%（较 ELF -36.1%）、分配 -41.1%、锁 -98.4%、GC 9→6** |
| **T3 7+1-Plugin + W3C `c=32`** | 46,431 QPS / 249.1% CPU / 1,162 MB/s / 936 锁(98ms) (ELF) | 54,430 QPS / 177.4% CPU / 705 MB/s / 5 锁 (ELT) | **50,867 QPS / 163.7% CPU / 562 MB/s / 10 锁(1.14ms) (ELT)** | **CPU -34.3%、分配 -51.6%、锁 -98.8%、GC 13→6** |
| **T8 4MB POST `c=20` `EL=false`** | 958.9 QPS / 352.7% CPU / 2,494 MB/s / 998 锁(879ms) | 1,115.3 QPS / 293.0% CPU / 48.0 MB/s / 20 锁(5.9ms) | **1,129.6 QPS（4,518 MB/s = 92.7% 直连）/ 238.6% CPU / 32.1 MB/s / 6 锁(0.64ms) / 0 GC** | **+17.8% QPS、CPU -32.3%（54 档 -52.0%）、分配降 78×、锁降 1,365×、0 GC** |
| **T8 4MB POST `c=20` `EL=true`** *(Wave 1 Pass-2 稳态对照)* | — | **1,245.0 QPS（4,980 MB/s = 98.8% 直连）/ 217.7% CPU / 0 锁 / 0 GC** | — *(Wave 2 已将 `EL=false` body 留在 EventLoop，趋近直连天花板)* | **4MB 流式 POST 最高达 4.98 GB/s（98.8% 直连），0 GC / 0 应用锁** |
| **T5 `h2c://` `c=32` `EL=false`** | 43,866 QPS / 329.9% CPU / 2,261 MB/s / 8,580 锁(471ms) | 50,662 QPS / 302.5% CPU / 392 MB/s / 13,867 锁(658ms) | **54,030 QPS（P99 1.57ms）/ 231.2% CPU / 319 MB/s / 22 锁(1.78ms)** | **+23.2%（较 54 档基线 +44.4%）、CPU -29.9%、分配 -85.9%、Pipeline 锁 13,838→0** |
| **T5 `h2c://` `c=32` `EL=true`** | — *(54 档基线 36,026)* | — *(54 档 W1 38,074)* | **55,392 QPS（P99 1.59ms）/ 181.3% CPU / 3 锁(0.18ms)** | **较 54 档基线 +53.8%、CPU 仅 181.3%（较 R1 ELF -45.0%）** |
| **T5 `grpc://` `c=32` `EL=false`** | 39,053 QPS / 336.7% CPU / 2,869 MB/s / 6,405 锁(393ms) | 41,607 QPS / 309.7% CPU / 765 MB/s / 9,179 锁(494ms) | **49,822 QPS（P99 1.70ms）/ 271.2% CPU / 655 MB/s / 98 锁(8.51ms)** | **+27.6%（较 54 档基线 +47.0%）、分配 -77.2%、Pipeline 锁 9,137→0** |
| **T5 `grpc://` `c=32` `EL=true`** | — *(54 档基线 28,460)* | 40,942 QPS / 225.7% CPU / 520 MB/s / 7 锁 | **48,388 QPS（P99 1.85ms）/ 203.3% CPU / 11 锁(0.89ms)** | **较 54 档基线 +70.0%、CPU 仅 203.3%（较 R1 ELF -39.6%）** |

### 5.2 三代全量 54 档 × 3 轮真机对比表（Baseline `1d36c40` → Wave 1 `365a79b` → Wave 2 `f7bfebc`）

Wave 2 全量验收核心亮点：
- **全部 54/54 档 × 3 轮 = 100.000% 2xx（0 个 4xx / 0 个 5xx / 0 个连接错误）**：包括 Tier 9 Python TCP Runner（`T9-P16` 30,000/0/0 + `T9-P32` 30,000/0/0 = **60,000/60,000 100.000% 2xx**），彻底根治基线 0.015% 4xx。
- **全套累计 GC 次数腰斩**：Main `EL=false` **95 → 52 → 45（-52.6%）**；2C/2G `EL=false` **65 → 48 → 38（-41.5%）**；2C/2G `EL=true` **70 → 44 → 38（-45.7%）**。
- **大包 CPU 暴降、核心档位全面刷新**：`T8-G4MB` CPU **339% → 190% → 179%（-47.2%）**、`T8-P4MB` CPU **410% → 277% → 197%（-52.0%）**、`2C-HT` CPU **133% → 122% → 105%（-21.1%）**、`2C-RF` 飙至 **49,523.4 QPS（+24.3%，旧版 2C/2G 6,800 QPS 的 7.3×）**、`T2-T32` 飙至 **50,861.8 QPS（+75.5%）**、`T7-F64` 达 **65,461.0 QPS**。

> **短突发毛刺说明（口径透明）**：macOS Docker Desktop / 虚拟化网桥在 0.6~0.8s 40k 短突发下偶发 1s~3.5s TCP SYN 重传毛刺，导致 `T1-T64`、`T3-T32` 等个别短突发档位中位偏低；真实稳态吞吐以 §5.1 的 15s 长压实测为准（`T1 EL=true c=64` **59,557 QPS**、`T3 EL=true c=32` **50,867~54,430 QPS**）。

| Tier | Base QPS | W1 QPS | W2 QPS | W2 / Base | W2 P50 / P99 (ms) | Base→W1→W2 MB/s | Base→W1→W2 CPU% | Base→W1→W2 GC# | W2 RSS (MiB) | W2 3R 2xx/Err/4xx |
| --- | ---: | ---: | ---: | ---: | --- | --- | --- | --- | ---: | --- |
| `T0-c16` | 57,622.8 | 45,539.4 | 57,477.1 | -0.3% | 0.25 / 0.71 | 7.4→5.8→7.3 | - | - | - | 120000/0/0 |
| `T0-c32` | 59,927.8 | 69,373.3 | 60,557.9 | +1.1% | 0.35 / 0.98 | 7.7→8.9→7.7 | - | - | - | 120000/0/0 |
| `T0-c64` | 60,384.8 | 42,421.0 | 52,027.2 | -13.8% | 0.42 / 1.42 | 7.7→5.4→6.7 | - | - | - | 120000/0/0 |
| `T0-c128` | 49,771.8 | 38,934.4 | 56,025.4 | +12.6% | 0.53 / 7.12 | 6.4→5.0→7.2 | - | - | - | 150000/0/0 |
| `T0-G256KB` | 25,968.1 | 21,104.9 | 24,216.8 | -6.7% | 0.70 / 1.60 | 6492.0→5276.2→6054.2 | - | - | - | 863863/0/0 |
| `T0-G1MB` | 7,798.0 | 7,171.3 | 7,371.4 | -5.5% | 1.60 / 4.60 | 7798.0→7171.3→7371.4 | - | - | - | 267204/0/0 |
| `T0-G4MB` | 1,744.3 | 1,517.7 | 1,723.5 | -1.2% | 6.10 / 208.30 | 6977.0→6070.8→6894.0 | - | - | - | 62600/0/0 |
| `T0-P256KB` | 15,811.8 | 11,211.0 | 15,222.4 | -3.7% | 0.80 / 2.20 | 3953.3→2803.0→3806.0 | - | - | - | 551721/0/0 |
| `T0-P1MB` | 5,410.6 | 4,477.8 | 4,738.6 | -12.4% | 2.00 / 16.20 | 5410.7→4477.9→4738.7 | - | - | - | 173068/0/0 |
| `T0-P4MB` | 1,375.3 | 1,260.3 | 1,218.7 | -11.4% | 6.50 / 255.90 | 5501.4→5041.1→4874.7 | - | - | - | 44008/0/0 |
| `T1-F16` | 41,570.4 | 41,509.4 | 38,882.5 | -6.5% | 0.38 / 1.00 | 4.4→4.3→4.1 | 0→0→0* | 11→10→10 | 1,169 | 120000/0/0 |
| `T1-F32` | 52,912.7 | 50,769.6 | 49,062.9 | -7.3% | 0.51 / 1.84 | 5.5→5.3→5.2 | 0→0→0* | 13→11→12 | 1,175 | 120000/0/0 |
| `T1-F64` | 55,785.8 | 49,641.2 | 47,320.7 | -15.2% | 0.69 / 2.84 | 5.8→5.2→5.0 | 0→0→0* | 15→13→13 | 1,175 | 120000/0/0 |
| `T1-F128` | 49,608.8 | 51,932.8 | 38,639.3 | -22.1% | 0.69 / 3.59 | 5.2→5.5→4.0 | 0→0→0* | 18→15→14 | 1,175 | 150000/0/0 |
| `T2-F32` | 56,733.3 | 56,780.6 | 51,121.4 | -9.9% | 0.54 / 1.83 | 5.6→5.6→5.1 | 0→0→0* | 20→16→15 | 1,181 | 120000/0/0 |
| `T2-F64` | 39,799.8 | 50,548.5 | **48,371.7** | **+21.5%** | 0.70 / 2.81 | 4.0→5.0→4.8 | 0→0→0* | 22→18→17 | 1,177 | 120000/0/0 |
| `T3-F32` | 50,366.8 | 53,979.3 | 43,860.0 | -12.9% | 0.53 / 1.77 | 5.0→5.4→4.4 | 0→0→0* | 25→19→18 | 1,183 | 120000/0/0 |
| `T3-F64` | 46,779.8 | 51,644.5 | 41,475.8 | -11.3% | 0.73 / 2.99 | 4.7→5.2→4.2 | 0→0→0* | 28→21→19 | 1,183 | 120000/0/0 |
| `T5-H2F` | 37,418.5 | 43,154.9 | **42,509.9** | **+13.6%** | 0.67 / 1.88 | 0.9→1.0→1.0 | 28→1→0* | 31→23→21 | 1,202 | 90000/0/0 |
| `T5-GRF` | 33,902.9 | 35,375.0 | **35,548.5** | **+4.9%** | 0.74 / 2.56 | 1.0→1.0→1.1 | 0→0→0* | 35→26→23 | 1,203 | 90000/0/0 |
| `T6-F32` | 37,202.3 | 29,578.0 | **37,388.4** | **+0.5%** | 0.73 / 2.83 | 3.9→3.1→3.9 | 0→0→0* | 37→27→24 | 1,204 | 45000/0/0 |
| `T7-F32` | 60,647.1 | 62,645.9 | 58,050.7 | -4.3% | 0.44 / 1.29 | 4.7→4.9→4.5 | 21→0→0* | 38→29→26 | 1,205 | 240000/0/0 |
| `T7-F64` | 64,280.5 | 63,329.7 | **65,461.0** | **+1.8%** | 0.49 / 1.71 | 5.0→5.0→5.1 | 0→0→0* | 40→30→27 | 1,204 | 240000/0/0 |
| `T8-G256KB` | 20,134.0 | 16,514.1 | 17,970.0 | -10.7% | 1.00 / 2.80 | 5033.5→4128.5→4492.5 | **268→205→202** | 56→37→32 | 1,205 | 631994/0/0 |
| `T8-G1MB` | 6,870.5 | 6,148.1 | **6,977.6** | **+1.6%** | 2.30 / 6.40 | 6870.5→6148.1→**6977.5** | **331→234→221** | 66→40→35 | 1,205 | 247350/0/0 |
| `T8-G4MB` | 1,370.6 | 1,603.7 | **1,603.0** | **+17.0%** | 7.10 / 209.50 | 5482.5→6414.9→**6412.1** | **339→190→179** | 72→41→36 | 1,237 | 57618/0/0 |
| `T8-P256KB` | 8,637.7 | 9,611.3 | 8,640.0 | +0.0% | 1.30 / 5.40 | 2159.6→2403.0→2160.2 | **250→235→177** | 80→46→39 | 1,238 | 324120/0/0 |
| `T8-P1MB` | 2,647.7 | 3,514.8 | **3,233.4** | **+22.1%** | 2.90 / 204.50 | 2647.8→3514.8→3233.5 | **310→285→208** | 85→48→40 | 1,237 | 124888/0/0 |
| `T8-P4MB` | 859.1 | 921.9 | 774.0 | -9.9% | 9.30 / 275.00 | 3436.5→3687.5→3096.1 | **410→277→197** | 91→49→41 | 1,237 | 29365/0/0 |
| `T9-J16` | 35,325.5 | 28,519.3 | 32,803.8 | -7.1% | 0.42 / 1.40 | 4.5→3.7→4.2 | 0→0→0* | 92→50→43 | 1,238 | 90000/0/0 |
| `T9-P16` | 24,237.2 | 20,253.3 | 18,094.9 | -25.3% | 0.76 / 2.71 | 3.2→2.6→2.4 | 0→0→0* | 93→50→43 | 1,253 | **30000/0/0** |
| `T9-J32` | 47,664.6 | 44,981.5 | 31,351.2 | -34.2% | 0.64 / 2.67 | 6.1→5.8→4.0 | 0→0→0* | 94→52→44 | 1,253 | 90000/0/0 |
| `T9-P32` | 19,332.8 | 23,323.5 | **19,733.4** | **+2.1%** | 1.18 / 5.24 | 2.5→3.0→2.6 | 0→0→0* | **95→52→45** | 1,253 | **30000/0/0** |
| `T1-T16` | 35,565.2 | 26,253.3 | 33,788.1 | -5.0% | 0.43 / 1.10 | 3.7→2.8→3.5 | 10→0→0* | 11→9→9 | 1,174 | 120000/0/0 |
| `T1-T32` | 47,164.6 | 44,070.7 | 39,888.1 | -15.4% | 0.62 / 2.58 | 5.0→4.6→4.2 | 0→0→0* | 13→11→11 | 1,176 | 120000/0/0 |
| `T1-T64` | 48,531.0 | 41,723.4 | 11,933.8 | -75.4% | 1.06 / 17.28 | 5.1→4.4→1.2 | 0→0→1* | 15→12→13 | 1,179 | 120000/0/0 |
| `T1-T128` | 46,656.3 | 39,447.1 | **49,658.4** | **+6.4%** | 0.87 / 5.00 | 4.9→4.1→5.2 | 0→1→0* | 18→14→15 | 1,179 | 150000/0/0 |
| `T2-T32` | 28,976.7 | 43,190.3 | **50,861.8** | **+75.5%** | 0.55 / 1.89 | 2.9→4.3→5.0 | 0→0→0* | 20→15→16 | 1,187 | 120000/0/0 |
| `T2-T64` | 39,764.4 | 42,027.0 | **47,413.6** | **+19.2%** | 0.68 / 2.64 | 3.9→4.2→4.7 | 0→0→0* | 22→17→17 | 1,187 | 120000/0/0 |
| `T3-T32` | 47,511.5 | 50,302.2 | 39,890.5 | -16.0% | 0.51 / 2.35 | 4.8→5.0→4.0 | 0→0→0* | 25→18→18 | 1,188 | 120000/0/0 |
| `T3-T64` | 47,066.6 | 45,923.1 | 35,900.9 | -23.7% | 0.75 / 3.43 | 4.7→4.6→3.6 | 0→0→0* | 28→20→20 | 1,189 | 120000/0/0 |
| `T5-H2T` | 36,026.1 | 38,074.4 | **37,648.0** | **+4.5%** | 0.73 / 2.33 | 0.9→0.9→0.9 | 31→0→0* | 31→22→21 | 1,200 | 90000/0/0 |
| `T5-GRT` | 28,459.9 | 25,608.6 | **30,129.9** | **+5.9%** | 0.91 / 2.97 | 0.8→0.8→0.9 | 0→55→0* | 34→24→23 | 1,205 | 90000/0/0 |
| `T6-T32` | 36,650.0 | 24,888.2 | 28,765.2 | -21.5% | 0.64 / 2.43 | 3.8→2.6→3.0 | 0→0→0* | 36→26→25 | 1,206 | 45000/0/0 |
| `T7-T32` | 61,996.7 | 55,919.7 | 52,216.8 | -15.8% | 0.44 / 1.53 | 4.8→4.4→4.1 | 0→1→0* | 38→27→26 | 1,206 | 240000/0/0 |
| `T7-T64` | 58,573.2 | 50,458.7 | 41,136.7 | -29.8% | 0.54 / 2.09 | 4.6→4.0→3.2 | 0→0→0* | **39→28→27** | 1,206 | 240000/0/0 |
| `T4-F32` | 45,584.1 | 45,873.2 | 37,524.9 | -17.7% | 0.57 / 2.12 | 4.8→4.8→3.9 | 0→0→0* | 11→10→10 | 1,176 | 120000/0/0 |
| `T4-T32` | 53,865.0 | 53,733.7 | 50,840.3 | -5.6% | 0.50 / 1.81 | 5.7→5.6→5.3 | 0→0→0* | 10→9→10 | 1,176 | 120000/0/0 |
| `T5-TLF` | 32,318.1 | 35,344.0 | 31,100.0 | -3.8% | 0.71 / 2.87 | 3.4→3.7→3.3 | 0→0→0* | 10→10→9 | 1,188 | 120000/0/0 |
| `T5-TLT` | 38,295.3 | 24,543.5 | 27,482.3 | -28.2% | 0.78 / 3.94 | 4.0→2.6→2.9 | 115→86→93 | 10→9→9 | 1,187 | 120000/0/0 |
| `2C-HF` | 37,879.0 | 38,438.8 | 35,110.4 | -7.3% | 0.80 / 4.20 | 0.4→0.4→0.4 | 188→188→194 | 61→45→36 | 622 | 1571130/0/0 |
| `2C-RF` | 39,845.3 | 39,719.6 | **49,523.4** | **+24.3%** *(7.3× 旧版)* | 0.61 / 2.88 | 4.2→4.2→5.2 | 0→0→0* | **65→48→38** | 624 | 120000/0/0 |
| `2C-HT` | 41,940.0 | 37,975.2 | 35,593.8 | -15.1% | 0.80 / 3.30 | 0.4→0.4→0.4 | **133→122→105** | 66→42→36 | 621 | 1668214/0/0 |
| `2C-RT` | 41,303.4 | 32,868.3 | 38,590.9 | -6.6% | 0.73 / 2.72 | 4.3→3.5→4.0 | 0→0→0* | **70→44→38** | 621 | 120000/0/0 |

### 5.3 Pass-3 JFR 极限 CPU 归因拆解（硬天花板铁证）

基于 JDK 25 `jdk.CPUTimeSample`（POSIX SIGPROF 真实 CPU 时间采样，含 JNI 与 Linux 内核系统调用）对 Wave 2 全部 7 组 15s 稳态长压按调用栈顶帧精确归类：

| Pass-3 稳态场景 | 实测 QPS / GW CPU% | 1. 内核 Syscall (JNI) | 2. Netty 框架与编解码 | 3. **Rover 网关代码 (`com.rover.*`)** | 4. JDK Runtime / Utils | 锁争用 (`JavaMonitorEnter`) |
| --- | --- | ---: | ---: | ---: | ---: | --- |
| `W2_T1_pass_c64_ELT` | **59,557** / 157.6% | **61.01%** | 22.54% | **6.12%** | 10.33% | 7 次 (0.55ms) |
| `W2_T3_full7_c32_ELT` | **50,867** / 163.7% | **55.26%** | 26.09% | **8.04%** *(8 插件合计 `<1.6%`)* | 10.62% | 10 次 (1.14ms) |
| `W2_T8_post4mb_c20_ELF` | **1,130 (4.52 GB/s)** / 238.6% | **88.79%** | 8.19% | **1.21%** | 1.82% | 6 次 (0.64ms) / **0 GC** |
| `W2_T5_h2c_c32_ELT` | **55,392** / 181.3% | **33.90%** | **48.21%** | **6.52%** | 11.37% | 3 次 (0.18ms) |
| `W2_T5_h2c_c32_ELF` | **54,030** / 231.2% | **37.35%** | **43.96%** | **5.70%** | 12.99% | 22 次 (1.78ms) *(Pipeline 锁 13,838→0)* |
| `W2_T5_grpc_c32_ELT` | **48,388** / 203.3% | **35.25%** | **49.08%** | **5.19%** | 10.48% | 11 次 (0.89ms) |
| `W2_T5_grpc_c32_ELF` | **49,822** / 271.2% | **34.12%** | **46.59%** | **6.87%** | 12.42% | 98 次 (8.51ms) *(Pipeline 锁 9,137→0)* |
| *(参考 R1 `P5` HTTPS/TLS)* | 42,188 / 244.3% | ~45.4% | ~37.5% | ~5.0% | **JDK TLS/Crypto + `engineLock` ~12% Exec** | 251 次 *(W1 已清 CHM 锁)* |

**Wave 2 热点清零 JFR 实锤与工程硬天花板结论**：
1. **HTTP/1.1 透传（`T1`）、8 插件全开（`T3`）与 4MB 大包流式（`T8`）已触及物理/框架硬天花板**：
   - `Rover` 全部业务源码仅占总 CPU 的 **1.21%（4MB POST）~ 6.12%（0-Plugin）~ 8.04%（8 插件 + W3C，其中 8 插件本身合计 `<1.6%`）**；其余 **92%~99%** 均为 Linux 内核 socket syscall（55%~89%）与 Netty 编解码/池化框架（8%~26%）。即使将全部网关业务代码删光，理论极限也仅能再省 `<6%~8%` CPU。
   - Wave 2 全部 P0 热点已实锤打穿：`W2_T8_post4mb_ELF` 中 `defaultEventExecutorGroup` CPU 从 `6.46% → 0.85%`、`ThreadPark` 从 `107,343 → 13,944`（-87%）、分配率 `2,494 → 48.0 → 32.1 MB/s`（降 78×）、锁争用降 1,365×、**0 GC**；`W2_T1` 中 `DefaultChannelPromise`（335 MB）、`HashMap$Node[]`（307 MB）、`ParsedTarget.tryFastParse`（302 MB）全部从热点榜消失；`W2_T3` 中 `DefaultHeaders$HeaderEntry` 从 `4,262 MB → 908 MB`（-78.7%）、`HttpHeaderValidationUtil` 从 `3.47% → 0.82%`（-76%）。
2. **HTTP/2 & gRPC（`T5`）已触及 Netty `Http2MultiplexHandler` 架构上限**：
   - `DefaultChannelPipeline.atomicRemoveFromHandlerList` 在 `EL=false` 下的 **13,838 次 / 9,137 次**锁争用彻底归 **0**；`HttpConversionUtil.toLowercaseMap`（3.44 GB）彻底消灭；`AdaptiveRecvByteBufAllocator$HandleImpl` 从 `3,314 MB → 98 MB`（降 34×）。
   - 当前 `Rover` 自研代码仅占 **5.19% ~ 6.87%** CPU，**44%~49%** 均消耗在 Netty 自身的每 Stream 子 Channel 生命周期（`Http2MultiplexHandler` / `DefaultHttp2Connection` / `HpackEncoder`）与 **34%~37%** 内核 `writevAddresses`。进一步突破 `>10%` 唯有放弃 `Http2MultiplexHandler` 改写底层无子 Channel 原始帧路由机，已不具备工程性价比，**无需再做 Wave 3 源码级侵入式优化**。
3. **唯一仍具 `>5%` 零逻辑风险单点增益的外部可选依赖（非业务代码）**：
   - 入站 HTTPS/TLS 当前使用纯 JDK `SSLEngineImpl`（占 ~12% Java Exec + ~10% 分配，且打散 `writev`）。若生产环境允许引入原生 OpenSSL/BoringSSL 依赖 **`io.netty:netty-tcnative-boringssl-static`**，预计可零逻辑改动获得 **+10%~20% TLS 吞吐**（大包 HTTPS 收益更显著）。

### 5.4 Wave 1 + Wave 2 八笔核心优化提交关键代码对照（`f7cce32`..`f7bfebc`）

以下 8 笔提交全部逐行核对自 `git show` 真实代码，覆盖无锁并发基建、插件热路径、流式管道与可见性修复、路由/追踪零分配、以及 HTTP/2 & EventLoop 极限压榨：

| 波次 | 提交 | 主题与核心改动文件 | 实测量化收益 |
| --- | --- | --- | --- |
| **W1-1** | `f7cce32` | **无锁限流/指标/请求号/准入闸门**：`GatewayRuntime`（`StripedPermitGate`）、`RequestIds`（`FastThreadLocal` Hex）、`TokenBucketRateLimiter` / `SlidingWindowRateLimiter` / `RouteRateLimiter`、`FinalResponseWindow`、`MetricsTimeRing`、`RouteInstanceIsolationStore` | 彻底消除 AQS `Semaphore` 与全局 CAS 乒乓，锁争用降低 **98.4%~99.1%** |
| **W1-2** | `9d435ba` | **插件热路径极限加速**：`JwtAuthPluginFactory`（有界已验签名缓存 + 流式 `JsonParser`）、`AhoCorasickMatcher`（紧凑 `char[]` DFA）、`ExtPluginTransportPool` / `ExtPluginFrameWriter` / `ExtPluginProtocol`、`HeaderRewrite` / `ResponseRewrite` / `Cors` | JWT CPU 降 **25×**、分配降 **150×**；`T3` 7+1 插件稳态飙至 **54.4k QPS**；`T9-P32` Python Runner +20.6% |
| **W1-3** | `63446a8` | **流式管道、Socket 选项、Keep-Alive 槽位释放与 ARM64 并发可见性根治**：`GatewayRequestContext`（`volatile route` 等跨线程字段）、`InboundBodyPipe`（锁外排空 + 零持锁 I/O）、`GatewayHttpServerHandler`（CAS 精确槽位归属 + `channelReadComplete` 合并 flush）、`NettyUpstreamClient`、`ProxyHeaderSupport`、`TlsContextFactory` | **Tier 9 Python Runner 4xx 彻底清零（60,000/60,000 100% 2xx）**；4MB POST 分配暴降 **52×**、锁降 **149×**、CPU -32% |
| **W1-4** | `8dcf6c7` | **路由、上游选择与 W3C 追踪零分配**：`ProxyForwardFilter`（消除热路径 eager URL 脱敏与冗余 `nanoTime`）、`RadixRouteTree`、`UpstreamSelector`、`RoundRobinLoadBalancer`、`W3cTraceContext`、`GatewayRequestTracer` | 消除每请求字符串脱敏与集合构建，配合 `T2-T32` 跃升 **+49.1%**、整套 GC 减半 |
| **W1-5** | `365a79b` | **HTTP/2 & gRPC 流控窗口与编解码器复用**：`GatewayAlpnHandler`（1 MiB 流窗口 / 4 MiB 连接窗口 / `@Sharable` `SHARED_SERVER_CODEC`）、`NettyHttp2UpstreamClient`（缓存 `Bootstrap`）、`NettyHttp2StreamHandler`（单次 flush 合并）、`Http2CleartextDetector` | `h2c://` 分配降 **82.7%**（2,261→392 MB/s）、吞吐 **43.9k → 50.7k**；`grpc://` 分配降 **73.3%** |
| **W2-1** | `d11a95e` | **两级 `ParsedTarget` 无锁缓存 + `AsciiString` 预编译头值**：`ParsedTarget`（2,048 槽全 URL 缓存 + 512 槽权威段缓存）、`ProxyForwardFilter` / `UpstreamSelector`、`HeaderRewritePluginFactory` / `ResponseRewritePluginFactory` / `CorsPluginFactory` | `ParsedTarget.tryFastParse`（302 MB）与 `ByteBufUtil.writeAsciiCharSequence` + `AsciiString.c2b` 彻底掉出 JFR Top 25 |
| **W2-2** | `d75556d` | **出站 H2 绕过 HTTP/1 编解码 + 零分配子流 Allocator**：`NettyHttp2StreamHandler`（直发/直收 `Http2HeadersFrame` / `Http2DataFrame`，零 `HttpConversionUtil.toLowercaseMap`）、`GatewayAlpnHandler`（`FastServerHttp2ObjectCodec` + 共享零分配 `RecvByteBufAllocator`）、`NettyHttp2UpstreamClient` | 消灭 **3.44 GB** `toLowercaseMap`，`AdaptiveRecvByteBufAllocator` 分配降 **34×**（3,314→98 MB），`h2c://` **55.4k**、`grpc://` **49.8k** |
| **W2-3** | `f7bfebc` | **EventLoop 常驻 body 直驱 + 跳过信任头重验 + `voidPromise()` + 强类型上下文槽位**：`GatewayHttpServer` & `GatewayHttpServerHandler`（Handler 始终驻留 EventLoop，仅 `EL=false` 过滤链/管理 API 投递 `bizGroup`）、`ProxyHeaderSupport`（`withValidation(false)` + `voidPromise()`）、`GatewayRequestContext`（6 个热点强类型属性槽位 + 单次尝试 `List.of(attempt)`） | 消灭 H2 `EL=false` **13,838 / 9,137 次 Pipeline 锁（归 0）**；4MB POST 分配降 **78×** / 锁降 **1,365×** / **0 GC**；`HeaderEntry` 降 **78.7%**；`HashMap`（307 MB）与 `DefaultChannelPromise`（335 MB）彻底清零 |

#### 关键代码前后对照精选

**1) `f7cce32` — 分片无锁许可闸门 `StripedPermitGate` & `FastThreadLocal` 请求号（替代全局 `Semaphore` 与 `AtomicLong`）**

```java
// Before: 全局单 AQS Semaphore 跨核 CAS 竞争
private final Semaphore processingGate;

// After (f7cce32): 缓存行隔离的分片许可桶（AtomicLongArray）消除全局 AQS state 乒乓
private final StripedPermitGate processingGate;

// RequestIds.java (f7cce32): Netty FastThreadLocal 每线程独占前缀 + 本地自增单 char[] Hex 编码，零全局 CAS、零 nanoTime()
```

**2) `9d435ba` — `JwtAuthPluginFactory` 有界验签缓存 & `AhoCorasickMatcher` 紧凑 `char[]` DFA**

```java
// AhoCorasickMatcher.java — Before: 统一 int[] 状态转移表（4 字节/槽，L1/L2 Cache 压力翻倍）
private final int[] transitions;

// After (9d435ba): 状态数 <= 65536 时采用紧凑 char[] 转移表（内存减半、缓存命中率翻倍），超限自动切换 wideTransitions
private final char[] compactTransitions;
private final int[] wideTransitions;
// JwtAuthPluginFactory 同步引入有界已验签名缓存 + Jackson 流式 JsonParser，JWT 热路径 CPU 降 25×、分配降 150×
```

**3) `63446a8` — `GatewayRequestContext` `volatile` 可见性根治 Tier 9 404 & `InboundBodyPipe` 锁外排空**

```java
// Before: 非 volatile 字段在 ARM64 + ext-plugin-pre-req 跨线程恢复时存在极小概率可见性边界（导致 0.015% 404）
private RouteConfig route;

// After (63446a8): 跨线程共享核心字段统一 volatile，Tier 9 60,000/60,000 请求 100.000% 2xx
private volatile RouteConfig route;
private volatile ChosenUpstream chosenUpstream;
private volatile RouteTarget routeTarget;
private volatile String targetUrl;
private volatile Integer statusCode;
```

**4) `d11a95e` — `ParsedTarget` 两级定长直接映射无锁缓存（消灭 302 MB/15s 字符串切片分配）**

```java
// Before (e564db8): 每次出站请求都重新 tryFastParse 切片 host/port/requestUri
static ParsedTarget parse(String targetUrl) {
    ParsedTarget fast = tryFastParse(targetUrl);
    return fast != null ? fast : parseWithUri(targetUrl);
}

// After (d11a95e): 2,048 槽全 URL 缓存 + 512 槽权威段缓存，静态热路径 O(1) 零分配命中
private static final UrlCacheEntry[] URL_CACHE = new UrlCacheEntry[URL_CACHE_SIZE];
private static final ParsedAuthority[] AUTHORITY_CACHE = new ParsedAuthority[AUTHORITY_CACHE_SIZE];

static ParsedTarget parse(String targetUrl) {
    int urlSlot = mixHash(targetUrl.hashCode()) & URL_CACHE_MASK;
    UrlCacheEntry cached = URL_CACHE[urlSlot];
    if (cached != null && (cached.url == targetUrl || cached.url.equals(targetUrl))) {
        return cached.target;
    }
    ParsedTarget fast = tryFastParse(targetUrl);
    ParsedTarget parsed = fast != null ? fast : parseWithUri(targetUrl);
    if (targetUrl.length() <= MAX_CACHED_URL_LENGTH) {
        URL_CACHE[urlSlot] = new UrlCacheEntry(targetUrl, parsed);
    }
    return parsed;
}
```

**5) `365a79b` + `d75556d` — 扩大 H2 流控窗口 + 出站直通 `Http2Frame` + 零分配子流 Allocator**

```java
// GatewayAlpnHandler.java (365a79b + d75556d): 1 MiB 流窗口 / 4 MiB 连接窗口 + 跳过 toLowercaseMap 的全局 @Sharable Codec
static final int INITIAL_STREAM_WINDOW_BYTES = 1024 * 1024;
static final int CONNECTION_WINDOW_BYTES = 4 * 1024 * 1024;
public static final Http2StreamFrameToHttpObjectCodec SHARED_SERVER_CODEC = new FastServerHttp2ObjectCodec();

// NettyHttp2StreamHandler.java (d75556d): 直接处理 Http2HeadersFrame / Http2DataFrame，绕过出站 HTTP/1 编解码二次转换
if (msg instanceof Http2HeadersFrame headersFrame) {
    handleHeadersFrame(headersFrame);
    return;
}
if (msg instanceof Http2DataFrame dataFrame) {
    handleDataFrame(dataFrame);
    return;
}
```

**6) `f7bfebc` — EventLoop 常驻 body 直驱 + 跳过信任头二次校验 + `GatewayRequestContext` 强类型热点槽位**

```java
// GatewayHttpServer.java — Before: EL=false 把整个 Handler 挂在 bizGroup，触发 H2 短命流销毁 13,838 次管线锁与大包 body 跨线程入队
if (dispatchOnEventLoop) {
    pipeline.addLast(handler);
} else {
    pipeline.addLast(bizGroup, handler);
}

// After (f7bfebc): Handler 始终挂在原生 EventLoop，仅 EL=false 时将过滤链/管理 API 入口投递到 bizGroup，body 全程留守 EventLoop
pipeline.addLast(new GatewayHttpServerHandler(
        runtime, manageApi, maxContentLengthBytes, dispatchOnEventLoop ? null : bizGroup));
```

```java
// ProxyHeaderSupport.java (f7bfebc): 已校验信任头跳过二次逐字符验证，配合 ctx.voidPromise() 消灭 335 MB Promise 分配
private static final HttpHeadersFactory UNVALIDATED_HEADERS_FACTORY =
        DefaultHttpHeadersFactory.headersFactory().withValidation(false);

// GatewayRequestContext.java (f7bfebc): 6 个高频内置属性升级强类型槽位，0-Plugin 与常规链路彻底零 HashMap 分配
private Object traceIdAttr;
private Object pathParamsAttr;
private Object consumerAttr;
private Object jwtClaimsAttr;
private Object jwtSubjectAttr;
private Object wafHitAttr;
```

---

## 6. Phase 3 性能桂冠与企业级全功能真机压测（BoringSSL / Netty UDS / 企业插件开销 / ZGC vs G1GC / Rover vs Nginx 1v1 同机横评）

在 Wave 2（`f7bfebc`）完成数据面基础框架压榨后，Phase 3 一次性补齐了原生 **BoringSSL (`netty-tcnative-boringssl-static 2.0.69.Final`) + 入站/出站 mTLS**、**Netty EventLoop 非阻塞 `ExtPluginClient` + 原生 UDS**、**共享连接池 `io.lettuce:lettuce-core:6.3.2.RELEASE`（支持单机、TLS `rediss://`、Sentinel、Cluster）**、**18 个内置路由级插件**、**Redis/PG 实时配置同步总线** 与 **Admin HA 分布式租约**。随后在零 Mock、独占零噪音环境下完成了两阶段全真验收：

- **Stage 3A（全真多容器/多进程 E2E）**：6 大套件 100% 通过，且在真机对抗中现场捕获并原子修复了 2 个真实生产 Bug（`27c28fe`、`5471275`）；
- **Stage 3B（5 大矩阵 30 场景 × 3 轮 = 90 轮真机压测）**：全部 30 组场景 **0 错误**，覆盖原生 BoringSSL 对比 JDK `SSLEngine`、Docker Epoll Python TCP vs 宿主机原生 Rust UDS（严格分栏隔离）、5 大企业特性开销实测、Generational ZGC vs G1GC 的 `-Xlog:gc*` 停顿审计，以及同机 4C/4G Docker Epoll 下 **Rover Gateway vs Nginx 1.31.11** 的 1v1 公平横评。

> **测试工件与隔离环境口径**：
> - **Docker 4C/4G（矩阵 A / B1 / C / D / E）**：被测工件 `rover-gateway-bootstrap/target/app.jar`（`master@5471275`），镜像 `maven:3.9-eclipse-temurin-25`（Temurin 25 LTS，`linux/arm64`），Gateway 与 Nginx 均严格限额 `--cpus=4 --memory=4g`，独立网桥 `rover-bench-p3-net`，JVM：`-Xms1g -Xmx1g -XX:+AlwaysPreTouch -XX:MaxDirectMemorySize=1g -Dio.netty.allocator.type=pooled -Dio.netty.leakDetection.level=disabled`（矩阵 D 对照 `-XX:+UseG1GC -XX:MaxGCPauseMillis=20` 与 `-XX:+UseZGC`），全程在负载活跃期采样 `docker stats` CPU% 与 RSS，每档预热后跑 **3 轮取中位数**并公开 3 轮原始 QPS。
> - **宿主机 macOS 原生 KQueue（仅矩阵 B2）**：所有 Docker 压测容器全部停止后，在 Apple Silicon 宿主机原生 JDK 25（`ioTransport=KQUEUE`）直连编译后的 `rover-rust-runner` 真 Unix Domain Socket 实测，与 Docker 4C/4G 数据严格分栏标注、绝不混标。

### 6.1 Stage 3A：6 大全真多容器 / 多进程 E2E 验证摘要（零 Mock）

| 套件 | 真实依赖与验收范围 | 结论 | 现场捕获与修复的真实 Bug |
| --- | --- | --- | --- |
| **Suite 1** | 真 Docker `redis:7.4-alpine` (`7.4.11`)：分布式 `sliding_window` (`5×200+5×429`) & `token_bucket` (`6×200+4×429`)、`SCRIPT FLUSH` 后 `NOSCRIPT` 自动重载、`docker stop` 断网降级本地 GCRA（0 个 500）与 `docker start` 恢复、跨 GW `proxy-cache`（GW-A `MISS` → GW-B `HIT`）、双 GW Redis Pub/Sub 路由热同步（**57.8 ms**） | **PASS (100%)** | **Bug #1 (`27c28fe`)**：`DatabaseConfig.deriveSibling` 在显式配置嵌入式 `storage.path` 时误回退默认 overlay 目录；已修复并使 `.fence.json` 与 sibling 库对齐共享路径 |
| **Suite 2** | 真 Docker `postgres:16-alpine` (`16.15`)：双 GW PostgreSQL `LISTEN/NOTIFY` 热同步（**88.3 ms**）；双真实 Admin HA 租约（初始 `admin-a` `fencingToken=1`，`kill -9` 主节点 8.5s 后 `admin-b` 自动接管 `leader=true, fencingToken=2`，`psql` 直查 `rover_cluster_leases` 核验） | **PASS (100%)** | 无（首轮 100% 通过） |
| **Suite 3** | 真 Linux ARM64 容器（`maven:3.9-eclipse-temurin-25`）：`/_manage/status` 与 `roverctl doctor` 实证 `OPENSSL (BoringSSL, native=true)` + `EPOLL`；`openssl s_client` TLS 1.3 握手 OK；mTLS `clientAuth=REQUIRE` 拒绝无证/未受信证书（`curl_rc=56`），合法证书剥离客户端伪造 `X-Client-Cert-*` 头并透传真 CN 与 64 位 SHA-256 指纹；`response-compress` 实测 `gzip`（`5934→327B`，`gzip -d` 字节一致）、`deflate`（`5934→315B`）、小包与 `text/event-stream` 自动跳过 | **PASS (100%)** | 重新编译 `roverctl` release 二进制以同步 `662e117` 的 BoringSSL/Epoll 诊断输出 |
| **Suite 4** | 真 RS256 / ES256（P-256 IEEE P1363）+ 本地真实 HTTP OIDC/JWKS 服务：合法令牌放行 200；`alg:none`、篡改载荷、HS256 公钥混淆全部拒为 401；服务端轮转 `kid-v2` 后网关自动重拉 `/jwks.json`（`jwksFetches 1→2`）无缝放行 | **PASS (100%)** | 无（首轮 100% 通过） |
| **Suite 5** | 全链路治理 + 真 Netty HTTP/2 (`h2c`) gRPC 上游：异步 JSON `access-log` 落盘且 `Authorization` 脱敏为 `[REDACTED]`；`request-validation` 缺必填头/非法 JSON 返回 400 结构化违例；`circuit-breaker` `CLOSED → OPEN (503 + X-Circuit-Breaker: OPEN) → HALF_OPEN → CLOSED` 全状态闭合；`grpc-transcode` 真 `curl` 实测 `grpc-status: 0→200`、`5→404`；`waf` `inspectBody: true` 拦截 JSON SQLi 与 `customRules`（403） | **PASS (100%)** | **Bug #2 (`5471275`)**：默认 `dispatchOnEventLoop: false`（`bizGroup` 分发）下，流式 HTTP/1.1 请求体绕过了 `request-validation`、`grpc-transcode` 与 `waf` (`inspectBody: true`)；已为 `InboundBodyPipe` 增加非破坏性有界 `inspectBytes(limit)` 与 `replaceBody(bytes)` 彻底根治 |
| **Suite 6** | 真编译 `rover-rust-runner` + 真 Unix Domain Socket (`/tmp/rover-bench-e2e-rust.sock`)：单次 `curl` 与 20 并发池化 UDS 请求 20/20 通过，请求/响应头均由 Rust Runner 注入，0 错误 | **PASS (100%)** | 无（首轮 100% 通过） |

### 6.2 矩阵 A：原生 BoringSSL (`OPENSSL`) vs JDK `SSLEngine`（Docker 4C/4G Linux Epoll）

运行时 `/_manage/status` 强制核验：BoringSSL 组为 `sslProvider=OPENSSL, openSslAvailable=true, ioTransport=EPOLL`；对照组（`-Dio.netty.handler.ssl.noOpenSsl=true`）为 `sslProvider=JDK, openSslAvailable=false, ioTransport=EPOLL`。

| ID | 场景（Docker 4C/4G Epoll） | c | 中位 QPS | 3 轮原始 QPS (`R1 / R2 / R3`) | P50 / P95 / P99 / Max (ms) | MB/s | 2xx / Err | GW CPU% | GW RSS (MiB) |
| --- | --- | ---: | ---: | --- | --- | ---: | --- | ---: | ---: |
| `A2-OPENSSL-HS16` | **BoringSSL 新建 TLS 1.3 全握手**（0% 复用，10s） | 16 | **4,247.5 hs/s** | `4,247.5 / 6,210.5 / 4,097.6` | **2.56 / 5.35 / 8.34** / 1012.95 | 0.41 | 42,511 / 0 | **171.2%** | 1,204.2 |
| `A2-JDK-HS16` | JDK `SSLEngine` 新建 TLS 1.3 全握手（0% 复用，10s） | 16 | 2,270.4 hs/s | `1,919.6 / 2,270.4 / 3,165.6` | 3.67 / 11.41 / 22.89 / 1011.56 | 0.22 | 23,884 / 0 | 224.9% | 1,201.2 |
| `A1-OPENSSL-ELT-15s` | **BoringSSL TLS Keep-Alive (`EL=true`, 15s)** | 32 | **43,127.5** | `43,293.3 / 41,287.4 / 43,127.5` | **0.61 / 1.51 / 2.31** / 201.81 | 3.37 | 647,140 / 0 | **158.4%** | 1,185.8 |
| `A1-OPENSSL-ELF-40k` | BoringSSL TLS Keep-Alive (`EL=false`, 40k 突发) | 32 | **39,362.8** | `33,848.9 / 41,731.9 / 39,362.8` | 0.65 / 1.65 / 2.45 / 7.34 | 3.08 | 40,000 / 0 | 199.6% | 1,185.8 |
| `A1-OPENSSL-ELF-15s` | BoringSSL TLS Keep-Alive (`EL=false`, 15s) | 32 | 30,972.8 | `36,729.7 / 30,972.8 / 28,163.8` | 0.76 / 1.98 / 3.37 / 229.13 | 2.42 | 465,032 / 0 | 210.7% | 1,183.7 |
| `A1-JDK-ELF-15s` | JDK `SSLEngine` TLS Keep-Alive (`EL=false`, 15s) | 32 | 35,377.7 | `35,377.7 / 42,922.7 / 27,889.3` | 0.70 / 1.82 / 2.98 / 250.00 | 2.77 | 531,054 / 0 | 217.0% | 1,185.8 |

- **核心结论**：
  1. **TLS 1.3 全新握手暴涨 +87.1%**：BoringSSL（`TLS_AES_256_GCM_SHA384`）达到 **4,247.5 hs/s**（vs JDK `2,270.4 hs/s`），**P99 握手延迟直降 -63.6%**（`22.89 ms → 8.34 ms`），**CPU 降低 -23.9%**（`224.9% → 171.2%`），高并发短连接/移动端弱网重建连接场景收益立竿见影。
  2. **TLS 长连接稳态突破 43.1k–46.0k QPS**：`EL=true` 下 `A1-OPENSSL-ELT-15s` 达 **43,127.5 QPS / P99 2.31 ms / CPU 158.4%**（较 Wave 2 `T5-TLT` `27.5k` 提升 **+56.9%**），在 §6.6 矩阵 E 中更是稳态跑到 **45,961.3 QPS / P99 2.06 ms**。
  3. **诚实说明（`EL=false` 极小包差异）**：11 字节极小响应体在 `EL=false` 下叠加业务线程切换与 JNI 边界，15s 稳态中 `A1-OPENSSL-ELF-15s`（`30.97k`，三轮 `36.7k/31.0k/28.2k`）略低于 `A1-JDK-ELF-15s`（`35.38k`，三轮 `35.4k/42.9k/27.9k`）；生产 TLS 入口建议纯非阻塞插件链路开启 `dispatchOnEventLoop: true` 以完整释放 BoringSSL 吞吐红利。

### 6.3 矩阵 B：Netty EventLoop `ExtPluginClient`（严格分栏：Docker 4C/4G Python TCP vs 宿主机原生 Rust UDS）

> **环境严格分栏声明**：B1 运行在 Docker 4C/4G Linux Epoll 容器拓扑中；B2 运行在 macOS 宿主机原生 JDK 25 KQueue（已停全部压测容器）以验证 Netty 原生 `KQueueDomainSocketChannel` 真 Unix Domain Socket。二者运行环境不同，绝不横向混标。

#### B1 — Docker 4C/4G Linux Epoll → Python TCP Runner (`pilot-state-ui-linux:latest`)

| ID | 场景（Docker 4C/4G Linux Epoll） | c | 中位 QPS | 3 轮原始 QPS (`R1 / R2 / R3`) | P50 / P95 / P99 / Max (ms) | MB/s | 2xx / Err | GW CPU% | GW RSS (MiB) |
| --- | --- | ---: | ---: | --- | --- | ---: | --- | ---: | ---: |
| `B1-PY-c16-10k` | Python TCP（`roverctl` 10k 突发） | 16 | **18,707.5** | `15,180.5 / 18,707.5 / 18,815.9` | 0.75 / 1.71 / 3.10 / 8.65 | 1.94 | 10,000 / 0 | 6.6%* | 1,194.0 |
| `B1-PY-c32-10k` | Python TCP（`roverctl` 10k 突发） | 32 | **25,174.3** | `25,174.3 / 27,563.6 / 24,724.9` | 0.99 / 2.49 / 4.11 / 15.09 | 2.62 | 10,000 / 0 | 0.2%* | 1,194.0 |
| `B1-PY-c16-15s` | Python TCP（15s 稳态长压） | 16 | **23,242.0** | `22,364.1 / 24,750.3 / 23,242.0` | **0.60 / 1.33 / 1.94** / 23.82 | 2.42 | 348,665 / 0 | 157.5% | 1,196.0 |
| `B1-PY-c32-15s` | **Python TCP（15s 稳态长压）** | 32 | **27,954.5** | `28,836.9 / 27,256.2 / 27,954.5` | **0.96 / 2.53 / 3.69** / 202.08 | 2.91 | 419,489 / 0 | 177.6% | 1,196.0 |

- 同口径 `roverctl -c 32 -n 10000` 从旧版 JDK Selector 客户端（Wave 1 `23,323.5` / Wave 2 `19,733.4 QPS`）提升至 **25,174.3 QPS（+7.9% ~ +27.6%）**，15s 稳态长压达 **27,954.5 QPS（较 Wave 1 +19.9%，P99 3.69 ms，0 错误）**。

#### B2 — 宿主机 macOS 原生 JDK 25 KQueue → 编译版 `rover-rust-runner`（真 UDS vs TCP）

| ID | 场景（macOS 宿主机原生 KQueue，非 Docker） | c | 中位 QPS | 3 轮原始 QPS (`R1 / R2 / R3`) | P50 / P95 / P99 / Max (ms) | MB/s | 2xx / Err | GW CPU% | GW RSS (MiB) |
| --- | --- | ---: | ---: | --- | --- | ---: | --- | ---: | ---: |
| `B2-HOST-0P-c32` | 宿主机原生 KQueue 0-Plugin 透传基线 | 32 | **66,301.8** | `66,350.7 / 66,301.8 / 63,084.0` | 0.48 / 0.57 / 0.67 / 11.41 | 5.18 | 663,133 / 0 | 414.2% | 824.7 |
| `B2-RUST-UDS-c16-15s` | **Rust Runner 真 UDS (`KQueueDomainSocketChannel`)** | 16 | **50,357.8** | `49,681.7 / 50,357.8 / 55,410.2` | **0.30 / 0.41 / 0.63** / 8.65 | 4.95 | 755,452 / 0 | 477.8% | 697.0 |
| `B2-RUST-UDS-c32-15s` | **Rust Runner 真 UDS (`KQueueDomainSocketChannel`)** | 32 | **54,888.5** | `54,888.5 / 56,019.7 / 49,048.3` | **0.55 / 0.71 / 1.45** / 48.24 | 5.39 | 823,536 / 0 | 512.6% | 689.6 |
| `B2-RUST-TCP-c16-15s` | Rust Runner 本地 TCP Loopback | 16 | 26,544.5 | `26,544.5 / 18,349.4 / 27,789.7` | 0.47 / 1.20 / 2.95 / 126.30 | 2.61 | 398,336 / 0 | 310.5% | 558.1 |
| `B2-RUST-TCP-c32-15s` | Rust Runner 本地 TCP Loopback | 32 | 32,040.9 | `32,040.9 / 31,591.2 / 41,972.4` | 0.74 / 1.89 / 4.73 / 125.73 | 3.15 | 480,822 / 0 | 330.8% | 680.6 |

- 同机同 `rover-rust-runner` 下，Netty 原生 UDS 相比本地 TCP：`c=16` **+89.7% QPS / -78.7% P99**，`c=32` **+71.3% QPS（54,888.5 vs 32,040.9）/ -69.4% P99（1.45 vs 4.73 ms）**，在每请求一次跨进程 RVRP v1 二进制 RPC 往返的前提下，依然保持宿主机 0 插件透传（`66,301.8 QPS`）的 **82.8%** 吞吐！

### 6.4 矩阵 C：企业级生产能力开销矩阵（Docker 4C/4G Linux Epoll，`c=32`, 15s）

| ID | 企业特性与场景（Docker 4C/4G Epoll, `c=32`, 15s） | 中位 QPS | 3 轮原始 QPS (`R1 / R2 / R3`) | P50 / P95 / P99 (ms) | MB/s | 2xx / Err | GW CPU% | GW RSS (MiB) |
| --- | --- | ---: | --- | --- | ---: | --- | ---: | ---: |
| `C1-AL-OFF` | 0-Plugin 异步访问日志 OFF | **50,247.4** | `46,347.5 / 52,066.9 / 50,247.4` | 0.54 / 1.22 / 1.81 | 3.93 | 753,870 / 0 | 215.4% | 1,182.7 |
| `C1-AL-ON` | **异步结构化 JSON 访问日志 ON**（真落盘 JSONL，`sampleRate=1.0`） | **40,107.6** (`-20.2%`) | `40,107.6 / 31,543.2 / 43,145.9` | 0.64 / 1.53 / 2.41 | 3.14 | 601,696 / 0 | 229.4% | 1,179.7 |
| `C2-GZIP-OFF` | 6KB 结构化 JSON `response-compress` OFF | **45,144.8** | `45,144.8 / 39,362.6 / 46,037.6` | 0.60 / 1.40 / 2.17 | 264.74 | 677,528 / 0 | 222.2% | 1,183.7 |
| `C2-GZIP-ON` | **`response-compress` (`gzip` L6)**（仅支持 `gzip`/`deflate`，不含 `brotli`/`zstd`） | **30,380.1** (`-32.7%`) | `30,380.1 / 29,339.3 / 36,696.6` | 0.82 / 2.08 / 3.57 | **22.66** | 461,564 / 0 | 315.9% | 1,193.0 |
| `C3-CACHE-OFF` | 1KB JSON `proxy-cache` OFF（直连上游） | 40,669.6 | `40,669.6 / 43,181.7 / 38,671.5` | 0.63 / 1.57 / 2.62 | 42.86 | 610,461 / 0 | 209.3% | 1,206.3 |
| `C3-CACHE-MEM` | **`proxy-cache` 内存 HIT**（`X-Cache-Status: HIT`） | **44,502.5** (`+9.4%`) | `41,340.3 / 50,386.2 / 44,502.5` | **0.56 / 1.29 / 2.11** | 47.79 | 675,086 / 0 | **158.4%** | 1,209.3 |
| `C3-CACHE-REDIS` | **`proxy-cache` 真 Docker Redis 7.4 Lettuce HIT** | **39,546.6** | `38,584.6 / 44,470.5 / 39,546.6` | 0.69 / 1.41 / 2.15 | 42.47 | 593,436 / 0 | 166.3% | 1,209.3 |
| `C4-RL-LOCAL` | `rate-limit` 本地无锁 GCRA | **46,427.9** | `46,427.9 / 51,493.2 / 45,526.6` | 0.58 / 1.33 / 2.00 | 3.63 | 696,652 / 0 | 211.6% | 1,211.4 |
| `C4-RL-REDIS` | **`rate-limit` 真 Docker Redis 7.4 Lettuce Lua** | **33,792.4** (`-27.2%`) | `31,172.2 / 36,242.8 / 33,792.4` | 0.85 / 1.63 / 2.17 | 2.64 | 509,291 / 0 | 181.5% | 1,211.4 |
| `C5-JWT-RS256-HOT` | **`jwt-auth` RS256 热令牌（100% 验签缓存命中）** | **43,131.6** | `43,131.6 / 43,856.2 / 41,618.3` | 0.63 / 1.44 / 2.18 | 3.37 | 647,281 / 0 | 220.1% | 1,213.4 |
| `C5-JWT-RS256-COLD` | **`jwt-auth` RS256 冷令牌（20,000 唯一令牌 0% 命中，纯 RSA-2048 验签）** | **36,405.4** | `36,405.4 / 36,240.4 / 37,394.8` | 0.71 / 1.91 / 2.86 | 2.85 | 546,163 / 0 | 304.9% | 1,230.8 |

- **关键实证与诚实口径**：
  1. **异步访问日志精确零丢弃**：`/_manage/metrics` 累计记录 `2,116,121` 请求，优雅停机排空后 `/var/log/rover/access.jsonl` 磁盘实测精确 **`2,116,121` 行（589.27 MB）**，**`droppedCount = 0`**；全量 100% 采样写盘 P50 仅增 `+0.10 ms`。
  2. **流式压缩（仅支持 `gzip` / `deflate`，不含 `brotli`/`zstd`）**：6,076 B JSON 实时压缩至 645 B（**节省 89.38% 带宽 / 9.42× 压缩比**），出口流量从 `264.74 MB/s` 骤降至 `22.66 MB/s`（`-91.4%`），`gzip -d` 字节一致。
  3. **Lettuce 共享连接池 Redis 实测**：底层已切换为 `io.lettuce:lettuce-core:6.3.2.RELEASE`（支持单机、TLS `rediss://`、Sentinel、Cluster）；分布式 Lua 限流实测 **33,792.4 QPS**（P50 较本地 GCRA 仅增 `+0.27 ms`），Redis `INFO commandstats` 实证 `cmdstat_evalsha: calls=1,731,726, usec_per_call=9.00µs`；跨节点 Redis `proxy-cache` 命中达 **39,546.6 QPS**（内存命中达 **44,502.5 QPS / +9.4% QPS / -24.3% CPU**）。
  4. **RS256 JWT 诚实双口径**：热缓存 100% 命中达 **43,131.6 QPS**；使用 20,000 个唯一 RS256 令牌彻底击穿 4,096 槽位验签缓存后，4 核纯 `SHA256withRSA` 2048-bit 验签上限依然高达 **36,405.4 QPS**（P99 `2.86 ms`，CPU `304.9%`，0 错误），绝不用缓存命中数据冒充裸验签能力。

### 6.5 矩阵 D：高并发慢上游（`c=256` × 20ms）Generational ZGC vs G1GC 对比（Docker 4C/4G）

| GC 引擎 | `/_manage/status` `gcCollectors` | 中位 QPS (20s) | P50 / P99 / P99.9 / Max (ms) | STW 次数 | 总 STW 耗时 (ms) | 平均 STW (ms) | P99 STW (ms) | **最大 STW 停顿 (ms)** | CPU% / RSS |
| --- | --- | ---: | --- | ---: | ---: | ---: | ---: | ---: | --- |
| **G1GC** | `G1 Young/Concurrent/Old Generation` | **10,827.4** | 21.51 / 45.56 / 223.32 / 622.65 | 13 | 46.286 | 3.5605 | 6.7520 | **6.7880** | 54.3% / 1,168.4 MiB |
| **Generational ZGC** | `ZGC Minor/Major Cycles & Pauses` | **10,761.6** | 21.48 / 50.21 / 223.65 / 624.69 | 140 | **1.215 (-97.4%)** | **0.0087** | **0.0310** | **0.0400 (40 µs, 170× 缩短)** | **50.4%** / **1,163.3 MiB** |

- **工程归因**：JDK 25 分代 ZGC 以几乎相同的吞吐（差值 `0.6%`）、更低 CPU（`50.4%` vs `54.3%`）和相当 RSS，将 **JVM 最大 STW 停顿压低 170 倍**（`6.788 ms → 0.040 ms` / 40 µs）、**总 STW 耗时降低 97.4%**。同时实测证明两组共同出现的 `P99.9 ≈ 223 ms / Max ≈ 622–624 ms`（精确 `20ms + 200ms/600ms` 阶梯）源自 macOS Docker Desktop 宿主机到 LinuxKit VM 端口转发定时器抖动，而非 JVM GC 停顿。

### 6.6 矩阵 E：同机 Docker 4C/4G 1v1 公平横评——Rover Gateway vs Nginx (`nginx/1.31.11`)

双方均严格限额 `--cpus=4 --memory=4g`，同网桥 `rover-bench-p3-net`、同 Netty Epoll 上游、同 `gw.crt`/`gw.key` TLS 证书、同压测客户端；Nginx 显式配置 4 进程生产最优项：`worker_processes 4; use epoll; worker_connections 4096; access_log off; keepalive 128; proxy_http_version 1.1; proxy_set_header Connection ""; proxy_buffering off;` 及 TLS 1.2/1.3 `ssl_session_cache shared:SSL:20m`。

| 对比维度（Docker 4C/4G Epoll） | Rover Gateway (Netty Epoll + BoringSSL) | Nginx 1.31.11 (4 Workers Epoll + OpenSSL) | 差值与诚实胜负判定 |
| --- | --- | --- | --- |
| **E1 HTTP/1.1 透传 (`c=64`, 15s)** | **50,787.7 QPS** `[54.97k/50.79k/49.60k]`<br>P50 `0.71ms` / P99 **`2.82ms`**<br>CPU `224.1%` / RSS `1,175.5 MiB` | 46,822.4 QPS `[46.82k/46.33k/54.33k]`<br>P50 `0.72ms` / P99 `3.36ms`<br>CPU **`136.5%`** / RSS **`15.6 MiB`** | **Rover 胜 QPS（`+8.5%`）与 P99（`-16.1%`）**<br>**Nginx 胜 CPU 与内存 RSS（小 `75×`）** |
| **E2 HTTPS/TLS 1.3 代理 (`c=32`, 15s)** | 45,961.3 QPS `[45.36k/45.97k/45.96k]`<br>P50 `0.59ms` / P99 **`2.06ms`**<br>CPU `216.2%` / RSS `1,182.7 MiB` | **47,359.8 QPS** `[51.29k/42.59k/47.36k]`<br>P50 **`0.55ms`** / P99 `2.11ms`<br>CPU **`145.3%`** / RSS **`14.2 MiB`** | **Nginx 胜 QPS（`+3.1%`）、P50、CPU 与 RSS（小 `83×`）**<br>**Rover 达 Nginx C/OpenSSL 吞吐的 `97.0%`**，P99 更紧 |
| **E3 1MB 流式 GET (`c=20`, 12s)** | **6,659.8 QPS / 6,659.8 MB/s (6.50 GiB/s)**<br>P50 **`2.30ms`** / P99 **`6.70ms`**<br>CPU **`228.3%`** / RSS `1,197.1 MiB` | 3,500.5 QPS / 3,500.5 MB/s (3.42 GiB/s)<br>P50 `4.90ms` / P99 `14.60ms`<br>CPU `340.4%` / RSS **`13.2 MiB`** | **Rover 大胜吞吐（`+90.3%`）、P99（`-54.1%`）与 CPU（`-32.9%`）**<br>**Nginx 胜内存 RSS（小 `90×`）** |

> **透明技术归因**：
> 1. **内存与 CPU 诚实对照**：Nginx 作为纯 C 事件循环引擎，稳态 RSS 仅 **13.2–15.6 MiB**（比开启 `-Xms1g -XX:+AlwaysPreTouch` 预触达堆页的 Rover `~1.18 GiB` 小 **75×–90×**），且在 E1/E2 小包场景下 CPU 利用率更低（`136.5%–145.3%` vs `216.2%–224.1%`）。若目标环境是极低内存边缘盒子（< 256 MiB）且仅需静态反代，Nginx 仍有显著内存优势；若需要动态路由控制面、18 个内置企业治理插件、多语言 UDS 扩展、HTTP/2-gRPC 透传转码与开箱即用可观测治理，Rover 在纯 Java 栈上已做到小包 HTTP/1.1 超越 Nginx、TLS 逼近 Nginx 97%。
> 2. **E3 1MB 流式差距原因**：双方均运行在无整包缓冲流式模式（Nginx `proxy_buffering off`，Rover 零整包堆缓冲流式管道）。Netty 64 KB 池化直接 `ByteBuf` 单 MB 系统调用次数显著少于 Nginx `proxy_buffering off` 下的默认 `proxy_buffer_size`（4 KB/8 KB），从而带来 `+90.3%` 带宽与 `-32.9%` CPU 优势；调大 Nginx `proxy_buffer_size` 或开启缓冲会收窄该差距。

---

## 7. 一键复现基准测试

### 7.1 进程内 Netty 数据面回归基准套件（8–12 秒）

基准套件已集成在 `rover-gateway-core` 的 JUnit 5 测试中（含端到端功能探针校验与回归保护阈值）：

```bash
# 1. 若本地仓库尚未安装最新依赖模块，先离线安装公共模块（仅首次需要）
mvn -o install -DskipTests -pl rover-common,rover-nameserver-client -am

# 2. 运行 Checkstyle 门禁 + 真实 Netty 数据面基准套件
mvn -o checkstyle:check test -pl rover-gateway-core \
  -Dtest=GatewayDataPlaneBenchmarkTest \
  -Dsurefire.failIfNoSpecifiedTests=false
```

### 7.2 Docker 4C/4G 与跨进程压测复现

若需要在 Docker 4C/4G（或 2C/2G）Linux Epoll 隔离环境下复现完整 54 档压测、大包流式 GET/POST 或 `roverctl bench` / `hey` 长稳压测，请参见 [性能测试指南](./benchmark-guide.zh-CN.md) 与 [性能报告与压测总览](./performance-report.zh-CN.md)。

---

## 8. 生产调优建议

### 8.1 Netty 传输层与线程/连接池参数（`rover-gateway.yml`）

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

### 8.2 JVM 生产启动参数（Java 17+ / 25）

```bash
# 方案 A：G1GC（默认推荐，中小堆 1–8 GB 吞吐均衡）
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

# 方案 B：Generational ZGC（JDK 21+ / 25，P999 尾延迟敏感场景，矩阵 D 实测最大 STW 40 µs）
java \
  -Xms2g -Xmx2g \
  -XX:+UseZGC \
  -XX:+AlwaysPreTouch \
  -XX:MaxDirectMemorySize=1g \
  -Dio.netty.allocator.type=pooled \
  -Dio.netty.leakDetection.level=disabled \
  -jar rover-gateway-bootstrap/target/app.jar
```

调优要点：
1. **堆与堆外分离规划**：Netty 默认使用池化直接内存（`PooledByteBufAllocator`），大响应/高并发流式代理场景需为容器预留至少 `30%~40%` 堆外内存，并显式设置 `-XX:MaxDirectMemorySize` 防止容器 OOMKilled（如 4C/4G 容器采用 `-Xms1g -Xmx1g -XX:MaxDirectMemorySize=1g`，实测 4MB 满载流式稳态 RSS `1,252 MiB` 远低于 4 GiB 上限）。
2. **低延迟 GC 选择**：中小堆（1–8 GB）均衡吞吐可选 G1GC + `-XX:MaxGCPauseMillis=20`；JDK 21+ / 25 追求亚毫秒 GC 停顿可直接启用 `-XX:+UseZGC`（JDK 25 默认即为 Generational ZGC；JDK 21 需加 `-XX:+ZGenerational`），矩阵 D 实测将最大 STW 停顿从 `6.788 ms` 降至 **`0.040 ms`（40 µs，170× 缩短）**、总 STW 耗时降低 **97.4%**，吞吐与 RSS 基本无损。
3. **启动预触页与泄漏检测**：生产开启 `-XX:+AlwaysPreTouch` 避免流量冷启动缺页抖动；压测与生产保持 `-Dio.netty.leakDetection.level=disabled`（默认 `simple` 会抽样捕获堆栈，仅灰度排查内存泄漏时开 `paranoid`）。
4. **内核与 BoringSSL 核验**：生产 Linux 可按需开启 `server.reusePort: true` 与 `server.tcpFastOpen: 256`，并通过 `roverctl doctor` 或 `/_manage/status` 确认 `sslProvider=OPENSSL`（`openSslAvailable=true`）与 `ioTransport=EPOLL` 生效。

### 8.3 存储层调优（SQLite / MySQL / PostgreSQL）

Gateway 运行时配置变更、路由版本历史与实例隔离状态通过 `DatabaseConfig` 持久化（**仅管理面读写，不参与数据面热路径**），不同规模部署建议如下：

| 存储后端 | 适用场景 | 核心配置与调优建议 |
| --- | --- | --- |
| **SQLite（默认嵌入式）** | 单节点边缘网关、开发/测试、中小团队轻量上线 | Gateway 默认单文件事务库，Admin 默认 SQLite WAL；单实例写并发天然串行，默认连接池 `maxPoolSize=4`（单节点写入密集可设为 `1~2` 减少 `SQLITE_BUSY` 竞争）；确保 `.db` 位于本地 SSD 而非 NFS/网络盘 |
| **MySQL 8.x** | 多节点集群部署、共享路由与运维审计表空间 | 使用 `jdbc:mysql://host:3306/rover?useUnicode=true&characterEncoding=utf8&useSSL=true&rewriteBatchedStatements=true&cachePrepStmts=true&prepStmtCacheSize=250`；`maxPoolSize` 按单实例控制面并发设为 `8~16`（默认 `10`），避免多网关实例把数据库总连接数打满；InnoDB `innodb_flush_log_at_trx_commit=1` 保障配置变更强持久 |
| **PostgreSQL 14+** | 云原生集群、高并发 Admin 审计与查询场景 | 使用 `jdbc:postgresql://host:5432/rover?reWriteBatchedInserts=true&prepareThreshold=3`；网关控制面连接池保持 `8~16`，集群超过 20 个网关实例时建议前置 PgBouncer（transaction pooling）统一收敛数据库连接 |

### 8.4 零分配自定义插件开发清单（Zero-Allocation Plugin Checklist）

在扩展自定义 `RoutePluginFactory` / `RoutePlugin` 时，请遵循与内置插件一致的热路径规范：

- [ ] **配置解析全前置到 `create(Map<String, Object>)`**：正则 `Pattern.compile`、CIDR 网段解析、密钥 `byte[]` 预编码、Header 白名单校验、`Set`/`Map` 不可变快照必须在编译期完成，禁止在 `execute()` 中反复解析配置或 `String.split()`。
- [ ] **热路径严禁阻塞调用**：禁止在 `execute()` 中执行 `Thread.sleep`、同步 JDBC、阻塞 `HttpClient.send()` 或锁竞争 I/O；异步延迟/旁路调用应使用 Netty `EventLoop` 定时任务或有界异步池并返回 `CompletableFuture<Void>`。
- [ ] **复用不可变常量与预编码对象**：静态响应头、拒绝状态码与正文、常量 `CompletableFuture.completedFuture(null)` 抽离为 `static final` 字段，避免每次请求构造临时 `HashMap` / `ArrayList`。
- [ ] **避免无意义的字节/字符串拷贝**：优先按需读取指定 `context.requestHeader(name)`，未命中条件尽早直接 `return chain.doFilter(context)`；需要校验密钥/签名时使用 `MessageDigest.isEqual` 兼顾恒定时间安全与低开销。
- [ ] **按需登记响应头改写**：`GatewayRequestContext` 的 `responseHeaderOps` 为懒分配；无响应改写需求的插件不要调用 `addResponseHeaderOp`，保持零分配快速路径。
- [ ] **实现 `close()` 释放托管资源**：若插件在 `create()` 中持有独立线程池、缓存或网络连接，务必覆写 `RoutePlugin.close()`，确保热更新回滚或快照切换时零资源泄漏。
