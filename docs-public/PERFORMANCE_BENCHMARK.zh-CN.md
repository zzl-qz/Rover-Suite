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

#### A. 真实 Netty HTTP/1.1 Keep-Alive 端到端数据面（16 并发，每场景 24,000 请求）

| 场景 | 链路描述 | QPS | Avg 延迟 (µs) | P50 (ms) | P95 (ms) | P99 (ms) | 非 200 错误 |
| --- | --- | ---: | ---: | ---: | ---: | ---: | ---: |
| **1. Baseline Pass-Through** | 0 插件纯透传代理至 Netty 上游 | **12,903.6** | 1,125.2 | 0.583 | 2.906 | 8.550 | 0 |
| **2. Multi-Plugin Pipeline** | `ip-restriction` + `key-auth` + `rate-limit` + `header-rewrite` + `response-rewrite` | **12,553.6** | 1,202.0 | 0.574 | 2.988 | 11.735 | 0 |
| **3. Short-Circuit Mock** | `mock-response` 网关入口直接短路（0 上游往返） | **44,935.0** | 336.6 | 0.202 | 0.554 | 1.770 | 0 |

**5 插件生产链路相对 0 插件透传基线的端到端开销差值（ABBA 对称采样）：**
- **平均延迟增量**：`+76.9 µs/req`（相对 1,125.2 µs 基线约 `+6.8%`；主要来自插件请求/响应头改写、URI 前缀替换与多出的头字节编解码）
- **P50 中位延迟差值**：`-9.2 µs/req`（与 0 插件透传处于同一亚毫秒档位 `~0.58 ms`）
- **吞吐变化**：`-2.71%`（12,903.6 → 12,553.6 QPS，全部 24,000 请求 100% 200 OK）
- **短路入口能力**：剥离上游网络往返后，`mock-response` 单节点本地回环吞吐达到 **44,935.0 QPS**，P50 **0.202 ms**、P99 **1.770 ms**，且上游命中数严格为 `0`。

#### B. `RoutePluginFilter` 进程内热路径微基准（纯 CPU 路径隔离）

| 基准项 | 执行次数 | 吞吐（ops/sec） | 单次耗时（ns/op） | 总耗时（ms） | 设计验证 |
| --- | ---: | ---: | ---: | ---: | --- |
| **0-Plugin Fast-Path** | 1,000,000 | **76,508,899** | **13.07 ns/op** | 13.1 ms | `IdentityHashMap` O(1) 定位 + 共享 `RoutePluginSnapshot.EMPTY` 零分配直接透传 |
| **5-Plugin Compiled Chain** | 200,000 | **1,028,794** | **972.01 ns/op** | 194.4 ms | 预编译 `CompiledPlugin[]` 数组下标推进，依次执行 5 个内置插件完整逻辑 |
| **5 插件编译链净开销** | — | — | **+958.94 ns/op（0.959 µs/req）** | — | 5 个插件完整执行（CIDR 匹配 + 恒定时间 API Key 比对 + 令牌桶 + 头/URI 改写 + 响应头登记）合计仅约 **1 µs** |

### 2.2 热路径开销拆解结论

1. **零插件路由真正接近零开销**：`RoutePluginFilter` 在命中无插件路由时仅需 **13.07 ns/op**（7,650 万次/秒），无需列表拷贝、排序或 Lambda 包装，对裸转发路径几乎无感知。
2. **预编译插件链 CPU 成本不到 1 微秒**：完整串联 5 个生产级内置插件的纯执行开销仅 **+0.959 µs/req**，远低于单次本地 TCP 回环往返与线程切换耗时（~600–1,200 µs），因此在真实代理链路中吞吐仅下降 **2.71%**。
3. **数据面瓶颈主要在 I/O 往返与线程切换**：对比场景 3（44.9k QPS，无上游往返）与场景 1（12.9k QPS，含完整 Netty 出站连接池 + 上游往返），可见数据面主要耗时落在入站/出站编解码、EventLoop ↔ 业务线程池切换以及上游网络 RTT。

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
      # 强制 HTTP 上游走 Netty 异步流式出站池（相对 JDK HttpClient 小包吞吐提升 ~3 倍）；仅 HTTPS 上游需设为 jdk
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
