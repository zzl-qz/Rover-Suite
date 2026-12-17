# Rover-Suite 5~10 分钟源码导读地图

> 这份文档面向**第一次打开源码的人类程序员**。不需要通读全部 10 个 Maven 子模块，顺着下面的 5 条主干链路和速查表在 IDE 里点击核心类，5~10 分钟即可掌握 **Gateway + Nameserver + Admin + 多数据库存储 + 多语言工具链** 的全套架构。

---

## 0. 全景模块地图（10 个 Maven 子模块 + 根父 POM = 11 POMs + 多语言工具链）

| 层次 | 模块 / 目录 | 核心职责 |
| :--- | :--- | :--- |
| **公共基座** | `rover-common` | 协议帧、SPI 扩展接口（`Filter` / `RoutePluginFactory` / `LoadBalancer`）、多数据库抽象（`com.rover.common.db`）、落盘记录库（`log`）、轻量断言（`Checks`） |
| **注册中心** | `rover-nameserver-core` | 纯内存服务注册表、TCP + HTTP 双协议注册与 ETag 发现入口（`GET /v1/client/instances`）、租约健康检查、订阅与快照推送、旁路管理口 |
| | `rover-nameserver-bootstrap` | Nameserver 独立启动器与 YAML 配置装配（产物 `target/app.jar`） |
| | `rover-nameserver-client` | Java TCP 客户端（注册、心跳、重连、订阅与状态重放） |
| | `rover-nameserver-starter` | Spring Boot 自动注册 Starter |
| **网关数据面** | `rover-gateway-core` | Netty 异步 HTTP/HTTPS(BoringSSL/mTLS)/HTTP2(`h2`/`h2c`)/gRPC(`grpc`/`grpcs`)/SSE/WebSocket(`ws`/`wss`) 全协议代理、TLS/SNI 热重载、Radix Tree 多维路由、18 大内置路由级插件（含抗 ReDoS `waf` / `jwt-auth` / `rate-limit` / `proxy-cache` / `response-compress` / `access-log` / `circuit-breaker` / `request-validation` / `grpc-transcode` / `ext-plugin-pre-req` 等）、共享 Lettuce Redis、多节点实时同步总线（Redis/PG）、K8s Watch 适配器、主动上游健康检查与 K8s `/healthz` `/readyz` 探针、W3C `traceparent` + 异步 OTLP 导出、单 EventLoop 无锁池与时间轮、无锁指标窗口、灰度/熔断/限流/隔离与管理 API |
| | `rover-gateway-bootstrap` | Gateway 启动器（产物 `target/app.jar`），将 `YAML > -D > 默认值` 收敛为不可变 `GatewayOptions` 及 `TlsSettings` / `HealthCheckSettings` / `OtlpSettings` |
| | `rover-gateway-adapter-nacos` | 可选 Nacos 服务发现适配器（Maven `nacos` profile） |
| | `rover-gateway-test/backend` | 网关端到端演示服务与回归测试（`rover-demo`），旁配测试前端与 `stream-lab` |
| **控制台** | `rover-admin` | Spring Boot 轻量控制台（产物 `target/app.jar`，瘦身后 **53 MB**、`-61.3%`）：framed-sheet UI、可视化 Radix 路由与 18 插件中心（`js/pages/plugins.js`）、安全响应头/防爆破/自助改密/实时 RBAC、遥测采集与历史日志查询（`/api/logs`），以及数据库主备 HA 租约（`com.rover.admin.cluster.JdbcDistributedLeaseManager`、`/api/cluster/lease`） |
| **多语言工具链与 SDK** | `roverctl/` | 零三方依赖 Rust 运维与压测 CLI（`diff` / `apply` / `doctor` / `bench`，详见 [`ROVERCTL.zh-CN.md`](./ROVERCTL.zh-CN.md)） |
| | `ext-runners/` | 零三方依赖 Rust & Python 外部路由插件 Runner（对接 `ext-plugin-pre-req`，详见 [`ext-runners/README.md`](../ext-runners/README.md)） |
| | `clients/` | 零三方依赖 Python / Node.js / Go Nameserver HTTP 注册与 ETag 304 发现 SDK（详见 [`clients/README.md`](../clients/README.md)） |
| **部署、可观测与官网** | `deploy/helm/` | 生产级 Kubernetes Helm v2 Chart（HPA/PDB/TLS-mTLS/ZGC 与 K8s Watch RBAC，详见 [`deploy/helm/README.md`](../deploy/helm/README.md)） |
| | `deploy/observability/` | Grafana v10+ 监控大盘与 Prometheus 告警规则（对齐 `/_manage/prometheus`，详见 [`deploy/observability/README.md`](../deploy/observability/README.md)） |
| | `site/` | 静态产品官网与交互式架构展示页（[`site/index.html`](../site/index.html)） |

---

## 1. Gateway：一个全协议请求的完整生命周期

```text
客户端 HTTP/1.1 · HTTPS/TLS · h2 / h2c · gRPC · SSE · WS / WSS
  │
  ▼
[1] GatewayApplication            (rover-gateway-bootstrap)
      读取 YAML → 合并成不可变 GatewayOptions + TlsSettings + HealthCheckSettings + OtlpSettings
      → GatewayHttpServer.builder(...).tls(...).healthCheck(...).otlp(...).build()
  │
  ▼
[2] GatewayHttpServer             (rover-gateway-core/.../server & .../tls)
      启动 Netty Boss/Worker/Biz 线程组（workerThreads 默认 0 自动收敛 [2, 16]，ioTransport 默认 auto），
      委托 GatewayRuntimeConfigSeeder 播种运行态配置；
      - 启用 TLS 时挂载 SniCertRegistry（支持 reloadTls 零停机热换证）→ GatewayAlpnHandler（协商 h2 / http/1.1）
      - 明文端口挂载 Http2CleartextDetector（同一端口自动识别 HTTP/1.1 与明文 h2c prior-knowledge，HTTP/1.1 零开销）
      - 连接级 InboundRequestStall 复用单 Watch 槽位 + 低频后台 Sweeper（热路径零每请求 ScheduledFuture）
      → InboundIdleCloser → CorsHandler → GatewayHttpServerHandler
  │
  ▼
[3] GatewayHttpServerHandler      (rover-gateway-core/.../server)
      ① 占连接锁、优先零鉴权响应 K8s 探针 GET /healthz（UP/DOWN）与 /readyz（READY / drain 后 503 DRAINING），分流 /_manage/**
      ② 申请整机在途许可，创建按需懒分配的 GatewayRequestContext + InboundBodyPipe（FullHttpRequest 显式释放防堆外泄漏）
      ③ 入口解析/生成 W3C traceparent/tracestate（W3cTraceContext + GatewayRequestTracer，遵循 parent-sampled 标志），
         登记显式 onStreamStarted 回调（SSE 首包提前归还许可）
      ④ 交给 DefaultFilterChain 推进异步过滤器链；请求结束采样落本地 TraceBuffer 并可选异步投递 OtlpTraceExporter（OTLP/HTTP JSON）
  │
  ▼
[4] 四段式过滤器链                 (rover-gateway-core/.../filter)
      AccessLogFilter        (MIN+100)  完成时打 debug 访问日志
      MetricsFilter          (MIN+200)  完成时写入 MetricsRegistry（热路径无锁 FinalResponseWindow + LongAdder 在途计数 +
                                        MetricsTimeRing + RouteVersionMetricsAggregator）
      ── 第 1 段 ──
      RouteMatchFilter       (MIN+250)  RadixRouteTree O(L) 多维路由匹配（精确/参数 :id/通配 *path/前缀 + Host/Method/Header/Query/优先级），未命中即 404
      ── 第 2 段 ──
      RoutePluginFilter      (MIN+275)  路由级插件引擎（详见 ROUTE_PLUGINS.zh-CN.md）：按优先级执行预编译不可变 CompiledPlugin[]
                                        18 大内置插件：access-log / mock-response / proxy-cache / ip-restriction /
                                        request-validation / waf (Aho-Corasick 线性抗 ReDoS) / cors / circuit-breaker /
                                        fault-injection / key-auth / jwt-auth / ext-plugin-pre-req (Netty TCP/UDS RPC) /
                                        rate-limit (本地 GCRA / Redis Lua) / grpc-transcode / header-rewrite /
                                        response-rewrite / response-compress (gzip/deflate) / traffic-mirror
                                        （无插件零分配直通；启用路由级 rate-limit 时跳过全局限流）
      RateLimitFilter        (MIN+300)  本地限流（令牌桶 / 滑动窗口）
      [外部 SPI / 配置插件]   (默认 0)    全局 Filter 扩展（此时已可直接读取命中的 RouteConfig 与路径参数）
      ── 第 3 段 ──
      UpstreamSelectFilter   (MAX-100)  灰度选版本 → 本地服务发现缓存 → 路由代次级隔离 → 主动健康检查（ActiveHealthChecker /
                                        InstanceHealthTracker）→ 熔断过滤 → LB 选点
      ── 第 4 段 ──
      ProxyForwardFilter     (MAX)      拼接目标 URL → 透传 W3C traceparent → 流式转发 → 连接失败同版本换台重试 → 提交结果
  │
  ▼
[5] HttpProxyClient               (rover-gateway-core/.../proxy)
      共享 ProxyHeaderSupport 处理逐跳/透传头、空 Body 一次构造零拷贝快路径与 W3C traceparent/tracestate 传播，按协议分派：
      - HTTP/1.1 · HTTPS · SSE → NettyUpstreamClient（与入站共 EventLoop，单 EventLoop 无锁 EventLoopChannelPool +
                                 O(1) UpstreamTimeoutWheel + 无正则 ParsedTarget + 原生出站 TLS/SNI OutboundTlsSupport；
                                 拆分为 NettyUpstreamExchange / NettyStreamBackpressureHandler /
                                 NettyUpstreamResponseHandler / NettyUpstreamPoolHandler）
      - HTTP/2 (h2/h2c) · gRPC → NettyHttp2UpstreamClient + NettyHttp2StreamHandler
                                 （按 (EventLoop, host, port, tls) 复用单连接多路复用 HTTP/2，完整透传 gRPC 5 字节帧、
                                 双向流与 Trailers/Trailers-Only）
      - WebSocket (WS/WSS)     → WebSocketProxyClient（独立非池化双向中继，原生支持 WSS 出站；
                                 拆分为 WebSocketRelaySession / WebSocketRelayHandler / WebSocketUpstreamHandshakeHandler）
      - outbound=jdk           → JDK HttpClient + JdkStreamingResponseSubscriber（历史回退与对照路径）
```

---

## 2. Gateway：一次路由热更新如何做到“原子生效、重启可对账”

```text
PUT / POST / DELETE /_manage/routes
  │
  ▼
GatewayManageApi                  (rover-gateway-core/.../manage)
  路由分发门面 + ManageRequestSupport 鉴权/参数解析，按域委托给：
  - ManageRouteHandler        路由查询 / 热更新 / 回滚 / 预检
  - ManagePluginHandler       路由插件清单 / 单路由插件热更新 / 可复用 pluginConfigs 管理
  - ManageRuntimeHandler      status（含安全姿态）/ live / metrics / traces / instances / configs
  - ManageIsolationHandler    路由代次级实例隔离与恢复
  - ManageConfigActionHandler 受控配置动作与幂等回执查询
  │
  ▼
GatewayRuntime                    (rover-gateway-core/.../runtime)
  轻量运行时容器与门面，委托给 RouteTableManager
  │
  ▼
RouteTableManager                 (rover-gateway-core/.../runtime)
  ① 幂等重放检查（按 operationId + SHA-256 请求摘要查持久回执）
  ② 乐观锁检查（expectedRevision == currentRevision）
  ③ RouteValidator 清洗校验 + 维护 resourceUid / generation + 检查活动实例隔离 + 持久化规范路由序
  ④ 落盘前预构建：提前组装下一版 RouteMatcher、RoutePluginSnapshot（预编译全部路由插件）与完整 FilterChain（失败不脏盘）
  ⑤ 事务落盘：RouteOperationStore 将新路由快照与操作回执同事务提交到数据库（默认嵌入式 SQLite 单文件 `DELETE`+`FULL`，可切 MySQL/PG/H2）+ Fence 文件
  ⑥ 原子发布：切换 routeMatcherRef / pluginSnapshotRef（关闭旧插件实例）/ StaticUpstreamCluster / filters
  ⑦ 排空失效长连接：StreamLifecycleCoordinator 对不再匹配的 SSE/WS 错峰优雅结束
```

---

## 3. Nameserver：双协议如何收敛到同一套注册与发现模型

Nameserver 保留 **Java 自定义 TCP（默认 8888）** 与 **跨语言 HTTP+JSON（默认 8889，支持注册与 `ETag` 304 发现）** 两条接入路径，业务规则统一收敛到 `RegistrationService` 与 `InMemoryServiceRegistry`：

```text
Java 服务 (rover-nameserver-client / starter)        非 Java 服务 (clients/ Python/Node/Go SDK 或 Registrar)
  │ TCP 自定义帧 (8888)                                 │ HTTP+JSON /v1/client/instances/* (8889)
  │ 注册 / 心跳 / 订阅 / 推送                             │ 注册 / 心跳 / 注销 + GET /v1/client/instances (ETag 304)
  ▼                                                     ▼
NameserverTcpServer → NameserverRequestDispatcher    NameserverHttpManageServer（含空闲超时加固）→ NameserverClientApi
  │ 发布强类型事件 (event/model/*)                       │ Bearer 鉴权 + 64KiB 限长 + UUID 校验 + ETag 条件响应
  ▼                                                     │
RegisterListener / HeartbeatListener / ...              │
  └──────────────────────────┬──────────────────────────┘
                             ▼
                  RegistrationService               (rover-nameserver-core/.../registration)
                    校验 RegistrationOwner 归属权（防旧 session 覆盖新实例）
                             │
              ┌──────────────┼──────────────┐
              ▼              ▼              ▼
  InMemoryServiceRegistry  PushService   NameserverMetricsRegistry
   原子更新 + revision++   向订阅方推送   统计生命周期计数与事件环（新→旧排序）
                             全量快照        供 NameserverManageApi 查询
              ▲
  HealthChecker（定时扫描超时实例，标不健康/剔除并触发 PushService）
```

---

## 4. Admin 控制台：安全过滤链、服务聚合与 HA 主备租约

`rover-admin` 是可选旁路轻量控制台，**不进入 Gateway 转发热路径**，主要由四条清晰子链路组成：

### 4.1 请求安全、防爆破、自助改密与实时 RBAC（`com.rover.admin.security`）

```text
HTTP Request
  ├─ [0] AdminSecurityConfiguration           安全响应头（CSP / X-Frame-Options / Referrer-Policy 等）+ LoginRateLimiter 登录防爆破
  ├─ [1] Spring Security Session / CSRF       AdminUserStore（BCrypt，禁止停用最后一个管理员）+ AdminAuthController
  │                                           （usingDefaultPassword 检测与 POST /api/auth/password 自助改密 + Session ID 轮换）
  └─ [2] AdminSecurityFilters.Permissions     按路径+方法实时检查 RBAC 权限（READ / MANAGE_SYSTEM）与优雅停机停写守卫
                                                │
                                                ▼
                                       AdminSecurityService (实现 AdminAccess)
                                         └─ SecurityJdbcSupport 统一事务提交/回滚与审计落盘
```

### 4.2 管理口聚合与遥测采集（`com.rover.admin.service` / `log` / `client`）

- **`AdminConfigService`** 作为统一服务门面：
  - **写控制链路**：直接经 `ManageHttpClient` 调用 Gateway / Nameserver `/_manage/**`，并通过 `AdminAuditLogger` 写入 `RecordStore`（`CONFIG_CHANGE` / `ROLLBACK` / `ERROR`）；
  - **只读观测链路**：委托 `AdminObservabilityReader` 并行拉取 status / live / metrics / traces / instances / events / configs；
- **`TelemetryCollector`** 通过 `PeriodicTask` 定时驱动，将组件/实例健康翻转、指标采样与去重后的慢/错误链路写入 `RecordStore`（供 `GET /api/logs` 历史查询）。

### 4.3 多副本 HA 分布式租约（`com.rover.admin.cluster`）

- `ClusterLeaseConfiguration` + `ClusterLeaseProperties`（`rover.cluster.lease.*`）装配 `JdbcDistributedLeaseManager`；
- 基于共享数据库的 `rover_cluster_leases` 表维护主备领导权与单调递增 `fencingToken`（防脑裂），并由 `ClusterLeaseController` 暴露只读端点 `GET /api/cluster/lease`。

### 4.4 前端模块化 SPA（`rover-admin/src/main/resources/static/js/pages/`）

- **Framed-sheet 控制面板与 18 插件中心**：`pages/plugins.js` + `pages/routes.js` 等页面提供 Radix 多维路由编辑、18 大内置插件一键预设、模板管理、SRE 安全姿态横幅、搜索筛选、实时暂停、自助改密弹窗与多语言 SDK 接入引导，由 `rover-admin/src/test/js/*.test.cjs` 守护。

---

## 5. 统一多数据库存储层（SQLite 默认，可切换 MySQL / PostgreSQL / H2）

全套组件共享 `rover-common` 下的 [`com.rover.common.db`](../rover-common/src/main/java/com/rover/common/db/package-info.java) 抽象层：

```text
DatabaseType (SQLITE | MYSQL | POSTGRESQL | H2)
  → DatabaseConfig   不可变配置对象（解析嵌入式文件路径或 JDBC URL / 账号密码）
  → RoverDataSource  创建 HikariCP 连接池或直连，自动初始化 SQLite WAL / busy_timeout
  → SqlDialect + SqlSchemaHelper  统一跨库 DDL、条件加列、索引与热备份
```

各组件持久化落点：
- **Gateway**（默认嵌入式 SQLite 单文件 `config/routes.overlay.json.state.db`，`DELETE` + `FULL` 同步，`rover.gateway.storage.*`）：`RouteOperationStore`（路由快照与幂等回执）、`RouteInstanceIsolationStore` + `RouteIsolationCodec`（持久实例隔离）、`GatewayConfigActionStore`（配置动作回执）；
- **Admin**（默认嵌入式 SQLite WAL `./rover-logs/rover.db`，`rover.admin.storage.type=sqlite`）：`JdbcRecordStore`（遥测与操作诊断记录）、`AdminUserStore`（控制台账号）、`SecurityJdbcSupport`（审计记录）、`JdbcDistributedLeaseManager`（多副本 HA 租约 `rover_cluster_leases`）。

> 生产切换 MySQL / PostgreSQL 示例见 [`deploy/production/README.md`](../deploy/production/README.md) 与 [`configuration-reference.zh-CN.md`](./configuration-reference.zh-CN.md)。

---

## 6. 配置如何从 YAML / `-D` 流入核心模块（零隐式暗渠）

- **唯一合并边界**：Gateway 启动时 `GatewayConfig.toGatewayOptions()` 按 **`YAML > -D > GatewayDefaults`** 生成不可变强类型对象 [`GatewayOptions`](../rover-gateway-core/src/main/java/com/rover/gateway/core/config/GatewayOptions.java)。
- **核心约束**：不再使用 `System.setProperty(...)` 跨层回写；`GatewayHttpServer`、`GatewayRuntime`、`GatewayHttpServerHandler`、`HttpProxyClient`、`NettyUpstreamClient`、`NettyHttp2UpstreamClient`、`WebSocketProxyClient`、`StreamAdmission`、`RouteValidator` 全部显式消费 `GatewayOptions`。
- **单测兼容**：未显式传入 `GatewayOptions` 的便捷构造器会在入口处调用一次 `GatewayOptions.fromSystemProperties()`，保持所有独立测试零改动兼容。

---

## 7. 模块与核心包速查表

| 我想改什么 | 直接打开这些文件 |
| :--- | :--- |
| **加一个全局网关过滤器** | `rover-common/.../spi/filter/Filter.java`、`GatewayFilterAssembler.java` |
| **配置或扩展路由级插件（推荐，18 内置）** | `rover-common/.../spi/plugin/RoutePluginFactory.java`、`RoutePluginFilter.java`、`RoutePluginCompiler.java`、`plugin/builtin/*`、`plugin/waf/*`、`plugin/jwt/*`（RS256/ES256 + JWKS/OIDC）、`plugin/ext/*`、[`ROUTE_PLUGINS.zh-CN.md`](./ROUTE_PLUGINS.zh-CN.md) |
| **改共享 Lettuce Redis 连接池（分布式限流/缓存/同步）** | `core/redis/SharedRedisClientRegistry.java`、`AsyncRedisClient.java`、`RedisClientOptions.java` |
| **改异步结构化访问日志（JSONL / HTTP / OTLP）** | `core/logging/AsyncAccessLogWriter.java`、`FileAccessLogSink.java`、`HttpAccessLogSink.java`、`AccessLogSettings.java` |
| **改多节点实时配置同步总线（Redis / PG / 轮询）** | `core/sync/ConfigSyncBus.java`、`RedisConfigSyncBus.java`、`PostgresConfigSyncBus.java`、`PollingConfigSyncBus.java` |
| **改 Kubernetes `Ingress` / `HTTPRoute` Watch 同步** | `core/k8s/K8sGatewaySyncAdapter.java`、`K8sApiClient.java`、`K8sRouteTranslator.java`、`K8sSyncSettings.java` |
| **改路由匹配规则（Radix/前缀/参数/域名/方法/Header）** | `RouteConfig.java`、`RadixRouteTree.java`、`RoutePathPattern.java`、`RouteCondition.java`、`RouteMatcher.java`、`RouteMatchFilter.java` |
| **改原生 TLS/SNI 热重载、BoringSSL/mTLS、ALPN 与 `h2c` 检测** | `core/tls/TlsSettings.java`、`SniCertRegistry.java`、`TlsContextFactory.java`、`GatewayAlpnHandler.java`、`OutboundTlsSupport.java`、`core/server/Http2CleartextDetector.java` |
| **改端到端 HTTP/2（`h2`/`h2c`）与 gRPC 多路复用代理** | `core/proxy/NettyHttp2UpstreamClient.java`、`NettyHttp2StreamHandler.java`、`HttpProxyClient.java` |
| **改数据面热路径无锁池 / 时间轮 / 零拷贝 / 无锁指标** | `core/proxy/EventLoopChannelPool.java`、`UpstreamTimeoutWheel.java`、`ParsedTarget.java`、`ProxyHeaderSupport.java`、`core/server/InboundRequestStall.java`、`core/metrics/FinalResponseWindow.java`、`MetricsRegistry.java` |
| **改主动健康检查与 K8s `/healthz` `/readyz` 探针** | `core/health/HealthCheckSettings.java`、`InstanceHealthTracker.java`、`ActiveHealthChecker.java`、`GatewayRuntime.java`、`GatewayHttpServerHandler.java` |
| **改 W3C `traceparent` 与 OTLP/HTTP 异步导出** | `core/trace/W3cTraceContext.java`、`OtlpSettings.java`、`OtlpTraceExporter.java`、`GatewayRequestTracer.java`、`ProxyHeaderSupport.java` |
| **改灰度分流 / 负载均衡 / 熔断 / 隔离** | `UpstreamSelector.java`、`UpstreamSelectFilter.java`、`WeightedTargetRouter.java` |
| **改转发逻辑 / 请求头清洗 / 重试条件** | `ProxyForwardFilter.java`、`ProxyHeaderSupport.java`、`NettyUpstreamClient.java`、`HttpProxyClient.java`、`WebSocketProxyClient.java` |
| **改网关管理口 `/_manage/**` 端点** | `GatewayManageApi.java` → `ManageRouteHandler` / `ManagePluginHandler` / `ManageRuntimeHandler` / `ManageIsolationHandler` / `ManageConfigActionHandler` |
| **改网关指标聚合与时间窗口** | `MetricsRegistry.java`、`FinalResponseWindow.java`、`MetricsTimeRing.java`、`RouteVersionMetricsAggregator.java`、`MetricsExporter.java` |
| **运行真实数据面性能压测与看调优报告** | `rover-gateway-core/src/test/.../perf/GatewayDataPlaneBenchmarkTest.java`、[`PERFORMANCE_BENCHMARK.zh-CN.md`](./PERFORMANCE_BENCHMARK.zh-CN.md) |
| **用 Rust CLI 做声明式路由 diff / apply / doctor / bench** | `roverctl/`、[`ROVERCTL.zh-CN.md`](./ROVERCTL.zh-CN.md) |
| **用 Rust / Python 编写外部路由插件** | `ext-runners/rust-runner/`、`ext-runners/python-runner/`、[`ext-runners/README.md`](../ext-runners/README.md) |
| **用 Python / Node.js / Go 零依赖 SDK 注册与 ETag 发现** | `clients/python/`、`clients/node/`、`clients/go/`、[`clients/README.md`](../clients/README.md) |
| **改路由热更新 / 版本回滚 / 幂等回执** | `RouteTableManager.java`、`RouteOperationStore.java`、`RouteOverlayStore.java` |
| **改 SSE / WebSocket 排空与发现对账** | `StreamLifecycleCoordinator.java`、`LongLivedRegistry.java`、`StreamAdmission.java` |
| **加一个网关启动期配置项** | `GatewayDefaults.java` → `GatewayOptions.java` → `GatewayConfig.java` |
| **改服务注册、租约过期与快照推送** | `rover-nameserver-core/.../registration/RegistrationService.java`、`InMemoryServiceRegistry.java`、`HealthChecker.java`、`PushService.java` |
| **改非 Java HTTP 注册与 ETag 服务发现 API** | `rover-nameserver-core/.../clientapi/NameserverClientApi.java`、`NameserverHttpManageServer.java` |
| **改多数据库方言或连接池初始化** | `rover-common/.../db/RoverDataSource.java`、`DatabaseConfig.java`、`SqlDialect.java`、`SqlSchemaHelper.java` |
| **复用通用前置参数校验** | `rover-common/.../util/Checks.java` |
| **改 Admin 安全加固、登录防爆破、改密与实时 RBAC** | `rover-admin/.../security/AdminSecurityConfiguration.java`、`LoginRateLimiter.java`、`AdminAuthController.java`、`AdminSecurityFilters.java`、`AdminSecurityService.java`、`AdminUserStore.java` |
| **改 Admin 仪表盘聚合或管理口代理** | `rover-admin/.../web/AdminConfigController.java`、`AdminPluginController.java`、`service/AdminConfigService.java`、`service/AdminObservabilityReader.java`、`service/AdminAuditLogger.java` |
| **改 Admin 遥测采样与历史日志落盘** | `rover-admin/.../log/TelemetryCollector.java`、`config/LogStoreConfiguration.java` |
| **改 Admin HA 分布式主备租约（`com.rover.admin.cluster`）** | `rover-admin/.../cluster/JdbcDistributedLeaseManager.java`、`DistributedLeaseManager.java`、`ClusterLeaseProperties.java`、`LeaseRecord.java`、`web/ClusterLeaseController.java` |
| **查 K8s Helm Chart、Grafana/Prometheus 与静态官网** | [`deploy/helm/README.md`](../deploy/helm/README.md)、[`deploy/observability/README.md`](../deploy/observability/README.md)、[`site/index.html`](../site/index.html) |

---

## 8. 可读性底线护栏（离线可用）

根目录 [`pom.xml`](../pom.xml) 已集成 `maven-checkstyle-plugin` 与 [`config/checkstyle/checkstyle.xml`](../config/checkstyle/checkstyle.xml)，在 `validate` 阶段自动检查所有主源码（`src/main/java`）：

- 禁止单行堆叠多条语句（`OneStatementPerLine`）
- 单行最大长度 `135` 字符（`LineLength`）
- 单文件最大行数 `750` 行（`FileLength`）

随时可在根目录单独运行离线校验：`mvn -o checkstyle:check`。
