# Rover Gateway Netty 数据面性能基准与生产调优指南

> 本文档记录 `rover-gateway-core` 真实 Netty HTTP 数据面基准测试套件（`GatewayDataPlaneBenchmarkTest`）的**实测结果**、**热路径开销拆解**与**生产级 JVM / Netty / 存储调优建议**。所有数字均直接来自可复现的本机测试输出，不含估算值。

---

## 1. 测试环境与压测拓扑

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

> **说明**：本地回环压测中，客户端、Gateway 服务端与上游桩共享同一台宿主机和同一 JVM 进程，因此单机回环 QPS 偏保守；跨机独立部署且网关独占 CPU 时，同硬件绝对吞吐通常更高。

---

## 2. 真实 Netty 数据面基准实测结果

### 2.1 四大核心场景实测汇总

#### A. 真实 Netty HTTP/1.1 Keep-Alive 端到端数据面（进程内隔离套件：16 并发，每场景 24,000 请求）

| 场景 | 链路描述 | QPS | Avg 延迟 (µs) | P50 (ms) | P95 (ms) | P99 (ms) | 非 200 错误 |
| --- | --- | ---: | ---: | ---: | ---: | ---: | ---: |
| **1. Baseline Pass-Through** | 0 插件纯透传代理至 Netty 上游 | **48,568.7** | 313.5 | 0.299 | 0.423 | 0.614 | 0 |
| **2. Multi-Plugin Pipeline** | `ip-restriction` + `key-auth` + `rate-limit` + `header-rewrite` + `response-rewrite` | **45,192.0** | 332.3 | 0.315 | 0.452 | 0.664 | 0 |
| **3. Short-Circuit Mock** | `mock-response` 网关入口直接短路（0 上游往返） | **81,426.9** | 177.0 | 0.150 | 0.324 | 0.771 | 0 |

**5 插件生产链路相对 0 插件透传基线的端到端开销差值（ABBA 对称采样）：**
- **平均延迟增量**：`+18.8 µs/req`（相对 313.5 µs 基线约 `+6.0%`；主要来自插件请求/响应头改写、URI 前缀替换与多出的头字节编解码）
- **P50 中位延迟差值**：`+15.5 µs/req`（与 0 插件透传同处 `~0.30 ms` 亚毫秒档位）
- **吞吐变化**：`-6.95%`（48,568.7 → 45,192.0 QPS，全部 24,000 请求 100% 200 OK）
- **短路入口能力**：剥离上游网络往返后，`mock-response` 单节点进程内回环吞吐达到 **81,426.9 QPS**，P50 **0.150 ms**、P99 **0.771 ms**，且上游命中数严格为 `0`。

#### B. `RoutePluginFilter` 进程内热路径微基准（纯 CPU 路径隔离）

| 基准项 | 执行次数 | 吞吐（ops/sec） | 单次耗时（ns/op） | 总耗时（ms） | 设计验证 |
| --- | ---: | ---: | ---: | ---: | --- |
| **0-Plugin Fast-Path** | 1,000,000 | **125,389,884** | **7.98 ns/op** | 8.0 ms | `IdentityHashMap` O(1) 定位 + 共享 `RoutePluginSnapshot.EMPTY` 零分配直接透传 |
| **5-Plugin Chain** | 200,000 | **2,109,414** | **474.07 ns/op** | 94.8 ms | 预编译 `CompiledPlugin[]` 数组下标推进，依次执行 5 个内置插件完整逻辑 |
| **5 插件编译链净开销** | — | — | **+466.09 ns/op（0.466 µs/req）** | — | 5 个插件完整执行（CIDR 匹配 + 恒定时间 API Key 比对 + 令牌桶 + 头/URI 改写 + 响应头登记）合计不到 **0.5 µs** |

### 2.2 真实跨进程端到端性能摸底矩阵（A–H 全场景，串行独占 CPU）

为消除同 JVM 线程与 GC 争抢，采用 **3 个独立操作系统进程** 串行独占 CPU 实测：
- **独立高速上游进程**：基于 Netty 4.1 原生 KQueue 的 HTTP/1.1 Keep-Alive 服务（预分配直写 `ByteBuf`，直连裸基线 **137,425 QPS**）。
- **独立被测网关进程**：打包后的 `rover-gateway-bootstrap-1.0.0-SNAPSHOT.jar`（`-Xms512m -Xmx512m -XX:+UseG1GC -XX:MaxGCPauseMillis=20 -Dio.netty.allocator.type=pooled -Dio.netty.leakDetection.level=disabled`，`ioTransport=auto`（KQueue）、`outbound=netty`、`accessLog=false`、`metrics=true`、`maxInflight=1024`、`maxConnectionsPerEventLoop=128`、默认 `INFO` 级别 `logback.xml`）。
- **独立压测进程**：HTTP 场景全部使用编译后的零依赖 Rust CLI `./roverctl/target/release/roverctl bench`（`c=32`，HTTP/1.1 Keep-Alive，每组先做 25,000 次冷启动 C2 JIT 预热 + 10,000–15,000 次场景预热）；HTTPS/TLS 入站场景使用独立 JVM 的 `TlsKeepAliveBench`（`c=32`，TLS 1.3 Keep-Alive）；每次实测完成后通过 `ps -o rss=` 采样网关真实物理内存（RSS）。

| 编号 | 实测场景 | 并发 | 实测请求数 | QPS | Avg (ms) | P50 (ms) | P95 (ms) | P99 (ms) | 错误/5xx | Gateway RSS |
| --- | --- | ---: | ---: | ---: | ---: | ---: | ---: | ---: | ---: | ---: |
| **A** | Direct Upstream（直连 Netty KQueue 裸基线） | 32 | 50,000 | **137,425.1** | 0.23 | 0.21 | 0.35 | 0.82 | 0 | — |
| **B1** | Gateway 0 插件透传（`dispatchOnEventLoop=false` 默认） | 32 | 50,000 | **60,668.0** | 0.53 | 0.52 | 0.60 | **0.74** | 0 | 556.4 MiB |
| **B2** | Gateway 0 插件透传（`dispatchOnEventLoop=true`） | 32 | 50,000 | **50,785.6** | 0.63 | **0.30** | 1.47 | 5.96 | 0 | 434.8 MiB |
| **C1** | Gateway 5 插件生产链（`EL=false`） | 32 | 50,000 | **60,812.6** | 0.52 | 0.52 | 0.59 | **0.65** | 0 | 562.0 MiB |
| **C2** | Gateway 5 插件生产链（`EL=true`） | 32 | 50,000 | **52,171.7** | 0.61 | **0.28** | 1.41 | 7.50 | 0 | 436.6 MiB |
| **D1** | Gateway 全安全可观测链（5 插件 + `waf` + `jwt-auth` + W3C `traceparent`，`EL=false`） | 32 | 50,000 | **60,494.6** | 0.53 | 0.52 | 0.59 | **0.65** | 0 | 566.8 MiB |
| **D2** | Gateway 全安全可观测链（同上，`EL=true`） | 32 | 50,000 | **46,714.5** | 0.68 | **0.28** | 1.22 | 6.25 | 0 | 443.6 MiB |
| **E1** | 1,000 条 Radix Tree 路由规模透传（命中第 1,000 条 `:id` 路由，`EL=false`） | 32 | 50,000 | **42,536.1** | 0.75 | 0.34 | 1.38 | 4.95 | 0 | 546.8 MiB |
| **E2** | 1,000 条 Radix Tree 路由规模透传（命中第 1,000 条 `:id` 路由，`EL=true`） | 32 | 50,000 | **56,483.9** | 0.57 | 0.39 | 1.20 | 4.64 | 0 | 603.1 MiB |
| **F1** | HTTPS/TLS 入站代理（`EL=false`） | 32 | 50,000 | **28,139.9** | 1.09 | 0.43 | 1.88 | 7.40 | 0 | 636.6 MiB |
| **F2** | HTTPS/TLS 入站代理（`EL=true`） | 32 | 50,000 | **31,003.8** | 0.99 | **0.36** | 3.46 | 7.96 | 0 | 490.8 MiB |
| **G** | ReDoS 对抗载荷高并发压测（`waf` 开启 + 1,910B 近似回溯攻击载荷，`EL=true`） | 32 | 10,000 | **52,702.3** | 0.60 | **0.28** | 1.47 | 6.05 | 0 | 448.9 MiB |
| **H1** | `mock-response` 网关纯入口短路极限（`EL=false`） | 32 | 100,000 | **113,600.6** | 0.28 | 0.28 | 0.32 | **0.36** | 0 | 567.0 MiB |
| **H2** | `mock-response` 网关纯入口短路极限（`EL=true`） | 32 | 100,000 | **90,512.1** | 0.35 | **0.18** | 1.03 | 3.29 | 0 | 457.2 MiB |

> **与历史参考样本对比**（参见 [performance-report.zh-CN.md](./performance-report.zh-CN.md)）：历史上在 2 核 Docker Desktop 容器内，旧版 JDK 出站约 `2,100 QPS`（直连保留率 `12%`），切换 Netty 出站后升至约 `6,800 QPS`（直连保留率 `40%`）；当前原生宿主机跨进程实测下，完整 7 插件安全可观测链路（`D1`）直连保留率达 **`44.0%`**（**60,495 / 137,425 QPS**），710,000 次全矩阵压测请求 **0 错误、0 5xx、0 超时**。

### 2.3 热路径开销拆解与选型结论

1. **零插件路由与全安全链几乎无感**：`RoutePluginFilter` 零插件快路径仅 **7.98 ns/op**（1.25 亿 ops/s）；完整 5 插件编译链纯 CPU 成本仅 **+0.466 µs/req**。在真实跨进程压测中，从 0 插件（`B1`: 60,668 QPS）叠加到 7 插件全安全可观测链（`D1`: `ip-restriction` + `waf` + `key-auth` + `jwt-auth` + `rate-limit` + `header-rewrite` + `response-rewrite` + W3C `traceparent`，60,495 QPS），端到端吞吐变化仅 **-0.29%**，P99 稳定在 **0.65 ms**。
2. **`dispatchOnEventLoop=false` vs `true` 实测权衡**：
   - 默认 `dispatchOnEventLoop=false` 通过 I/O 线程与业务线程池流水线解耦，在小包纯 HTTP 代理与短路场景下 **尾延迟极稳（P99 0.36–0.74 ms）且吞吐更高**（`B1` 60.7k / `H1` 113.6k QPS）；
   - 开启 `dispatchOnEventLoop=true` 可将 **P50 中位延迟再压低约 40%**（`0.52ms → 0.28ms`、`mock` `0.28ms → 0.18ms`）、**降低约 110–145 MiB RSS 内存**，并在 **HTTPS/TLS（`F2` 31.0k vs `F1` 28.1k，+10.2%）** 与 **1,000 路由规模（`E2` 56.5k vs `E1` 42.5k）** 场景下获得更高吞吐，但高并发多连接争抢同一 EventLoop 时 P99 尾延迟波动更大。
3. **1,000 条 Radix 路由与 ReDoS 抗性验证**：1,000 条动态 `:id` 路由下 `O(L)` 查表维持 **56,484 QPS**（`E2`）；面对 1,910 字节 SQLi/XSS 近似回溯对抗载荷，Aho-Corasick 自动机 WAF 在 32 并发下维持 **52,702 QPS、P50 0.28 ms、0 阻塞、0 5xx**。
4. **日志级别对数据面吞吐影响巨大**：默认生产包已内置 `INFO` 级别 `logback.xml`（抑制 `io.netty` / `com.zaxxer.hikari` 为 `WARN`）；压测前排查曾发现无 `logback.xml` 时 Logback 退化为同步 `DEBUG` stdout 输出，导致吞吐被腰斩至 24–27k QPS，修复后直接提升 **2.3–2.5 倍**。

---

## 3. 一键复现基准测试

基准套件已集成在 `rover-gateway-core` 的 JUnit 5 测试中（总耗时约 8–12 秒，含端到端功能探针校验与回归保护阈值）：

```bash
# 1. 若本地仓库尚未安装最新依赖模块，先离线安装公共模块（仅首次需要）
mvn -o install -DskipTests -pl rover-common,rover-nameserver-client -am

# 2. 运行 Checkstyle 门禁 + 真实 Netty 数据面基准套件
mvn -o checkstyle:check test -pl rover-gateway-core \
  -Dtest=GatewayDataPlaneBenchmarkTest \
  -Dsurefire.failIfNoSpecifiedTests=false
```

若需要跨容器或独立压测机进行长稳压测（含大包流式 GET/POST 对比），可结合 [benchmark-guide.zh-CN.md](./benchmark-guide.zh-CN.md) 与 [performance-report.zh-CN.md](./performance-report.zh-CN.md) 使用 `hey` / `wrk`。

---

## 4. 生产调优建议

### 4.1 Netty 传输层与线程/连接池参数（`rover-gateway.yml`）

```yaml
rover:
  gateway:
    server:
      # 生产 Linux 推荐 auto（自动加载 Epoll 原生传输）；显式锁死可用 epoll，macOS 自动选 kqueue
      ioTransport: auto
      # 默认 false（使用独立业务线程池隔离潜在阻塞 Filter）。
      # 若确认全链路均为纯非阻塞内置插件（无 JDBC/同步 HTTP/Thread.sleep），可设为 true 消除 EventLoop->biz 线程切换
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
- `-Drover.gateway.bizThreads=<核数或 2×核数>`（默认 `max(4, CPU)`）
- `-Drover.gateway.maxInflight=512`
- `-Drover.gateway.dispatchOnEventLoop=true`（仅纯非阻塞插件链路开启）
- `-Drover.gateway.proxy.maxConnectionsPerEventLoop=128`

### 4.2 JVM 生产启动参数（Java 17）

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
  -jar rover-gateway-bootstrap.jar
```

调优要点：
1. **堆与堆外分离规划**：Netty 默认使用池化直接内存（`PooledByteBufAllocator`），大响应/高并发流式代理场景需为容器预留至少 `30%~40%` 堆外内存，并显式设置 `-XX:MaxDirectMemorySize` 防止容器 OOMKilled。
2. **低延迟 GC 选择**：中小堆（2–8 GB）首选 G1GC + `-XX:MaxGCPauseMillis=20`；若追求极低 P999 尾延迟且内存充裕（>= 8 GB），可在 JDK 17 上评估 `-XX:+UseZGC`。
3. **启动预触页与泄漏检测**：生产开启 `-XX:+AlwaysPreTouch` 避免流量冷启动缺页抖动；压测与生产保持 `-Dio.netty.leakDetection.level=disabled`（默认 `simple` 会抽样捕获堆栈，仅灰度排查内存泄漏时开 `paranoid`）。

### 4.3 存储层调优（SQLite / MySQL / PostgreSQL）

Gateway 运行时配置变更、路由版本历史与实例隔离状态通过 `DatabaseConfig` 持久化（**仅管理面读写，不参与数据面热路径**），不同规模部署建议如下：

| 存储后端 | 适用场景 | 核心配置与调优建议 |
| --- | --- | --- |
| **SQLite（默认嵌入式）** | 单节点边缘网关、开发/测试、中小团队轻量上线 | 框架已自动开启 `journal_mode=WAL&synchronous=FULL&busy_timeout=5000&transaction_mode=IMMEDIATE`；单实例写并发天然串行，默认连接池 `maxPoolSize=4`（单节点写入密集可设为 `1~2` 减少 `SQLITE_BUSY` 竞争）；确保 `.db` 位于本地 SSD 而非 NFS/网络盘 |
| **MySQL 8.x** | 多节点集群部署、共享路由与运维审计表空间 | 使用 `jdbc:mysql://host:3306/rover?useUnicode=true&characterEncoding=utf8&useSSL=true&rewriteBatchedStatements=true&cachePrepStmts=true&prepStmtCacheSize=250`；`maxPoolSize` 按单实例控制面并发设为 `8~16`（默认 `10`），避免多网关实例把数据库总连接数打满；InnoDB `innodb_flush_log_at_trx_commit=1` 保障配置变更强持久 |
| **PostgreSQL 14+** | 云原生集群、高并发 Admin 审计与查询场景 | 使用 `jdbc:postgresql://host:5432/rover?reWriteBatchedInserts=true&prepareThreshold=3`；网关控制面连接池保持 `8~16`，集群超过 20 个网关实例时建议前置 PgBouncer（transaction pooling）统一收敛数据库连接 |

### 4.4 零分配自定义插件开发清单（Zero-Allocation Plugin Checklist）

在扩展自定义 `RoutePluginFactory` / `RoutePlugin` 时，请遵循与内置插件一致的热路径规范：

- [ ] **配置解析全前置到 `create(Map<String, Object>)`**：正则 `Pattern.compile`、CIDR 网段解析、密钥 `byte[]` 预编码、Header 白名单校验、`Set`/`Map` 不可变快照必须在编译期完成，禁止在 `execute()` 中反复解析配置或 `String.split()`。
- [ ] **热路径严禁阻塞调用**：禁止在 `execute()` 中执行 `Thread.sleep`、同步 JDBC、阻塞 `HttpClient.send()` 或锁竞争 I/O；异步延迟/旁路调用应使用 Netty `EventLoop` 定时任务或有界异步池并返回 `CompletableFuture<Void>`。
- [ ] **复用不可变常量与预编码对象**：静态响应头、拒绝状态码与正文、常量 `CompletableFuture.completedFuture(null)` 抽离为 `static final` 字段，避免每次请求构造临时 `HashMap` / `ArrayList`。
- [ ] **避免无意义的字节/字符串拷贝**：优先按需读取指定 `context.requestHeader(name)`，未命中条件尽早直接 `return chain.doFilter(context)`；需要校验密钥/签名时使用 `MessageDigest.isEqual` 兼顾恒定时间安全与低开销。
- [ ] **按需登记响应头改写**：`GatewayRequestContext` 的 `responseHeaderOps` 为懒分配；无响应改写需求的插件不要调用 `addResponseHeaderOp`，保持零分配快速路径。
- [ ] **实现 `close()` 释放托管资源**：若插件在 `create()` 中持有独立线程池、缓存或网络连接，务必覆写 `RoutePlugin.close()`，确保热更新回滚或快照切换时零资源泄漏。
