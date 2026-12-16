# Rover-Suite 5~10 分钟源码导读地图

> 这份文档面向**第一次打开源码的人类程序员**。不需要通读全部 12 个模块，顺着下面的 6 条主干链路和速查表在 IDE 里点击核心类，5~10 分钟即可掌握 **Gateway + Nameserver + Ops Agent + Admin + 多数据库存储** 的全套架构。

---

## 0. 全景模块地图（12 个 Maven 模块）

| 层次 | 模块 | 核心职责 |
| :--- | :--- | :--- |
| **公共基座** | `rover-common` | 协议帧、SPI 扩展接口（`Filter` / `RoutePlugin` / `LoadBalancer`）、多数据库抽象（`db`）、落盘记录库（`log`）、轻量断言（`Checks`） |
| **注册中心** | `rover-nameserver-core` | 纯内存服务注册表、TCP + HTTP 双协议注册入口、租约健康检查、订阅与快照推送、旁路管理口 |
| | `rover-nameserver-bootstrap` | Nameserver 独立启动器与 YAML 配置装配 |
| | `rover-nameserver-client` | Java TCP 客户端（注册、心跳、重连、订阅与状态重放） |
| | `rover-nameserver-starter` | Spring Boot 自动注册 Starter |
| **网关数据面** | `rover-gateway-core` | Netty 异步 HTTP/SSE/WebSocket 代理、四段式过滤器链、路由级插件引擎（8 大内置插件 + 零分配快照）、灰度/熔断/限流/隔离、路由热更新与管理 API |
| | `rover-gateway-bootstrap` | Gateway 启动器，将 `YAML > -D > 默认值` 收敛为不可变 `GatewayOptions` |
| | `rover-gateway-adapter-nacos` | 可选 Nacos 服务发现适配器 |
| | `rover-gateway-test/backend` | 网关端到端演示服务与回归测试（`rover-demo`） |
| **运维 Agent** | `rover-agent-core` | 零框架依赖的纯领域层：会话/任务/事件/计划/动作/时间线模型与读写端口（`port`） |
| | `rover-agent-runtime` | Agent 编排引擎：调查循环、规则证据门控、受控权重/配置动作状态机、变更时间线与 JDBC 持久化 |
| **控制台** | `rover-admin` | Spring Boot 控制台：静态 SPA API、RBAC 与双人恢复写停控制、遥测采集、大模型网关、Agent 端口适配器 |

---

## 1. Gateway：一个 HTTP / SSE / WebSocket 请求的完整生命周期

```text
客户端 HTTP / SSE / WebSocket
  │
  ▼
[1] GatewayApplication            (rover-gateway-bootstrap)
      读取 YAML → 合并成不可变 GatewayOptions → GatewayHttpServer.builder(...).build()
  │
  ▼
[2] GatewayHttpServer             (rover-gateway-core/.../server)
      启动 Netty Boss/Worker/Biz 线程组，委托 GatewayRuntimeConfigSeeder 播种运行态配置，
      挂载 HttpServerCodec → InboundIdleCloser → CorsHandler → GatewayHttpServerHandler
  │
  ▼
[3] GatewayHttpServerHandler      (rover-gateway-core/.../server)
      ① 占连接锁、检查 /_manage/** 管理口分流
      ② 申请整机在途许可（Semaphore），创建 GatewayRequestContext + InboundBodyPipe
      ③ 登记显式 onStreamStarted 回调（SSE 首包即提前归还许可）
      ④ 交给 DefaultFilterChain 推进异步过滤器链（链路追踪委托 GatewayRequestTracer，响应写出委托 InboundResponseWriter）
  │
  ▼
[4] 四段式过滤器链                 (rover-gateway-core/.../filter)
      AccessLogFilter        (MIN+100)  完成时打 debug 访问日志
      MetricsFilter          (MIN+200)  完成时写入 MetricsRegistry（内部拆分为 MetricsTimeRing + RouteVersionMetricsAggregator）
      ── 第 1 段 ──
      RouteMatchFilter       (MIN+250)  路由匹配前置，挂上 RouteConfig，未命中即 404
      ── 第 2 段 ──
      RoutePluginFilter      (MIN+275)  路由级插件引擎（详见 ROUTE_PLUGINS.zh-CN.md）：按优先级执行预编译
                                        CompiledPlugin[]（无插件零分配直通；启用路由级 rate-limit 时跳过全局限流）
      RateLimitFilter        (MIN+300)  本地限流（令牌桶 / 滑动窗口）
      [外部 SPI / 配置插件]   (默认 0)    全局 Filter 扩展（此时已可直接读取命中的 RouteConfig）
      ── 第 3 段 ──
      UpstreamSelectFilter   (MAX-100)  灰度选版本 → 服务发现 → 路由级隔离 → 熔断过滤 → LB 选点
      ── 第 4 段 ──
      ProxyForwardFilter     (MAX)      拼接目标 URL → 流式转发 → 连接失败同版本换台重试 → 提交结果
  │
  ▼
[5] HttpProxyClient               (rover-gateway-core/.../proxy)
      共享 ProxyHeaderSupport 处理逐跳/透传头，按请求协议与配置分派：
      - 普通 HTTP / SSE   → NettyUpstreamClient（与入站共 EventLoop，零整包拷贝；
                            内部拆分为 NettyUpstreamExchange / NettyStreamBackpressureHandler /
                            NettyUpstreamResponseHandler / NettyUpstreamPoolHandler）
      - WebSocket Upgrade → WebSocketProxyClient（独立非池化双向中继；
                            内部拆分为 WebSocketRelaySession / WebSocketRelayHandler / WebSocketUpstreamHandshakeHandler）
      - outbound=jdk      → JDK HttpClient + JdkStreamingResponseSubscriber（HTTPS 上游回退路径）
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
  - ManageRuntimeHandler      status / live / metrics / traces / instances / configs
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
  ③ RouteValidator 清洗校验 + 维护 resourceUid / generation + 检查活动实例隔离
  ④ 落盘前预构建：提前组装下一版 RouteMatcher、RoutePluginSnapshot（预编译全部路由插件）与完整 FilterChain（失败不脏盘）
  ⑤ 事务落盘：RouteOperationStore 将新路由快照与操作回执同事务提交到数据库（默认 SQLite WAL，可切 MySQL/PG/H2）+ Fence 文件
  ⑥ 原子发布：切换 routeMatcherRef / pluginSnapshotRef（关闭旧插件实例）/ StaticUpstreamCluster / filters
  ⑦ 排空失效长连接：StreamLifecycleCoordinator 对不再匹配的 SSE/WS 错峰优雅结束
```

---

## 3. Nameserver：双协议如何收敛到同一套注册与推送模型

Nameserver 有意保留 **Java 自定义 TCP（默认 8888）** 与 **跨语言 HTTP+JSON（默认 8889）** 两条接入路径，但业务规则全部收敛到同一个 `RegistrationService` 与 `InMemoryServiceRegistry`：

```text
Java 服务 (rover-nameserver-client / starter)        非 Java 服务 (Go / Python / Node / C++)
  │ TCP 自定义帧 (8888)                                 │ HTTP+JSON /v1/client/instances/* (8889)
  ▼                                                     ▼
NameserverTcpServer → NameserverRequestDispatcher    NameserverHttpManageServer → NameserverClientApi
  │ 发布强类型事件 (event/model/*)                       │ Bearer 鉴权 + 64KiB 限长 + UUID 校验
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
   原子更新 + revision++   向订阅方推送   统计生命周期计数与事件环
                             全量快照        供 NameserverManageApi 查询
              ▲
  HealthChecker（定时扫描超时实例，标不健康/剔除并触发 PushService）
```

---

## 4. Ops Agent：调查、计划、审批与效果核验闭环

Ops Agent 采用**六边形架构**，严格隔离纯领域逻辑、运行时编排与 Spring Web 接入：

```text
用户提问 / 告警事件 (/api/agent/events/ingest) / 发布事件 (/api/agent/releases/ingest)
  │
  ▼
rover-admin (com.rover.admin.agent.*)
  AgentController / AgentActionController / AgentPlanController /
  GatewayConfigActionController / AutoExecutionPolicyController / ChangeTimelineController
  │
  ▼
rover-agent-core (com.rover.agent.core.*)
  ├─ model/ + port/             零框架依赖的纯领域记录与只读/受控写端口契约
  └─ capability/                CapabilityExecutor（门面）→ CapabilityEvidenceSupport +
                                GatewayTopologyCapabilityReader / ObservabilityCapabilityReader /
                                HistoryAndTelemetryCapabilityReader
  │
  ▼
rover-agent-runtime (com.rover.agent.runtime.*)
  ├─ AgentOrchestrator          会话与调查任务入口，维护单会话互斥与 SSE 事件流
  ├─ task/ + llm/ + tool/       异步 Worker、模型弹性调用（ProviderIsolation）、只读运维工具集（OpsTools）
  ├─ action/                    AgentActionService（灰度权重变更门面，拆分为 ActionAccessSupport /
  │                             ActionProposalCoordinator / ActionApprovalCoordinator /
  │                             ActionExecutionCoordinator / ActionCertificationCoordinator）
  │                             与 GatewayConfigActionService（受限配置动作）
  │                             —— 预检 → 不可变 RemediationPlan → 人工审批/预授权 → 执行 → 业务效果核验/补偿
  ├─ timeline/                  ChangeTimelineService + JdbcChangeTimeline（聚合路由/实例/配置/发布变更时间线）
  ├─ knowledge/ + journal/      版本化知识库草稿审批、事件复盘与资源历史结论
  └─ repository/                AgentStore → JdbcAgentStore（门面）+ AgentJdbcTemplate +
                                AgentSchemaMigrations / AgentSchemaGovernanceMigrations（v1..v26 跨库迁移）+
                                分域仓储（JdbcSessionRepositories / JdbcTaskRepositories / JdbcActionRepositories /
                                JdbcGatewayConfigActionRepository / JdbcGovernanceRepositories /
                                JdbcKnowledgeRepositories / JdbcDurableJobSupport / JdbcCaseQuerySupport）
  │
  ▼ (通过 rover-agent-core/.../port 定义的纯接口反向回调)
rover-admin (com.rover.admin.agent.adapter.*)
  只读端口：AdminRouteReadAdapter / AdminInstanceReadAdapter / AdminMetricReadAdapter /
           AdminTraceReadAdapter / AdminEventReadAdapter / AdminConfigReadAdapter
  受控写端口：AdminRouteControlAdapter / AdminGatewayConfigActionAdapter
```

> **核心安全红线**：Agent 绝不绕过管理口直连业务服务；所有路由与配置变更都必须携带 `expectedRevision` / `resourceUid` / `generation` / `operationId`，遇到超时或 5xx 时必须按原 `operationId` 回查对账，禁止盲目重试。

---

## 5. Admin 控制台：安全过滤链、服务聚合与大模型网关

`rover-admin` 是可选旁路控制台，**不进入 Gateway 转发热路径**，主要由四条清晰子链路组成：

### 5.1 请求安全与写停控制（`com.rover.admin.security`）

```text
HTTP Request
  ├─ [1] AgentSecurityFilters.ReleasePayload  限制发布事件请求体 <= 16KiB
  ├─ [2] AgentSecurityFilters.Machine         校验 Bearer rvr_* 机器令牌（ALERT / RELEASE 分流）
  ├─ [3] Spring Security Session / CSRF       AdminUserStore（BCrypt，禁止停用最后一个管理员）
  └─ [4] AgentSecurityFilters.Permissions     按路径+方法实时检查 RBAC 权限与全局写停开关
                                                │
                                                ▼
                                       AgentSecurityService (实现 AgentAccess)
                                         ├─ WriteStopControl    代次化写停 + 15 分钟双人恢复审批
                                         ├─ MachineTokenStore   机器令牌签发/撤销（仅存 SHA-256 哈希）
                                         └─ SecurityJdbcSupport 统一事务提交/回滚 + agent_audit 落盘
```

### 5.2 管理口聚合与遥测采集（`com.rover.admin.service` / `log` / `client`）

- **`AdminConfigService`** 作为统一服务门面：
  - **写控制链路**：直接经 `ManageHttpClient` 调用 Gateway / Nameserver `/_manage/**`，并通过 `AdminAuditLogger` 写入 `RecordStore`（`CONFIG_CHANGE` / `ROLLBACK` / `ERROR`）；
  - **只读观测链路**：委托 `AdminObservabilityReader` 并行拉取 status / live / metrics / traces / instances / events / configs；
- **`TelemetryCollector`** 通过 `PeriodicTask` 定时驱动：
  - 调用 `TimelineObservationCollector` 采集路由、实例与白名单配置快照喂给 `ChangeTimelineService`；
  - 将组件/实例健康翻转、指标采样与去重后的慢/错误链路写入 `RecordStore`。

### 5.3 大模型配置与路由网关（`com.rover.admin.agent.model`）

- `AdminModelController` → `AdminModelConfigService` → `ModelConfigStore` + `SecretCipher`（AES-GCM 加密保存 `model.properties`）；
- `AdminChatModelGateway` 实现 `ChatModelGateway`：按请求用途区分主模型（允许深度思考）与轻量/快速模型（禁用深度思考、收紧超时并按超时秒数缓存客户端），支持智谱 / DeepSeek（解析 `reasoning_content`）与 OpenAI 兼容协议（Ollama / vLLM 等）。

---

## 6. 统一多数据库存储层（SQLite 默认，可切换 MySQL / PostgreSQL / H2）

全套组件共享 `rover-common` 下的 [`com.rover.common.db`](../rover-common/src/main/java/com/rover/common/db/package-info.java) 抽象层：

```text
DatabaseType (SQLITE | MYSQL | POSTGRESQL | H2)
  → DatabaseConfig   不可变配置对象（解析嵌入式文件路径或 JDBC URL / 账号密码）
  → RoverDataSource  创建 HikariCP 连接池或直连，自动初始化 SQLite WAL / busy_timeout
  → SqlDialect + SqlSchemaHelper  统一跨库 DDL、条件加列、索引与热备份
```

各组件持久化落点：
- **Gateway**：`RouteOperationStore`（路由快照与幂等回执）、`RouteInstanceIsolationStore` + `RouteIsolationCodec`（持久实例隔离）、`GatewayConfigActionStore`（配置动作回执）；
- **Admin / Agent**：`JdbcAgentStore`（委托 `AgentJdbcTemplate`、`AgentSchemaMigrations`/`AgentSchemaGovernanceMigrations` 与分域仓储持久化会话/任务/计划/动作/时间线/知识库/审计）、`JdbcRecordStore`（遥测与操作记录）、`AdminUserStore`（控制台账号）、`SecurityJdbcSupport`（写停开关/双人审批/机器令牌）。

> 生产切换 MySQL / PostgreSQL 示例见 [`deploy/`](../deploy/) 与 [`configuration-reference.zh-CN.md`](./configuration-reference.zh-CN.md)。

---

## 7. 配置如何从 YAML / `-D` 流入核心模块（零隐式暗渠）

- **唯一合并边界**：Gateway 启动时 `GatewayConfig.toGatewayOptions()` 按 **`YAML > -D > GatewayDefaults`** 生成不可变强类型对象 [`GatewayOptions`](../rover-gateway-core/src/main/java/com/rover/gateway/core/config/GatewayOptions.java)。
- **核心约束**：不再使用 `System.setProperty(...)` 跨层回写；`GatewayHttpServer`、`GatewayRuntime`、`GatewayHttpServerHandler`、`HttpProxyClient`、`NettyUpstreamClient`、`WebSocketProxyClient`、`StreamAdmission`、`RouteValidator` 全部显式消费 `GatewayOptions`。
- **单测兼容**：未显式传入 `GatewayOptions` 的便捷构造器会在入口处调用一次 `GatewayOptions.fromSystemProperties()`，保持所有独立测试零改动兼容。

---

## 8. 模块与核心包速查表

| 我想改什么 | 直接打开这些文件 |
| :--- | :--- |
| **加一个全局网关过滤器** | `rover-common/.../spi/filter/Filter.java`、`GatewayFilterAssembler.java` |
| **配置或扩展路由级插件（推荐）** | `rover-common/.../spi/plugin/RoutePluginFactory.java`、`RoutePluginFilter.java`、`RoutePluginCompiler.java`、[`ROUTE_PLUGINS.zh-CN.md`](./ROUTE_PLUGINS.zh-CN.md) |
| **改路由匹配规则（前缀/域名/方法/Header）** | `RouteConfig.java`、`RouteMatcher.java`、`RouteMatchFilter.java` |
| **改灰度分流 / 负载均衡 / 熔断 / 隔离** | `UpstreamSelector.java`、`UpstreamSelectFilter.java`、`WeightedTargetRouter.java` |
| **改转发逻辑 / 请求头清洗 / 重试条件** | `ProxyForwardFilter.java`、`ProxyHeaderSupport.java`、`NettyUpstreamClient.java`、`HttpProxyClient.java`、`WebSocketProxyClient.java` |
| **改网关管理口 `/_manage/**` 端点** | `GatewayManageApi.java` → `ManageRouteHandler` / `ManagePluginHandler` / `ManageRuntimeHandler` / `ManageIsolationHandler` / `ManageConfigActionHandler` |
| **改网关指标聚合与时间窗口** | `MetricsRegistry.java`、`MetricsTimeRing.java`、`RouteVersionMetricsAggregator.java`、`MetricsExporter.java` |
| **改路由热更新 / 版本回滚 / 幂等回执** | `RouteTableManager.java`、`RouteOperationStore.java`、`RouteOverlayStore.java` |
| **改 SSE / WebSocket 排空与发现对账** | `StreamLifecycleCoordinator.java`、`LongLivedRegistry.java`、`StreamAdmission.java` |
| **加一个网关启动期配置项** | `GatewayDefaults.java` → `GatewayOptions.java` → `GatewayConfig.java` |
| **改服务注册、租约过期与快照推送** | `rover-nameserver-core/.../registration/RegistrationService.java`、`InMemoryServiceRegistry.java`、`HealthChecker.java`、`PushService.java` |
| **改非 Java HTTP 注册 API** | `rover-nameserver-core/.../clientapi/NameserverClientApi.java` |
| **改多数据库方言或连接池初始化** | `rover-common/.../db/RoverDataSource.java`、`SqlDialect.java`、`SqlSchemaHelper.java` |
| **复用通用前置参数校验** | `rover-common/.../util/Checks.java` |
| **改 Admin 权限过滤、写停或机器令牌** | `rover-admin/.../security/AgentSecurityFilters.java`、`AgentSecurityService.java`、`WriteStopControl.java`、`MachineTokenStore.java` |
| **改 Admin 仪表盘聚合或管理口代理** | `rover-admin/.../web/AdminConfigController.java`、`service/AdminConfigService.java`、`service/AdminObservabilityReader.java`、`service/AdminAuditLogger.java` |
| **改 Admin 遥测采样或变更时间线采集** | `rover-admin/.../log/TelemetryCollector.java`、`log/TimelineObservationCollector.java` |
| **改大模型协议适配或主/快模型路由** | `rover-admin/.../agent/model/AdminChatModelGateway.java`、`AdminModelConfigService.java`、`ModelConfigStore.java` |
| **改 Ops Agent 只读取数能力** | `rover-agent-core/.../capability/CapabilityExecutor.java` → `GatewayTopologyCapabilityReader` / `ObservabilityCapabilityReader` / `HistoryAndTelemetryCapabilityReader` |
| **改 Ops Agent 受控变更审批与执行** | `rover-agent-runtime/.../action/AgentActionService.java` → `ActionProposalCoordinator` / `ActionApprovalCoordinator` / `ActionExecutionCoordinator` / `ActionCertificationCoordinator` |
| **改 Ops Agent JDBC 持久化或迁移** | `rover-agent-runtime/.../repository/JdbcAgentStore.java`、`AgentJdbcTemplate.java`、`AgentSchemaMigrations.java`、`AgentSchemaGovernanceMigrations.java` |

---

## 9. 可读性底线护栏（离线可用）

根目录 [`pom.xml`](../pom.xml) 已集成 `maven-checkstyle-plugin` 与 [`config/checkstyle/checkstyle.xml`](../config/checkstyle/checkstyle.xml)，在 `validate` 阶段自动检查所有主源码（`src/main/java`）：

- 禁止单行堆叠多条语句（`OneStatementPerLine`）
- 单行最大长度 `135` 字符（`LineLength`）
- 单文件最大行数 `750` 行（`FileLength`）

随时可在根目录单独运行离线校验：`mvn -o checkstyle:check`。
