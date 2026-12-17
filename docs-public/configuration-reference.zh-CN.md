# 配置项参考

外部 `config/` 文件优先于 classpath 默认配置。启动配置修改后通常需要重启；Admin 中的运行时配置会写入对应的 `*-runtime.overlay.json`，并由组件决定是否立即应用。最终支持项、当前值、默认值和 `hotReloadable` 标记以 `GET /api/configs` 返回为准。

## 进程级安全、日志与探活（非 YAML）

| 开关 | 说明 |
| --- | --- |
| 环境变量 `ROVER_STRICT_SECURITY=true` | 空 `adminToken` / Nameserver 协议 `token` 时**拒绝启动**（本地默认不设，仅 WARN） |
| JVM `-Drover.strictSecurity=true` | 同上 |
| JVM `-Drover.log.level=INFO` | Gateway / Nameserver 内置 `logback.xml` 的根日志级别，默认 `INFO`（`io.netty` 与 `com.zaxxer.hikari` 固定 `WARN`）；排障时可临时设为 `DEBUG` |

探活端点：

| 端点 | 鉴权 | 用途与返回 |
| --- | --- | --- |
| `GET /healthz`（Gateway） | 免鉴权 | Kubernetes 存活探针（`livenessProbe`）：存活返 `200 {"status":"UP"}`，进程关闭终态返 `503 {"status":"DOWN"}`；不占业务在途许可 |
| `GET /readyz`（Gateway） | 免鉴权 | Kubernetes 就绪探针（`readinessProbe`）：可接流返 `200 {"status":"READY"}`，进入优雅摘流后立即返 `503 {"status":"DRAINING"}`；不占业务在途许可 |
| `GET /_manage/health`（Gateway / Nameserver） | 管理 token | 组件管理面健康探活：返 `{"status":"UP","component":"..."}`（鉴权规则与其它 `/_manage/**` 相同） |

生产样例见 [`deploy/production/`](../deploy/production/)。

## Admin 启动配置

Agent 外部遥测使用 `rover.agent.telemetry.sources`（默认空）与 `rover.agent.telemetry.limits`，重启生效。范围、读取预算和标签要求见 [S2-05 接入说明](agent-telemetry-connectors.zh-CN.md)，可用配置见 [追加配置示例](../deploy/production/agent-telemetry.example.yml)。它与 Admin 指标导出的 Prometheus 开关是两条独立链路。

模型任务隔离使用 `rover.agent.llm.isolation.failure-threshold`（`3`）、`cooldown-seconds`（`30`）、`max-concurrent`（`4`），重启生效；按端点与凭证分组，半开仅允许一个探测，不排队等待并发槽。冷却与调用超时是不同参数。配置与预算账本语义见 [S2-06 说明](agent-model-resilience.zh-CN.md)。

| 配置 | 默认值 | 说明 | 生效方式 |
| --- | --- | --- | --- |
| `server.port` | `9090` | Admin HTTP 端口 | 重启 |
| `rover.admin.gateway-url` | `http://127.0.0.1:80` | Gateway 管理口基地址 | 重启 |
| `rover.admin.nameserver-manage-url` | `http://127.0.0.1:8889` | Nameserver 管理口基地址 | 重启 |
| `rover.admin.admin-token` | 空 | Admin 调用下游时发送的 `X-Rover-Admin-Token`；与登录鉴权无关 | 重启 |
| `rover.admin.bootstrap-password` | 空 | 首次建库写入默认 `admin` 账号时的初始口令（环境变量 `ROVER_ADMIN_BOOTSTRAP_PASSWORD`）。留空在非生产模式写入默认 `admin/admin` 并在控制台展示提醒横幅；`rover.agent.production-mode=true` 时禁止默认口令，首次建库必须显式设置。已有账号记录不会被覆盖；登录后可通过控制台或 `POST /api/auth/password` 自助改密 | 首次建库 |
| `rover.admin.storage.type` | `sqlite` | 持久化存储引擎：`sqlite`（默认内置单文件 WAL，零配置开箱即用）、`mysql`、`postgresql`（别名 `pg`）、`h2`（历史兼容）；环境变量 `ROVER_ADMIN_STORAGE_TYPE` | 重启 |
| `rover.admin.storage.path` | 空（沿用 `log-store-path`） | 嵌入式库（`sqlite` / `h2`）文件路径；留空沿用 `rover.admin.log-store-path`（SQLite 自动补 `.db` 后缀，默认 `./rover-logs/rover.db`）；环境变量 `ROVER_ADMIN_STORAGE_PATH` | 重启 |
| `rover.admin.storage.url` | 空 | 外置集中式数据库（`mysql` / `postgresql`）完整 JDBC URL，支撑多节点共享同一库；环境变量 `ROVER_ADMIN_STORAGE_URL` | 重启 |
| `rover.admin.storage.username` | 空 | 外置数据库用户名（H2 留空默认 `sa`）；环境变量 `ROVER_ADMIN_STORAGE_USERNAME` | 重启 |
| `rover.admin.storage.password` | 空 | 外置数据库密码；环境变量 `ROVER_ADMIN_STORAGE_PASSWORD` | 重启 |
| `rover.admin.storage.max-pool-size` | `0`（自动） | 连接池大小；`<=0` 按类型取默认（嵌入式 `4`，外置 MySQL/PostgreSQL `10`）；环境变量 `ROVER_ADMIN_STORAGE_MAX_POOL_SIZE` | 重启 |
| `rover.admin.log-store-path` | `./rover-logs/rover` | 兼容旧版配置：当 `storage.path` 与 `storage.url` 均为空时作为嵌入式库路径（默认 SQLite 实际文件 `./rover-logs/rover.db`；切 `h2` 时为 `<路径>.mv.db`），目录缺失自动创建；环境变量 `ROVER_ADMIN_LOG_STORE_PATH`。同一份库承载运行证据（`records`）、控制台账号（`admin_user`）、Agent 会话与调查聚合、安全恢复点（`agent_checkpoint`）与资源笔记（`resource_note`） | 重启 |
| `rover.admin.log-retention-days` | `30` | 诊断证据类保留天数（配置变更 / 回滚 / 错误 / 实例健康翻转），超期清理 | 重启 |
| `rover.admin.log-telemetry-retention-days` | `3` | 遥测类保留天数（指标采样 / 慢与 5xx 链路）：量大，短保留防膨胀 | 重启 |
| `rover.admin.log-collect-interval-seconds` | `30` | 遥测采集间隔（秒）：周期拉取 Gateway / Nameserver 的状态、指标、实例与链路写进存储（下限 5，首轮延迟一个周期） | 重启 |
| `rover.admin.log-queue-capacity` | `8192` | 普通（遥测）队列容量：best-effort，满了直接丢弃，绝不让业务请求等待 | 重启 |
| `rover.admin.log-critical-capacity` | `16384` | 高优（诊断证据）队列容量：满了短暂等待，尽量不丢 | 重启 |
| `rover.admin.model.config-file` | 空 = 工作目录下 `config/admin-model.properties` | 模型配置文件路径（UTF-8 properties，含 `api-key-enc` 密文）；文件缺失时启动自动创建空配置，整个 `config/` 已在 `.gitignore` 中；环境变量 `ROVER_ADMIN_MODEL_CONFIG_FILE` | 重启 |
| `rover.admin.model.master-key` | 空 | base64 解出 32 字节则直接用作 AES 密钥，否则按口令 PBKDF2-HMAC-SHA256（65536 轮）派生；环境变量 `ROVER_ADMIN_MASTER_KEY` | 重启 |
| `rover.admin.model.master-key-file` | 空 = 配置文件同级 `master.key` | 主密钥文件；首次加密时自动生成 32 字节随机主密钥并落盘；环境变量 `ROVER_ADMIN_MASTER_KEY_FILE` | 重启 |
| `server.servlet.session.timeout` | `30m` | 控制台会话超时 | 重启 |
| `server.servlet.session.cookie.name` | `ROVERADMIN_SESSION` | 会话 Cookie 名 | 重启 |
| `server.servlet.session.cookie.http-only` | `true` | 会话 Cookie 仅 HTTP 可用 | 重启 |
| `server.servlet.session.cookie.same-site` | `strict` | 会话 Cookie 的 SameSite 策略 | 重启 |
| `management.server.address` | `127.0.0.1` | Actuator 独立管理口监听地址（环境变量 `ROVER_ADMIN_MANAGEMENT_ADDRESS`），避免 `/actuator/**` 暴露在 9090 对外端口 | 重启 |
| `management.server.port` | `9091` | Actuator 独立管理口端口（环境变量 `ROVER_ADMIN_MANAGEMENT_PORT`） | 重启 |
| `rover.cluster.lease.enabled` | `true` | 开启基于数据库的 Admin HA 分布式主租约（`JdbcDistributedLeaseManager`，表 `rover_cluster_leases`）；数据库不可用或关闭时自动退回单机模式 | 重启 |
| `rover.cluster.lease.node-id` | 空（自动 `<hostname>-<uuid>`） | 当前 Admin 节点唯一标识，写入 `rover_cluster_leases` 并通过 `GET /api/cluster/lease` 返回 | 重启 |
| `rover.cluster.lease.name` | `rover-admin-leader` | 分布式主租约名称 | 重启 |
| `rover.cluster.lease.ttl-seconds` | `15` | 租约 TTL（秒）；主节点宕机超时后备节点自动抢主并递增防脑裂 `fencingToken` | 重启 |
| `rover.cluster.lease.renew-interval-seconds` | `5` | 主节点心跳续租间隔（秒，必须小于 `ttl-seconds`） | 重启 |

`rover.admin.admin-token` 只在 Admin 调用 Gateway/Nameserver 时作为 `X-Rover-Admin-Token` 发送，与登录鉴权无关。

控制台页面与全部 `/api/*` 必须先登录：未登录时页面 302 跳 `/login.html`，`/api/*` 回 `401`。账号存储在数据库 `admin_user` 表中，首次建库若未设置 `ROVER_ADMIN_BOOTSTRAP_PASSWORD` 则默认写入 `admin` / `admin`（生产模式禁止默认口令）。登录接口内置按「来源 IP + 账号」的防爆破限流（默认 5 分钟内失败 10 次触发锁定），改密可通过控制台弹窗或 `POST /api/auth/password` 完成并自动轮换会话。会话 Cookie 为 `ROVERADMIN_SESSION`（HttpOnly、SameSite=Strict），超时取 `server.servlet.session.timeout`。

### 主密钥隔离与启动告警

`api-key-enc` 的密文强度取决于主密钥是否与配置分开保存：默认 `master.key` 与 `admin-model.properties` 同目录，拷走目录就能连密文一起解密，等同于未加密。此时启动打一条 `[SECURITY WARNING]`（不阻断启动，也不取消自动生成机制）。生产环境二选一即可：设置环境变量 `ROVER_ADMIN_MASTER_KEY`（或 `rover.admin.model.master-key`），或用 `rover.admin.model.master-key-file` 把主密钥指到独立目录/独立挂载卷。密钥、明文口令与密文都不会进日志或响应。

### 持久化存储与记录库（`rover.admin.storage.*` & `rover.admin.log-*`）

Admin 的运行证据、遥测采样、控制台账号、安全策略与 Agent 会话/任务/检查点共用同一套存储引擎：

- **默认 SQLite WAL（`storage.type=sqlite`）**：自动在 `./rover-logs/rover.db` 建库（启用 `journal_mode=WAL`、`synchronous=FULL`、`busy_timeout=5000`），零外部依赖，适合单节点 Admin 开箱即用；它是本机数据（`rover-logs/` 已在 `.gitignore` 中），备份前建议先停进程或使用 SQLite 在线备份。
- **集中式 MySQL / PostgreSQL（`storage.type=mysql|postgresql`）**：填写 `url`、`username`、`password` 后自动通过 HikariCP 连接并初始化表结构，适合多节点 Admin 共享同一状态与审计库。
- **历史兼容 H2（`storage.type=h2`）**：继续支持旧 `<path>.mv.db` 文件读取与过渡。

写入采用异步双队列（诊断证据优先、遥测 best-effort），清理任务每 60 分钟按保留期各清一类。写入内容与 Agent 读取方式见 [Rover Ops Agent §6.3](./ops-agent.zh-CN.md#63-运行证据落库与遥测采集)。

## Agent Workbench 配置

| 配置 | 默认值 | 说明 | 生效方式 |
| --- | --- | --- | --- |
| `rover.agent.production-mode` | `false` | 生产模式开关（环境变量 `ROVER_AGENT_PRODUCTION_MODE`）；开启后禁止默认 `admin/admin` 口令、强制严格审批与生产安全约束 | 重启 |
| `rover.agent.start-writes-stopped` | `false` | 启动时是否默认冻结所有写动作（环境变量 `ROVER_AGENT_START_WRITES_STOPPED`） | 重启 |
| `rover.agent.limits.task-timeout-seconds` | `300` | 单个调查/对话任务总超时（秒）；从 Worker 开始执行计时，持续输出不会延长时限 | 重启 |
| `rover.agent.limits.max-model-calls` | `20` | 单任务模型调用总预算（目标解析、重试、规划与工具循环共享） | 重启 |
| `rover.agent.limits.max-output-tokens` | `4096` | 单次模型输出 token 上限 | 重启 |
| `rover.agent.limits.max-total-tokens` | `100000` | 单任务累计 token 预算（含输入、输出与思考；服务商未返回 usage 时本地估算） | 重启 |
| `rover.agent.limits.max-repeated-tool-results` | `3` | 连续重复工具结果截断阈值，防止模型陷入循环调用 | 重启 |
| `rover.agent.execution.worker-threads` | `2` | 调查工作线程数（1~32）；模型与只读端口的阻塞调用只占这些线程，不阻塞 Servlet 请求线程 | 重启 |
| `rover.agent.execution.queue-capacity` | `16` | 执行队列容量（1~1000）；队列满时提交回 `429`，不使用无界队列 | 重启 |
| `rover.agent.execution.task-capacity` | `200` | 任务登记容量（1~10000）；已结束的任务可被保留策略淘汰，执行中的任务不会被丢 | 重启 |
| `rover.agent.context.recent-message-limit` | `8` | 追问时带上的最近消息条数（环境变量 `ROVER_AGENT_CONTEXT_MESSAGE_LIMIT`） | 重启 |
| `rover.agent.alerts.owner-user-id` | 空 | 新告警的处理账号；空时归属认证调用者。环境变量 `ROVER_AGENT_ALERT_OWNER`，仅影响新会话 | 重启 |
| `rover.agent.planning.max-rounds` | `3` | 单次动态调查最多规划轮数（>0）；触顶后停止采集并如实记录判断边界 | 重启 |
| `rover.agent.planning.max-tool-calls` | `10` | 单次调查最多只读能力调用次数（>0）；触顶后不再发起任何调用，未执行的步骤如实上报 | 重启 |
| `rover.agent.planning.max-plan-steps` | `6` | 单轮计划最多步骤数（>0）；超出部分由计划校验截断，未登记的写能力一律被丢弃 | 重启 |
| `rover.agent.llm.target-timeout-seconds` | `10` | 轻量目标识别/规划超时上限（秒，兼容旧键 `rover.agent.llm.quick-timeout-seconds`，环境变量 `ROVER_AGENT_TARGET_TIMEOUT_SECONDS`） | 重启 |
| `rover.agent.llm.report-timeout-seconds` | `30` | 报告生成超时上限（秒，环境变量 `ROVER_AGENT_REPORT_TIMEOUT_SECONDS`） | 重启 |
| `rover.agent.metrics.enabled` | `true` | Agent 运行指标总开关；`false` 为应急降级，不注册任何 Meter，业务逻辑不变 | 重启 |
| `management.metrics.export.prometheus.enabled` | `false` | 指标对外出口开关：置 `true` 后注册表切换为 `PrometheusMeterRegistry`，由 `/actuator/prometheus` 供抓取；指标名与标签口径不变（`rover.agent.*`）。需同步在 `management.endpoints.web.exposure.include` 中加入 `prometheus` | 重启 |
| `management.endpoints.web.exposure.include` | `health,info` | Actuator 暴露的端点；加入 `prometheus` 即可抓取指标 | 重启 |
| `spring.ai.tools.limits.max-total-tool-calls` | `30` | 对话主路径单次任务的工具调用总预算，需与 `OpsTools.MAX_CALLS` 对齐 | 重启 |
| `spring.ai.tools.limits.max-calls-per-tool-default` | `10` | 该预算内单个工具的调用上限 | 重启 |
| `spring.ai.openai.fast-base-url` / `fast-model` / `fast-api-key` | 空 | 可选的小模型，承接目标解析 / 调查规划这类廉价结构化调用；未配置时回落主模型并关闭 thinking | 重启 |

三个执行参数与三个规划限制越界时启动直接失败，让配置错误在启动期暴露，而不是运行期表现为「任务莫名被拒」或「调查提前收尾」。

指标口径（前缀 `rover.agent.`，写在宿主进程的同一个 `MeterRegistry` 上）：`task.submitted` / `task.completed` / `task.failed` / `task.rejected` 为计数，`task.active` / `task.queue.size` / `sse.connections` 为当前值；`task.duration`（标签 `status`）、`model.duration`（标签 `model`、`scene`）、`model.calls`（标签 `model`、`scene`、`outcome`）与 `model.tokens`（标签 `model`、`scene`、`kind`，取值 `prompt` / `completion`；拿不到用量就不上报、不记 0）分别记录耗时、调用次数与 token 用量。原 `model.error` 已移除，现由 `model.calls` 的 `outcome` 标签（`ok` / `not_configured` / `unavailable` / `timeout` / `error` / `empty` / `rejected`）区分失败原因。标签只允许 `status`、`reason`、`model`、`scene`、`outcome`、`kind` 六种有限取值，不引入标签基数风险。

## Gateway 启动配置

### 核心监听、线程与连接控制

| 配置 | 默认值 | 说明 | 生效方式 |
| --- | --- | --- | --- |
| `rover.gateway.port` | `80` | 业务监听端口（开启 TLS 后同端口提供 HTTPS/WSS/h2，明文模式自动探测 HTTP/1.1 与 `h2c`） | 重启 |
| `rover.gateway.adminEnabled` | `true` | 是否启用 `/_manage/**`、路由事务库与运行时配置 overlay | 重启 |
| `rover.gateway.adminToken` | 空 | `/_manage/**` 管理口 token；空=不鉴权（启动 WARN）。正式机建议非空，或设 `ROVER_STRICT_SECURITY=true` | 重启 |
| `rover.gateway.server.bindHost` | `0.0.0.0` | 业务监听地址 | 重启 |
| `rover.gateway.server.workerThreads` | `0`（自动收敛 `[2, 16]`） | Netty Worker EventLoop 线程数。`0` 表示按 `min(max(2, CPU), 16)` 自动收敛（避免高核数宿主机过度抢占），允许范围 `0~256` | 重启；也可用 `-Drover.gateway.workerThreads` |
| `rover.gateway.server.reusePort` | `false` | 是否启用内核 `SO_REUSEPORT`（Linux Epoll / macOS KQueue 原生传输生效） | 重启；也可用 `-Drover.gateway.server.reusePort` |
| `rover.gateway.server.tcpFastOpen` | `0`（关闭） | `TCP_FASTOPEN` 监听队列长度；正数（如 `256`）在支持的原生 Epoll/KQueue 传输下启用 | 重启；也可用 `-Drover.gateway.server.tcpFastOpen` |
| `rover.gateway.server.dispatchOnEventLoop` | `false` | 业务 Handler 是否留在 EventLoop 直接执行（EventLoop Execution）。默认 `false` 走业务线程池，与收发包解耦；确认全路径无阻塞插件且未启用外部阻塞逻辑时可改 `true` 以减少一次线程切换 | 重启；也可用 `-Drover.gateway.dispatchOnEventLoop` |
| `rover.gateway.server.ioTransport` | `auto` | 入站 EventLoop 与出站 Channel 使用同一套 I/O 传输层。`auto`：Linux 自动选 Epoll（Docker Linux 容器默认激活），macOS 自动选 KQueue，原生库不可用时退 NIO。也可固定为 `nio` / `epoll` / `kqueue` | 重启；也可用 `-Drover.gateway.ioTransport` |
| `rover.gateway.server.maxContentLengthBytes` | `1048576` | 请求体上限（入站管道流式计数，超限回 413 并关闭连接、立即拆掉上游），不经过 `HttpObjectAggregator` | 重启 |
| `rover.gateway.server.maxInflight` | `max(64, CPU×8)` | 整机在途闸门。不写或 `0` 用默认。超限回 503，原因头 `INFLIGHT_LIMIT` | 重启；也可用 `-Drover.gateway.maxInflight`。YAML 正数优先 |
| `rover.gateway.server.idleTimeoutSeconds` | `60` | 入站 Keep-Alive 读空闲超时（秒）。仅在空闲且无在途请求时关闭，不回 408 | 重启；也可用 `-Drover.gateway.server.idleTimeoutSeconds` |
| `rover.gateway.server.requestIdleTimeoutSeconds` | `30` | 请求未收齐时的半包读空闲超时（秒），每个 chunk 重置计时；收齐后改由 `proxy.requestTimeoutMillis` 控制 | 重启；也可用 `-Drover.gateway.server.requestIdleTimeoutSeconds` |
| `rover.gateway.server.maxWebSocketConnections` | `max(64, CPU×8)` | 单台 Gateway 允许的最大活跃 WebSocket 会话数；超限返回 `503` | 重启；也可用 `-Drover.gateway.server.maxWebSocketConnections` |
| `rover.gateway.server.maxSseConnections` | `max(1024, CPU×128)` | 单台 Gateway 允许的最大活跃 SSE 流数，与 `maxInflight` 分开计数；超限返回 `503` + `Retry-After` | 重启；也可用 `-Drover.gateway.server.maxSseConnections` |
| `rover.gateway.server.maxStreamsPerIp` | `256` | 每个客户端 IP 的 SSE + WebSocket 并发上限；超限返回 `429` + 带抖动 `Retry-After` | 重启；也可用 `-Drover.gateway.server.maxStreamsPerIp` |
| `rover.gateway.server.streamConnectRatePerSecond` | `0`（不限） | SSE / WebSocket 建连速率上限（全局令牌桶，每秒）；超限在触达上游前即回 `429` | 重启；也可用 `-Drover.gateway.server.streamConnectRatePerSecond` |
| `rover.gateway.server.streamConnectBurst` | 速率的 2 倍 | 建连令牌桶突发容量 | 重启；也可用 `-Drover.gateway.server.streamConnectBurst` |
| `rover.gateway.server.trustedProxies` | 空 | 可信代理 IP / CIDR 列表。仅当直连对端在列表内时才采信 `X-Forwarded-For`；默认空只认直连地址 | 重启；也可用 `-Drover.gateway.server.trustedProxies=10.0.0.0/8,192.168.1.5` |

### 出站代理与连接池（`rover.gateway.proxy.*`）

| 配置 | 默认值 | 说明 | 生效方式 |
| --- | --- | --- | --- |
| `rover.gateway.proxy.outbound` | `netty` | 出站引擎。默认 `netty` 原生支持 `http://`、`https://`、`ws://`、`wss://`、`h2://`、`h2c://`、`grpc://`、`grpcs://`（含出站 TLS/SNI 校验与单线程无锁连接池）。`jdk` 为第一版 JDK `HttpClient`（仅 HTTP/1.1 `http://`/`https://`，不支持 HTTP/2 与 gRPC），仅用于历史回滚对照 | 重启；也可用 `-Drover.gateway.proxy.outbound` |
| `rover.gateway.proxy.connectTimeoutMillis` | `3000` | 上游连接超时（毫秒） | 重启 |
| `rover.gateway.proxy.requestTimeoutMillis` | `30000` | 上游请求超时启动默认值（毫秒）；运行时可热更新 `gateway.request.timeoutMillis`，单条路由也可用 `requestTimeoutMillis` 覆盖 | 重启 |
| `rover.gateway.proxy.maxConnectionsPerEventLoop` | `64` | 每条 EventLoop、每个后端 `host:port` 各一个连接池的容量上限；整机到单后端最大连接数约为 `该值 × 实际 workerThreads`（默认自动收敛在 `[2, 16]`） | 重启；也可用 `-Drover.gateway.proxy.maxConnectionsPerEventLoop` |
| `rover.gateway.proxy.maxPendingAcquires` | `256` | 单个连接池满时最多排队等待连接的请求数 | 重启；也可用 `-Drover.gateway.proxy.maxPendingAcquires` |
| `rover.gateway.proxy.idleTimeoutSeconds` | `60` | 出站连接池闲连接读空闲超时（秒） | 重启；也可用 `-Drover.gateway.proxy.idleTimeoutSeconds` |
| `rover.gateway.proxy.streamIdleTimeoutSeconds` | `60` | SSE/WS 无数据读空闲超时（秒）；单条路由可用 `streamIdleTimeoutSeconds` 覆盖（`0` 表示不限制） | 重启；也可用 `-Drover.gateway.proxy.streamIdleTimeoutSeconds` |
| `rover.gateway.proxy.streamRetryAfterSeconds` | `5` | 长连接被拒时 `Retry-After` 基准秒数，实际值在 `[基准, 2×基准]` 随机 | 重启；也可用 `-Drover.gateway.proxy.streamRetryAfterSeconds` |
| `rover.gateway.proxy.webSocketMaxFramePayloadBytes` | `1048576` | WebSocket 单帧载荷上限（字节），超限以 `1009` 关闭 | 重启；也可用 `-Drover.gateway.proxy.webSocketMaxFramePayloadBytes` |
| `rover.gateway.proxy.streamDrainJitterMillis` | `1000` | 排空长连接时各连接随机错开的最大延迟（毫秒）；`0` 立即排空 | 仅系统属性 `-Drover.gateway.proxy.streamDrainJitterMillis` |
| `rover.gateway.proxy.streamReconcileIntervalMillis` | `15000` | 长连接与服务发现周期对账间隔（毫秒）；`0` 关闭 | 仅系统属性 `-Drover.gateway.proxy.streamReconcileIntervalMillis` |

### 持久化状态存储（`rover.gateway.storage.*`）

用于持久化路由变更回执（`RouteOperationStore`）、实例隔离记录与配置动作。默认零配置使用内置 SQLite 单文件（位于 `config/routes.overlay.json` 同目录的 `config/routes.overlay.json.state.db`），多节点共享状态时可无缝切换为 MySQL 或 PostgreSQL。

| 配置 | 默认值 | 说明 | 生效方式 |
| --- | --- | --- | --- |
| `rover.gateway.storage.type` | `sqlite` | 存储类型：`sqlite`（默认内置单文件）、`mysql`、`postgresql`（别名 `pg`）、`h2`（历史兼容） | 重启 |
| `rover.gateway.storage.path` | 空（默认 `config/routes.overlay.json.state.db`） | 嵌入式库（`sqlite` / `h2`）基础文件路径；留空自动落到 `config/routes.overlay.json` 同目录（SQLite 自动补 `.db`） | 重启 |
| `rover.gateway.storage.url` | 空 | 外置数据库（`mysql` / `postgresql`）完整 JDBC URL | 重启 |
| `rover.gateway.storage.username` | 空 | 外置数据库用户名 | 重启 |
| `rover.gateway.storage.password` | 空 | 外置数据库密码 | 重启 |
| `rover.gateway.storage.maxPoolSize` | `0`（自动） | 连接池大小；`<=0` 按数据库类型取默认（嵌入式 `4`，外置 MySQL/PostgreSQL `10`） | 重启 |

### 原生 BoringSSL TLS / SNI / ALPN HTTP/2 与入站/出站 mTLS（`rover.gateway.tls.*`）

Gateway 默认内置原生 BoringSSL（`io.netty:netty-tcnative-boringssl-static:2.0.69.Final`，自动激活为 `sslProvider=OPENSSL`，不可用时自动回退 JDK TLS），原生支持入站 TLS 1.3/1.2 终止、多域名精确/通配 SNI、ALPN `h2` / `http/1.1` 协商、入站/出站 mTLS 与防伪造验真证书头透传、`SniCertRegistry` / `GatewayHttpServer.reloadTls(...)` 原子证书热重载，以及出站 `https://` / `wss://` / `h2://` / `grpcs://` 的 SNI 与 RFC 2818 主机名校验。

| 配置 | 默认值 | 说明 | 生效方式 |
| --- | --- | --- | --- |
| `rover.gateway.tls.enabled` | `false` | 是否启用入站 TLS 终止；开启后必须配置 `certPath` 与 `keyPath` | 重启 |
| `rover.gateway.tls.certPath` | 空 | 默认服务端 PEM 证书链路径 | 重启（运行期可通过 `reloadTls` 原子重载） |
| `rover.gateway.tls.keyPath` | 空 | 默认服务端 PEM 私钥路径（PKCS#8） | 重启（同上） |
| `rover.gateway.tls.keyPassword` | 空 | 加密私钥口令；未加密留空 | 重启 |
| `rover.gateway.tls.http2Enabled` | `true` | 启用入站 TLS 时是否通过 ALPN 协商 `h2`（与 `http/1.1` 共存） | 重启 |
| `rover.gateway.tls.protocols` | `["TLSv1.3", "TLSv1.2"]` | 允许的 TLS 协议版本列表 | 重启 |
| `rover.gateway.tls.clientAuth` | `NONE` | 入站 mTLS 客户端证书认证模式：`NONE`（默认）、`OPTIONAL` 或 `REQUIRE`（大小写不敏感） | 重启 |
| `rover.gateway.tls.trustCertPath` | 空（系统 CA） | 入站 mTLS 校验客户端证书所用的 CA PEM 证书路径；留空使用 JVM 默认信任库 | 重启 |
| `rover.gateway.tls.forwardClientCertHeaders` | 自动（`clientAuth != NONE` 时默认 `true`） | 剥离客户端伪造的 `X-Client-Cert-*` 请求头，并向后端透传经 mTLS 验真的证书身份头（如 `X-Client-Cert-CN`、64 位 SHA-256 `X-Client-Cert-Fingerprint`） | 重启 |
| `rover.gateway.tls.sniCerts.<hostname>.certPath` | 空 | 多域名 SNI 证书路径；`<hostname>` 支持精确域名与通配符（如 `*.example.com`） | 重启（支持 `SniCertRegistry` 原子重载） |
| `rover.gateway.tls.sniCerts.<hostname>.keyPath` | 空 | 对应 SNI 域名私钥路径 | 重启 |
| `rover.gateway.tls.sniCerts.<hostname>.keyPassword` | 空 | 对应 SNI 私钥口令（可选） | 重启 |
| `rover.gateway.tls.outboundTrustCertPath` | 空（系统 CA） | 出站 `https://`/`wss://`/`h2://`/`grpcs://` 自定义受信任 CA PEM 证书路径；留空使用 JVM 默认信任库 | 重启；也可用 `-Drover.gateway.tls.outboundTrustCertPath` |
| `rover.gateway.tls.outboundCertPath` | 空 | 出站 mTLS 向后端出示的客户端证书 PEM 路径（须与 `outboundKeyPath` 成对配置） | 重启；也可用 `-Drover.gateway.tls.outboundCertPath` |
| `rover.gateway.tls.outboundKeyPath` | 空 | 出站 mTLS 向后端出示的客户端私钥 PEM 路径（须与 `outboundCertPath` 成对配置） | 重启；也可用 `-Drover.gateway.tls.outboundKeyPath` |
| `rover.gateway.tls.outboundKeyPassword` | 空 | 出站 mTLS 客户端私钥口令（可选） | 重启；也可用 `-Drover.gateway.tls.outboundKeyPassword` |
| `rover.gateway.tls.outboundInsecureSkipVerify` | `false` | 出站 TLS 是否跳过证书与主机名校验（**仅限本地自签测试**，生产严禁开启） | 重启；也可用 `-Drover.gateway.tls.outboundInsecureSkipVerify` |

### 全局异步结构化访问日志（`rover.gateway.accessLog.*`）

无锁有界异步 JSON 访问日志引擎（`GlobalAccessLogSettings` / `AsyncAccessLogWriter`），支持 `stdout`、滚动 JSONL `file` 与 `http`（NDJSON / OTLP Logs）输出目标，默认对 `authorization`、`cookie`、`x-api-key` 脱敏为 `[REDACTED]`。所有字段均支持 `-Drover.gateway.accessLog.<字段名>` 覆盖。

| 配置 | 默认值 | 说明 | 生效方式 |
| --- | --- | --- | --- |
| `rover.gateway.accessLog.enabled` | `false` | 全局异步结构化访问日志总开关 | 重启；或 `-Drover.gateway.accessLog.enabled` |
| `rover.gateway.accessLog.sink` | `stdout` | 输出目标：`stdout`、`file` 或 `http` | 重启 / `-D` |
| `rover.gateway.accessLog.filePath` | 空 | 滚动 JSONL 日志文件路径（`sink=file` 时必填） | 重启 / `-D` |
| `rover.gateway.accessLog.maxFileSizeMb` | `100` | 单文件滚动阈值（MiB，`1..10240`） | 重启 / `-D` |
| `rover.gateway.accessLog.maxBackups` | `5` | 历史滚动备份保留份数（`0..100`） | 重启 / `-D` |
| `rover.gateway.accessLog.httpEndpoint` | 空 | HTTP 日志接收端点（`sink=http` 时必填；路径以 `/v1/logs` 结尾自动使用 OTLP 格式） | 重启 / `-D` |
| `rover.gateway.accessLog.alwaysLogErrors` | `true` | `>= 400` 响应不受 `sampleRate` 影响，始终记录 | 重启 / `-D` |
| `rover.gateway.accessLog.slowThresholdMs` | `1000` | 耗时超过该阈值（毫秒）的慢请求始终记录 | 重启 / `-D` |
| `rover.gateway.accessLog.sampleRate` | `1.0` | 正常请求的基础采样率（`0.0..1.0`） | 重启 / `-D` |
| `rover.gateway.accessLog.maxQueueSize` | `16384` | 异步有界队列容量（`2..1048576`） | 重启 / `-D` |
| `rover.gateway.accessLog.batchSize` | `256` | 单次批量刷盘条数（`1..65536`） | 重启 / `-D` |
| `rover.gateway.accessLog.flushIntervalMs` | `200` | 定时刷盘间隔（毫秒，`1..60000`） | 重启 / `-D` |
| `rover.gateway.accessLog.includeHeaders` | `[]` | 允许记录进 JSON 的请求头白名单 | 重启 / `-D`（逗号分隔） |
| `rover.gateway.accessLog.redactHeaders` | `[]` | 额外脱敏为 `[REDACTED]` 的请求头（与默认 `authorization`/`cookie`/`x-api-key` 合并） | 重启 / `-D`（逗号分隔） |

### 多节点实时配置同步总线（`rover.gateway.sync.*`）

在多副本 Gateway 共享外部数据库部署时实时广播路由/插件版本变更（`GlobalSyncSettings` / `ConfigSyncBus`）。Redis Pub/Sub 底层使用共享 Lettuce 客户端（`io.lettuce:lettuce-core:6.3.2.RELEASE`）；PostgreSQL 使用原生 `LISTEN/NOTIFY`。所有字段均支持 `-Drover.gateway.sync.<字段名>` 覆盖。

| 配置 | 默认值 | 说明 | 生效方式 |
| --- | --- | --- | --- |
| `rover.gateway.sync.enabled` | `false` | 开启多节点实时配置同步总线 | 重启；或 `-Drover.gateway.sync.enabled` |
| `rover.gateway.sync.type` | 空 | 同步模式：`redis`、`postgresql`（别名 `postgres`）或 `polling`（`enabled=true` 时必填） | 重启 / `-D` |
| `rover.gateway.sync.nodeId` | 空（自动） | 当前节点标识（用于过滤自身发出的同步事件） | 重启 / `-D` |
| `rover.gateway.sync.channel` | `rover:config:sync`（Redis）/ `rover_config_sync`（PG） | Pub/Sub 或 `LISTEN/NOTIFY` 频道名 | 重启 / `-D` |
| `rover.gateway.sync.redisHost` | `127.0.0.1` | `type=redis` 时的 Redis 主机 | 重启 / `-D` |
| `rover.gateway.sync.redisPort` | `6379` | `type=redis` 时的 Redis 端口 | 重启 / `-D` |
| `rover.gateway.sync.redisPassword` | 空 | `type=redis` 时的 Redis 密码 | 重启 / `-D` |
| `rover.gateway.sync.redisDatabase` | `0` | `type=redis` 时的 Redis 数据库索引 | 重启 / `-D` |
| `rover.gateway.sync.pgUrl` | 空（自动回退 PG `storage`） | `type=postgresql` 时的 JDBC URL；留空时自动复用已配置的 PostgreSQL `rover.gateway.storage.*` | 重启 / `-D` |
| `rover.gateway.sync.pgUsername` | 空 | 显式指定 `pgUrl` 时的 PostgreSQL 用户名 | 重启 / `-D` |
| `rover.gateway.sync.pgPassword` | 空 | 显式指定 `pgUrl` 时的 PostgreSQL 密码 | 重启 / `-D` |
| `rover.gateway.sync.pollIntervalMs` | `2000`（`polling`）/ `500`（`postgresql`） | 轮询间隔（`type=polling`）或 PG 通知轮询超时（`type=postgresql`），单位毫秒 | 重启 / `-D` |

### Kubernetes Ingress / Gateway API HTTPRoute 同步（`K8sSyncSettings` 与 Helm `gateway.k8sSync.*`）

`rover-gateway-core` 内置零三方 SDK 依赖的 K8s Watch 同步适配器（`K8sGatewaySyncAdapter` + `K8sRouteTranslator` + `K8sSyncSettings`），支持自动读取 Pod In-Cluster ServiceAccount Token/CA、全量 List + `resourceVersion` Watch + `410 Gone` 自动全量重同步，并将 `networking.k8s.io/v1 Ingress` 与 `gateway.networking.k8s.io/v1 HTTPRoute` 原子翻译为 `RouteConfig` 快照。Helm 部署入口在 [`deploy/helm/rover-suite/values.yaml`](../deploy/helm/rover-suite/values.yaml) 的 `gateway.k8sSync.*`（启用后同步创建只读 `ClusterRole`/`ClusterRoleBinding`）。

| 字段（`K8sSyncSettings` / Helm `gateway.k8sSync.*`） | 默认值 | 说明 |
| --- | --- | --- |
| `apiServerUrl` | In-Cluster `KUBERNETES_SERVICE_HOST`/`PORT` | 可选显式指定 Kubernetes API Server 地址 |
| `bearerToken` / `tokenFilePath` | `/var/run/secrets/kubernetes.io/serviceaccount/token` | ServiceAccount Token 或挂载文件路径 |
| `caCertFilePath` / `insecureSkipTlsVerify` | `/var/run/secrets/kubernetes.io/serviceaccount/ca.crt` / `false` | 集群 CA 证书路径与 TLS 校验开关 |
| `namespace` | `*`（全集群所有命名空间） | 目标命名空间过滤（`*` 或留空监听所有命名空间） |
| `ingressClassName` | `rover` | 仅翻译匹配该 `ingressClassName` 的 `Ingress` 资源 |
| `gatewayName` | 空（全部） | 仅翻译 `parentRefs.name` 匹配该名称的 `HTTPRoute` 资源 |
| `clusterDomain` | `cluster.local` | 解析集群内 Service FQDN 使用的 DNS 后缀 |
| `watchIngress` / `watchHttpRoute` | `true` / `true` | 是否分别监听 `Ingress` / `HTTPRoute`（至少启用一项） |
| `connectTimeoutMillis` / `requestTimeoutMillis` / `watchTimeoutSeconds` | `5000` / `15000` / `300` | API 连接、请求与 Watch 长连超时参数 |
| `initialBackoffMillis` / `maxBackoffMillis` / `validateRoutes` | `500` / `30000` / `true` | Watch 断连指数退避及发布前路由校验开关 |

### 主动上游健康检查（`rover.gateway.healthCheck.*`）

默认关闭（零后台线程、零热路径开销）；开启后按设定周期主动探测静态与动态上游实例，自动摘除不健康节点并在恢复后重新纳入选点。

| 配置 | 默认值 | 说明 | 生效方式 |
| --- | --- | --- | --- |
| `rover.gateway.healthCheck.enabled` | `false` | 主动健康检查总开关 | 重启 |
| `rover.gateway.healthCheck.type` | `tcp` | 探活方式：`tcp` 或 `http` | 重启 |
| `rover.gateway.healthCheck.httpPath` | `/health` | `type=http` 时的探测路径（自动补齐前导 `/`） | 重启 |
| `rover.gateway.healthCheck.intervalMillis` | `5000` | 探测间隔（毫秒，下限 `100`） | 重启 |
| `rover.gateway.healthCheck.timeoutMillis` | `1500` | 单次探测超时（毫秒，下限 `50`） | 重启 |
| `rover.gateway.healthCheck.unhealthyThreshold` | `3` | 连续失败多少次标记为不健康并摘除 | 重启 |
| `rover.gateway.healthCheck.healthyThreshold` | `2` | 连续成功多少次恢复为健康并重新接流 | 重启 |
| `rover.gateway.healthCheck.expectedStatuses` | `200..299` | `type=http` 时视为健康的 HTTP 状态码集合；留空默认整个 2xx 区间 | 重启 |

### 指标、W3C 链路追踪与 OTLP 导出（`metrics` / `trace` / `otlp`）

Gateway 在请求链路中原生透传/生成 W3C `traceparent` 与 `X-Trace-Id`，可按需开启轻量异步 OTLP/HTTP JSON 导出器（零外部 OpenTelemetry SDK 依赖）对接 Jaeger / Tempo / OTel Collector。

| 配置 | 默认值 | 说明 | 生效方式 |
| --- | --- | --- | --- |
| `rover.gateway.metrics.enabled` | `true` | 启动时指标总开关；`false` 热路径不记 inflight/record，503 拒绝计数仍记 | 重启；Admin 关闭时只认 YAML |
| `rover.gateway.metrics.windowSeconds` | `300` | 指标滑动窗口（秒，上限 300） | 重启 / 运行时 |
| `rover.gateway.trace.enabled` | `true` | 链路时间线与 W3C `traceparent` 开关；`false` 不 `markPhase`、不造 traceId | 重启；Admin 关闭时只认 YAML |
| `rover.gateway.trace.slowThresholdMillis` | `100` | 慢请求判定阈值（毫秒） | 重启 / 运行时 |
| `rover.gateway.trace.sampleRate` | `0.0` | 链路采样率 `0.0~1.0`（`0` 仅慢请求，`1` 全量采样） | 重启 / 运行时 |
| `rover.gateway.otlp.enabled` | `false` | 异步 OTLP/HTTP JSON 导出总开关 | 重启 |
| `rover.gateway.otlp.endpoint` | `http://127.0.0.1:4318/v1/traces` | OTLP/HTTP Traces 接收端点 | 重启 |
| `rover.gateway.otlp.serviceName` | `rover-gateway` | 上报 Span 的 `service.name` 资源属性 | 重启 |
| `rover.gateway.otlp.headers` | `{}` | 上报时附加的 HTTP 请求头（如 `Authorization`、`X-Tenant-Id`） | 重启 |
| `rover.gateway.otlp.batchSize` | `128` | 单批导出最大 Span 数 | 重启 |
| `rover.gateway.otlp.flushIntervalMillis` | `2000` | 定时刷盘间隔（毫秒） | 重启 |
| `rover.gateway.otlp.queueCapacity` | `4096` | 异步有界队列容量（满时丢弃保护主链路） | 重启 |
| `rover.gateway.otlp.timeoutMillis` | `3000` | OTLP HTTP 上报请求超时（毫秒） | 重启 |

### 服务发现、全局过滤器、限流、熔断、重试与 CORS

| 配置 | 默认值 | 说明 | 生效方式 |
| --- | --- | --- | --- |
| `rover.gateway.discovery.type` | `STATIC`（代码默认）/ 示例为 `nameserver` | `static`、`nameserver` 或 `nacos` | 重启 |
| `rover.gateway.discovery.nameserver.address` | `127.0.0.1:8888` | Nameserver TCP 地址 | 重启 |
| `rover.gateway.discovery.nameserver.reconcileIntervalMs` | `30000` | 本地实例缓存周期对账间隔（毫秒） | 重启 |
| `rover.gateway.discovery.nameserver.token` | 空 | Gateway 访问 Nameserver 的协议 token | 重启 |
| `rover.gateway.discovery.nacos.serverAddr` | `127.0.0.1:8848` | Nacos 地址；`discovery.type=nacos` 时必填（需 `-Pnacos` 或自行引入 adapter） | 重启 |
| `rover.gateway.discovery.nacos.namespace` | 空 | 命名空间 ID。public 请留空，不要填 `public` | 重启 |
| `rover.gateway.discovery.nacos.username` | 空 | Nacos 登录用户名；未开鉴权留空 | 重启 |
| `rover.gateway.discovery.nacos.password` | 空 | Nacos 登录密码；未开鉴权留空 | 重启 |
| `rover.gateway.discovery.nacos.timeoutMs` | `3000` | Nacos Naming 请求超时（毫秒） | 重启 |
| `rover.gateway.loadbalance.strategy` | `round_robin` | 负载均衡策略：`round_robin`、`random`、`weighted_round_robin`、`ip_hash`、`least_connections` 或自定义 SPI `name()` / 实现类全名 | 重启 |
| `rover.gateway.filters.enabled` | `true` | 全局 Filter 链启动总开关 | 重启；运行时另见下表 |
| `rover.gateway.filters.pluginDir` | `plugins` | Filter / LoadBalancer / RoutePluginFactory 外挂 JAR 目录 | 重启 |
| `rover.gateway.filters.accessLog` | `true` | 是否装配访问日志过滤器；内容为 debug（默认 INFO 不刷屏） | 重启 |
| `rover.gateway.filters.classes` | `[]` | 显式加载的 Filter 全限定类名 | 重启 |
| `rover.gateway.rateLimit.enabled` | `false` | Gateway 全局本地限流开关（若某路由启用了路由级 `rate-limit` 插件，全局限流对该路由自动跳过，避免双重扣减） | 重启 / 运行时 |
| `rover.gateway.rateLimit.algorithm` | `token_bucket` | `token_bucket` 或 `sliding_window` | 重启 / 运行时 |
| `rover.gateway.rateLimit.key` | `path` | `global` 全实例或 `path` 按请求路径 | 重启 / 运行时 |
| `rover.gateway.rateLimit.permitsPerSecond` | `1000` | 令牌桶补充速率 | 重启 / 运行时 |
| `rover.gateway.rateLimit.burst` | `2000` | 令牌桶容量/突发上限 | 重启 / 运行时 |
| `rover.gateway.rateLimit.limit` | `1000` | 滑动窗口最大请求数 | 重启 / 运行时 |
| `rover.gateway.rateLimit.windowSeconds` | `1` | 滑动窗口长度，范围 `1~3600` 秒 | 重启 / 运行时 |
| `rover.gateway.circuitBreaker.enabled` | `false` | 进程内熔断开关；按上游 `host:port` 连续失败计数 | 重启 / 运行时 |
| `rover.gateway.circuitBreaker.failureThreshold` | `5` | 连续失败几次后打开 | 重启 / 运行时 |
| `rover.gateway.circuitBreaker.openSeconds` | `10` | 打开后休息秒数，范围 `1~3600` | 重启 / 运行时 |
| `rover.gateway.circuitBreaker.recovery` | `all` | `all`=到期全开；`half`=只发一个探测 | 重启 / 运行时 |
| `rover.gateway.retry.enabled` | `false` | 连接失败时换下一台；仅救尚未发出的连接失败，最多 1 次 | 重启 / 运行时 |
| `rover.gateway.rewrite.stripPrefix` | 空 | 全局重写前缀；建议留空，改写写在每条路由上 | 重启 |
| `rover.gateway.cors.enabled` | `false`（代码默认）/ 示例为 `true` | 全局 CORS 开关（按路由精细控制推荐使用路由级 `cors` 插件） | 重启 |
| `rover.gateway.cors.allowedOrigins` | `[]` | 允许的来源；`*` 仅建议开发环境 | 重启 |
| `rover.gateway.cors.allowedMethods` | `[]` | 允许的 HTTP 方法 | 重启 |
| `rover.gateway.cors.allowedHeaders` | `[]` | 允许的请求头；`*` 表示任意 | 重启 |
| `rover.gateway.cors.credentials` | `false` | 是否允许凭证 | 重启 |
| `rover.gateway.cors.maxAgeSeconds` | `1800` | CORS 预检缓存秒数 | 重启 |
| `rover.gateway.pluginConfigs` | `{}` | 可复用命名插件组合（模板）：`key` 为组合 ID，`value` 为 `插件名 -> 参数表`，供路由通过 `pluginConfigId` 引用 | 重启 / `/_manage/plugin-configs` 热更新 |

本地限流、熔断与重试语义说明：

- **本地限流与分布式限流**：全局 `rover.gateway.rateLimit` 只维护 Gateway 进程内状态；需跨实例全局分布式限流时，启用内置路由级 `rate-limit` 插件并设置 `policy: redis`（底层采用共享连接池 `io.lettuce:lettuce-core:6.3.2.RELEASE`，支持单机、TLS `rediss://`、Sentinel、Cluster 与 Redis 断连自动降级本地 GCRA）。
- **进程内熔断**：按实例 `host:port` 连续失败计数（连接失败、超时、上游 5xx 算失败；2xx/4xx 清零）。全被打开则回 `503`，响应头 `X-Rover-Reject-Reason: CIRCUIT_OPEN`。多 Gateway 不共享状态。
- **换台重试**：仅在「连接失败、请求尚未发出且存在其他健康实例」时重试 1 次；计数见 `/_manage/metrics` 的 `resources.retries.connect` 和 Prometheus `rover_gateway_retries_total{reason="connect"}`。
- **`adminEnabled: false`**：跳过路由事务库、旧 `config/routes.overlay.json` 和 `config/gateway-runtime.overlay.json`，`/_manage/**` 返回 `404`（`/healthz` 与 `/readyz` 探针仍正常响应）；适合纯 YAML 不可变部署。
- **503 拒绝原因头**：Gateway 自身返回 `503` 时携带 `X-Rover-Reject-Reason`（`INFLIGHT_LIMIT` / `NO_UPSTREAM` / `CIRCUIT_OPEN`），日志打印 `inflight=已用/上限`。

<a id="路由字段"></a>

### 路由字段与 18 大内置路由级插件

`rover.gateway.routes` 是路由数组，由前缀压缩 **Radix Tree** 进行多维高速匹配。每条路由支持以下字段：

| 字段 | 说明 |
| --- | --- |
| `id` | 路由唯一标识 |
| `businessPrefix` | 匹配路径模式，支持静态前缀（如 `/api/orders`）、路径参数（如 `/api/users/:id`）与通配符（如 `/static/*filepath`） |
| `hosts` | 可选，匹配请求的 `Host` 列表，支持精确域名（`api.example.com`）与通配域名（`*.example.com`） |
| `methods` | 可选，匹配的 HTTP 方法列表（如 `[GET, POST]`） |
| `priority` | 可选，显式路由优先级（整数，值越大越优先，默认 `0`） |
| `conditions` | 可选，多维匹配条件数组（全部满足才命中），每项含 `source`（`header` 或 `query`）、`name`、`operator`（`==` / `!=` / `~=` / `in` / `exists`）、`value` 或 `values` |
| `targetUrl` / `targetUrls` | 静态上游地址（与 `targets` 互斥）。默认 `netty` 出站完整支持 `http://`、`https://`、`h2://`、`h2c://`、`grpc://`、`grpcs://`；`targetUrls` 元素可追加 `\|weight` 指定权重 |
| `targets` | 动态 / 版本化上游目标数组（与 `targetUrl`/`targetUrls` 互斥），每项为 `{serviceName, group, weight}`。同一路由的所有 target 须为同一 `serviceName`，`weight ∈ 0~10000`（`0` 表示注册但不接流），总权重必须 `> 0` |
| `stickyHeader` | 可选，灰度粘性路由键所在请求头（合法头名 `[A-Za-z0-9-]+`）；留空回退客户端 IP |
| `stripPrefix` | 可选，转发前剥离的路径前缀 |
| `requestTimeoutMillis` | 可选，覆盖本路由的上游请求超时（毫秒）；留空沿用 `proxy.requestTimeoutMillis` |
| `streamIdleTimeoutSeconds` | 可选，覆盖本路由的 SSE/WS 无数据读空闲超时（秒）；留空沿用 `proxy.streamIdleTimeoutSeconds`，`0` 表示不限制 |
| `pluginConfigId` | 可选，引用 `rover.gateway.pluginConfigs` 中定义的命名插件模板 ID（启动强校验） |
| `plugins` | 可选，路由级内联插件映射（`插件名 -> 参数表`）；与 `pluginConfigId` 合并时以路由内联配置优先；所有插件均支持通用元字段 `_priority` 与 `_disabled` |

**18 个内置路由级插件**（按默认优先级从小到大执行，完整参数与编排示例见 [路由级插件使用指南](./ROUTE_PLUGINS.zh-CN.md)）：

| 插件名 | 默认优先级 | 能力概述 |
| --- | :---: | --- |
| `access-log` | `10` | 无锁异步结构化 JSON 访问日志（`stdout`/`file`/`http` NDJSON 或 OTLP），默认敏感头脱敏 |
| `mock-response` | `50` | 入口短路返回自定义状态码、响应头与响应体（维护挡板 / 契约 Mock） |
| `proxy-cache` | `80` | `GET`/`HEAD` 响应缓存（单机内存 LRU 或共享 Lettuce Redis，支持单机、TLS `rediss://`、Sentinel、Cluster） |
| `ip-restriction` | `100` | 基于 CIDR 的 IP 白名单 / 黑名单访问控制（结合 `trustedProxies` 提取真实客户端 IP） |
| `request-validation` | `115` | 必填头/Query 正则与递归 JSON Schema 请求体前置校验（经 `InboundBodyPipe` 兼容流式请求体） |
| `waf` | `120` | 紧凑 `char[]` Aho-Corasick 防 ReDoS WAF（`sqli`/`xss`/`path-traversal`/`cmd-injection`/`ssrf`/`scanner`，支持 `inspectBody` 与 `customRules`） |
| `cors` | `150` | 路由级细粒度跨域策略与预检处理 |
| `circuit-breaker` | `170` | 路由级错误率/慢调用率滑动窗口熔断器（`CLOSED`/`OPEN`/`HALF_OPEN`）与自定义降级响应 |
| `fault-injection` | `180` | 非阻塞延迟注入与指定比例错误状态码中止（混沌测试） |
| `key-auth` | `200` | 恒定时间比对 API Key 鉴权与消费者标识透传 |
| `jwt-auth` | `210` | `HS256`/`HS384`/`HS512`/`RS256`/`ES256` 验签、PEM 公钥、内联/远程 JWKS 与 OIDC 自动发现及动态 `kid` 轮转 |
| `ext-plugin-pre-req` | `250` | Netty EventLoop 非阻塞 TCP 与原生 UDS 二进制 RPC 跨语言外部插件桥接（Rust / Python，见 [`ext-runners/`](../ext-runners/README.md)） |
| `rate-limit` | `300` | 路由级本地无锁 GCRA/滑窗或共享 Lettuce Redis 分布式 Lua 限流（断连自动降级本地） |
| `grpc-transcode` | `390` | HTTP/1.1 JSON → HTTP/2 `application/grpc+json` 转码与 `grpc-status` 自动映射 HTTP 状态码 |
| `header-rewrite` | `400` | 请求头增删改与上游 URI 路径改写 |
| `response-rewrite` | `450` | 上游响应写回客户端前的响应头增删改 |
| `response-compress` | `460` | 流式响应压缩（**仅支持 `gzip` / `deflate`**，不含 `brotli`/`zstd`；自动跳过 SSE 与小包） |
| `traffic-mirror` | `480` | 异步非阻塞影子流量镜像（不影响主链路延迟与结果） |

95/5 灰度与插件组合示例：

```yaml
rover:
  gateway:
    pluginConfigs:
      public-api-base:
        cors:
          allowOrigins: ["https://app.example.com"]
        response-rewrite:
          set:
            X-Content-Type-Options: "nosniff"
    routes:
      - id: order-api
        businessPrefix: /api/orders/:id
        hosts: ["api.example.com"]
        methods: [GET, POST]
        priority: 10
        targets:
          - serviceName: order-service
            group: v1
            weight: 95
          - serviceName: order-service
            group: v2
            weight: 5
        stripPrefix: /api
        requestTimeoutMillis: 15000
        pluginConfigId: public-api-base
        plugins:
          waf:
            mode: block
          jwt-auth:
            algorithm: HS256
            secret: "replace-with-32-char-production-secret"
```

把 `v2` 从 `5` 调到 `20`（`v1` 从 `95` 调到 `80`）时，原先落 `v2` 的键一个都不会被打回 `v1`（权重区间只向左侧扩张）。分流算法与管理流程见 [Gateway 版本化灰度发布](./gateway-gray-release.zh-CN.md)。

Admin 保存的路由与操作回执同事务写入持久化存储：默认落在 SQLite 单文件 `config/routes.overlay.json.state.db`（配套 `.fence.json` 见证文件检查代次/高水位）；配置 `rover.gateway.storage.type=mysql|postgresql` 时写入外置集中库；仅在显式配置 `type=h2` 时使用 `.state.mv.db`。保存后整体替换启动 YAML 中的路由列表。Nacos 整机示例见 [`deploy/docker/config/rover-gateway-nacos.yml`](../deploy/docker/config/rover-gateway-nacos.yml)。

## Gateway 运行时配置

| 配置 | 默认值 | 说明 |
| --- | --- | --- |
| `gateway.loadbalance.strategy` | `round_robin` | 启动/插件装配配置；内置策略、SPI `name()` 或实现类全名；不在 Admin 中修改 |
| `gateway.request.timeoutMillis` | `30000` | Gateway 请求超时（毫秒） |
| `gateway.filter.enabled` | `true` | Filter 链开关；注意这里是 `filter` 单数 |
| `gateway.rateLimit.enabled` | `false` | 开启 Gateway 内置本地限流 |
| `gateway.rateLimit.algorithm` | `token_bucket` | `token_bucket` 或 `sliding_window` |
| `gateway.rateLimit.key` | `path` | `global` 整台 Gateway 共用配额；`path` 按请求路径分别计数 |
| `gateway.rateLimit.permitsPerSecond` | `1000` | 令牌桶每秒补充令牌数（请求/秒） |
| `gateway.rateLimit.burst` | `2000` | 令牌桶最大容量（请求数） |
| `gateway.rateLimit.limit` | `1000` | 一个滑动窗口内允许的最大请求数 |
| `gateway.rateLimit.windowSeconds` | `1` | 滑动窗口时长（秒） |
| `gateway.circuitBreaker.enabled` | `false` | 开启进程内熔断 |
| `gateway.circuitBreaker.failureThreshold` | `5` | 连续失败几次后打开 |
| `gateway.circuitBreaker.openSeconds` | `10` | 打开后休息秒数 |
| `gateway.circuitBreaker.recovery` | `all` | `all`=到期全开；`half`=只发一个探测 |
| `gateway.retry.enabled` | `false` | 连不上时换下一台 |
| `gateway.metrics.enabled` | `true` | 指标采集总开关；`false` 时热路径不记 inflight/record |
| `gateway.metrics.windowSeconds` | `300` | 指标滑动窗口，最大 300 秒 |
| `gateway.trace.enabled` | `true` | 请求链路时间线开关；`false` 时不 `markPhase`、不造 traceId |
| `gateway.trace.slowThresholdMillis` | `100` | 超过该值记录慢请求时间线 |
| `gateway.trace.sampleRate` | `0.0` | `0` 只记录慢请求，`1` 全量记录，支持 `0~1` 小数 |

实现 `ConfigurablePlugin` 的插件会额外声明 `gateway.plugin.<namespace>.<key>` 形式的可热更新配置。具体字段、默认值、候选项和校验规则由插件自己声明，只有插件已装配时才显示在 Admin；其值与 Gateway 配置共用同一个 overlay 落盘。这里的热更新不包含插件 JAR 的新增、替换或删除。

内置限流任一字段变更都会原子重建过滤器链：在途请求继续使用原 Filter，后续请求立即使用新限流器。熔断开关变更同样重建过滤器链；阈值、休息时间和 `recovery` 改的是同一份配置对象，不重建熔断状态。

除 `gateway.loadbalance.strategy` 外，这些可热更新键会落盘到 `config/gateway-runtime.overlay.json`。新增或替换插件 JAR、修改端口、监听地址、token、发现类型、TLS 启动开关、主动健康检查、OTLP、存储引擎和全局 CORS 等启动配置需要重启 Gateway。

### 覆盖优先级与注意事项

`adminEnabled: true` 时，启动顺序为 **YAML 基线 → 持久化管理状态（runtime overlay + 路由事务库）**。如果曾在 Admin 保存过配置，overlay 中同名值会在下次启动时覆盖 YAML；Admin 不会因「仅打开页面」而写入该文件。修改 YAML 后未生效时，优先检查 `config/gateway-runtime.overlay.json`；路由问题则检查路由事务库（默认 SQLite `config/routes.overlay.json.state.db`，外置库则检查对应数据库表；见 [操作回执与恢复](gateway-operation-receipts.zh-CN.md)）。

`gateway.loadbalance.strategy` 不通过 Admin 修改，也不会写入 `config/gateway-runtime.overlay.json`。自定义 LoadBalancer 请在 `rover-gateway.yml` 中配置 SPI `name()` / 实现类全名并重启 Gateway。

## Nameserver 启动配置

| 配置 | 默认值 | 说明 | 生效方式 |
| --- | --- | --- | --- |
| `rover.nameserver.port` | `8888` | TCP 注册/发现/订阅端口 | 重启 |
| `rover.nameserver.bindHost` | `0.0.0.0` | TCP 监听地址 | 重启 |
| `rover.nameserver.managePort` | `8889` | HTTP 管理与客户端 API 端口 | 重启 |
| `rover.nameserver.manageBindHost` | `0.0.0.0` | HTTP 监听地址 | 重启 |
| `rover.nameserver.token` | 空 | 注册/订阅协议 token；空=不鉴权（启动 WARN）。正式机建议非空或开严格安全 | 重启 |
| `rover.nameserver.adminToken` | 空 | `/_manage/**` 管理 token；同上 | 重启 |
| `rover.nameserver.clientApiEnabled` | `false` | 是否启用 `/v1/client/**` 轻量 HTTP+JSON 注册、心跳、注销与服务发现 API（含 `GET /v1/client/instances` + `ETag`/`If-None-Match` 304 缓存，供 [`clients/`](../clients/README.md) Python/Node/Go SDK 使用） | 重启 |
| `rover.nameserver.heartbeatTimeoutMillis` | `15000` | 心跳超时（毫秒），超过后标记实例不健康 | 重启 / 运行时 |
| `rover.nameserver.healthCheckIntervalMillis` | `5000` | 健康检查扫描间隔（毫秒） | 重启 / 运行时 |
| `rover.nameserver.instanceExpireMillis` | `30000` | 临时实例过期剔除时间（毫秒） | 重启 / 运行时 |
| `rover.nameserver.pushEnabled` | `true` | 服务变更推送总开关 | 重启 / 运行时 |
| `rover.nameserver.writeAckMode` | `SINGLE` | `SINGLE`/`HALF`/`ALL`；当前单机主要用于协议语义 | 重启 |
| `rover.nameserver.allowClientAckOverride` | `false` | 是否允许客户端覆盖 ACK 强度 | 重启 |
| `rover.nameserver.cluster.enabled` | `false` | 集群预留开关，当前应保持关闭 | 重启 |
| `rover.nameserver.cluster.nodeId` | 空 | 预留节点 ID | 重启 |
| `rover.nameserver.cluster.nodes` | `[]` | 预留集群节点地址 | 重启 |
| `rover.nameserver.cluster.replicationFactor` | `1` | 预留副本数 | 重启 |

## Nameserver 运行时配置（Admin 可热更新）

| 配置 | 默认值 | 说明 |
| --- | --- | --- |
| `nameserver.health.checkIntervalMillis` | `5000` | 健康检查扫描间隔 |
| `nameserver.heartbeat.timeoutMillis` | `15000` | 心跳超时；实例超过后标记不健康 |
| `nameserver.instance.expireMillis` | `30000` | 临时实例过期并剔除时间 |
| `nameserver.push.enabled` | `true` | 服务变更推送开关 |

这些键会落盘到 `config/nameserver-runtime.overlay.json`。运行时修改仍受组件校验和实例状态影响。

Nameserver 的 `managePort: 0` 仅关闭 HTTP 管理监听；当前不会自动忽略已有的 `config/nameserver-runtime.overlay.json`。若希望 YAML 重新成为配置来源，请先确认或移除相应的 overlay 值。
