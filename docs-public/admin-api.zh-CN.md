# Rover-Admin API

Admin API 默认与控制台同源，地址为 `http://127.0.0.1:9090`，所有接口前缀为 `/api`。Admin 调用 Gateway 和 Nameserver 管理接口，不保存它们的业务配置；记录库保存登录账号、Agent 会话、调查证据和受控变更记录。存储层默认采用嵌入式 SQLite（WAL 模式，默认文件 `./rover-logs/rover.db`，`rover.admin.storage.type=sqlite`），并可通过 `rover.admin.storage.{type,path,url,username,password,max-pool-size}` 无缝切换 `mysql` / `postgresql`（别名 `pg`） / 兼容 `h2`（旧版 `rover.admin.log-store-path` 在 `storage.path` 与 `storage.url` 均为空时仍作为嵌入式路径回退）。

控制台页面与 `/api/*` 必须先登录：未登录时页面跳 `/login.html`，接口回 `401`。账号存储在记录库的 `admin_user` 表；表为空时自动播种默认账号 `admin`，初始口令优先取 `rover.admin.bootstrap-password`（配置时须至少 12 位），未配置时退回初始弱口令 `admin`，登录后可通过 `POST /api/auth/password` 自助改密。

`rover.admin.admin-token` 与登录鉴权是两回事：它只用于 Admin 调用下游组件时发送 `X-Rover-Admin-Token`。
生产环境建议同时启用登录，并用绑定地址、防火墙、反向代理或 VPN 限制 9090 的访问来源。

## 接口目录

| 方法 | 路径 | 说明 |
| --- | --- | --- |
| GET | `/api/overview` | Gateway/Nameserver 状态、发现模式和指标自洽检查 |
| GET | `/api/live?range=60\|300` | 轻量实时快照，供仪表盘轮询 |
| GET | `/api/metrics` | Gateway 全量快照：全局 P99、路由、上游及累计拒绝/重试；使用网关配置的 `windowSeconds` |
| GET | `/api/metrics/routes?routeId=..&range=60\|300` | 路由 × 实例窗口观测、声明版本、版本汇总及声明/观测版本对比 |
| GET | `/api/routes` | Gateway 路由列表与当前 `revision` |
| POST | `/api/routes/preview` | 校验并预览候选完整路由表；请求体 `{"routes":[...]}`，不提交变更 |
| POST | `/api/routes/targets/weight` | 修改单个目标权重；`routeId`、`serviceName`、`group`、`weight`、`revision` 与可选 `operationId` |
| POST | `/api/routes/rollback` | 应用历史快照为新版本；`toRevision`、当前 `revision` 与可选 `operationId` |
| POST | `/api/routes` | 新增或更新路由，请求体为路由对象（支持 Radix Tree `hosts`/`methods`/`priority`/`conditions` 与超时字段） |
| DELETE | `/api/routes?businessPrefix=/api/demo&revision=0` | 按业务前缀删除路由 |
| GET | `/api/routes/operations/{operationId}` | 路由写操作记录查询：写请求超时后用同一个 `operationId` 确认是否已执行（`APPLIED` / `CONFLICT` / `REJECTED` / `FAILED` / `UNKNOWN`） |
| GET | `/api/routes/instances/isolations` | 列出 Gateway 持久路由实例隔离状态（到期项显示为待人工核验） |
| POST | `/api/routes/instances/isolations` | 隔离或人工核验后恢复单个路由实例（需 `MANAGE_SYSTEM` 权限与有效写许可） |
| GET | `/api/agent/routes/instances/isolations` | Agent 侧路由实例隔离状态视图 |
| POST | `/api/agent/routes/instances/isolations` | Agent 来源的路由实例隔离/恢复（`source=AGENT`，同需 `MANAGE_SYSTEM` 与写许可） |
| GET | `/api/plugins` | 已注册 Gateway 路由插件目录、可复用模板及各路由挂载摘要 |
| PUT / POST | `/api/routes/plugins` | 原子热更新单条路由的 `pluginConfigId` 与 `plugins` 编排（带乐观锁 `revision` 与可选 `operationId`；`POST` 为 `PUT` 兼容别名） |
| GET | `/api/plugin-configs` | 读取可复用命名插件组合模板（`pluginConfigs`） |
| PUT | `/api/plugin-configs` | 原子热更新可复用命名插件组合模板（`pluginConfigs`） |
| GET | `/api/instances` | Nameserver 注册实例列表 |
| GET | `/api/nameserver/metrics` | Nameserver 指标快照 |
| GET | `/api/events` | Nameserver 最近事件 |
| GET | `/api/logs?target=&from=&to=&type=&limit=200` | 按目标、时间区间（毫秒时间戳）与记录类型查询落盘记录库历史（`limit` 默认 200，上限 5000） |
| GET | `/api/traces?traceId=&path=&slow=` | Gateway 请求链路记录及筛选 |
| GET | `/api/configs` | Gateway/Nameserver 配置元数据 |
| POST | `/api/configs` | 更新一个配置项 |
| GET | `/api/agent/sessions` | 当前用户的会话列表 |
| POST | `/api/agent/sessions` | 新建会话；请求体 `{"title":"..."}`，标题可选 |
| PATCH | `/api/agent/sessions/{sessionId}` | 重命名当前用户的会话标题；请求体 `{"title":"..."}`（1~60 字符，需 `INVESTIGATE` 权限） |
| DELETE | `/api/agent/sessions/{sessionId}` | 删除当前用户的会话及其工作台记录（需 `INVESTIGATE` 权限；存在运行中任务或未决/未核验变更时回 `409`） |
| GET | `/api/agent/sessions/{sessionId}/workspace` | 工作台聚合视图：会话 + 对话 + 事件 + 最近任务（`limit` 默认 20，上限 100） |
| POST | `/api/agent/sessions/{sessionId}/messages` | 发一条消息（新问题或对当前事件的追问），`202` 返回任务句柄 |
| GET | `/api/agent/tasks/{taskId}` | 任务详情：步骤、证据与结论 |
| GET | `/api/agent/tasks/{taskId}/events` | 任务事件流（SSE）：先补发 `SNAPSHOT`，再按增量推送结构化事件 |
| POST | `/api/agent/tasks/{taskId}/cancel` | 协作式取消仍在执行的任务：404=任务不存在或不属于当前用户，409=`TASK_NOT_CANCELLABLE`（已结束），200=已标记取消并中断执行线程 |
| POST | `/api/agent/events/ingest` | 事件接入：把一条告警转成一次自动调查（路由 + 窗口 + 怀疑点），`202` 返回任务句柄 |
| GET | `/api/agent/actions/sessions/{sessionId}` | 当前用户指定会话的变更记录，按创建时间倒序 |
| GET | `/api/agent/actions/{actionId}` | 变更最新状态 |
| POST | `/api/agent/actions/{actionId}/approve` | 批准并同步执行权重变更，提交后回读验证 |
| POST | `/api/agent/actions/{actionId}/reject` | 拒绝待审批变更 |
| POST | `/api/agent/actions/{actionId}/rollback` | 对成功变更做补偿回滚并回读验证 |
| POST | `/api/agent/actions/{actionId}/resolve` | 按原 operationId 回查结果未知的变更 |
| GET | `/api/auth/status` | 登录态、权限、`writesStopped`、`usingDefaultPassword`、会话超时与 CSRF 令牌；免登录 |
| POST | `/api/auth/password` | 当前已登录用户自助修改口令：请求体 `{"currentPassword":"...","newPassword":"..."}`（12~256 字符），成功后立即轮换 Session ID |
| POST | `/login` | 表单登录（`username`、`password`、`_csrf`）；成功 302 到校验后的 `redirect` 或 `/`，失败 302 到 `/login.html?error=1`，触发防爆破锁定 302 到 `/login.html?locked=1` |
| POST | `/api/logout` | 登出，成功后回 200；只认 POST |
| GET | `/api/model/config` | 当前模型配置、生效状态与预设列表 |
| POST | `/api/model/config` | 保存模型配置并立即生效（无需重启 Admin） |
| POST | `/api/model/test` | 用请求体里的候选值做连接测试，不落盘 |
| POST | `/api/model/verify` | 对当前已生效的配置做效果验证 |

Agent 任务状态为 `PENDING`、`RUNNING`、`WAITING_INPUT`、`COMPLETED`、`FAILED`、`CANCELLED` 或 `INTERRUPTED`。
`WAITING_INPUT` 表示目标无法从问题与会话上下文确定，任务停在澄清点等待用户补充，不算执行中，也不占用会话的并发位；
澄清提问在任务的 `clarification` 字段里，用户补充信息后由会话的下一次任务继续。
`INTERRUPTED` 表示 Admin 在任务执行途中重启：任务没有线程在跑，但已采集的 `steps` 与 `evidence` 都还在，
`error` 里写明最近的安全恢复点（跑到哪个阶段、第几轮、调用了几次、步骤与证据各几条）。
结果包含 `summary`、`confidence`、带来源和采集时间的 `evidence`、`limitations`，以及假设验证 `hypotheses`：每条含 `id`、`statement`、
`status`、`detail`、`sources`，其中 `status` 为 `CONFIRMED`、`REJECTED` 或 `UNKNOWN`，分别表示该假设
被确认、排除或证据不足无法验证。配置模型后还会包含可选的 `aiAnalysis`。诊断全程只读，不会修改路由或配置；
会话、消息、事件、任务、步骤与证据都写在配置的记录库里（`rover.admin.storage.*`，默认嵌入式 SQLite WAL `./rover-logs/rover.db`，支持切换 `mysql` / `postgresql` / `h2`；`rover.admin.log-store-path` 兼容旧版路径配置），重启后仍可查询（仅当未配置任何持久化路径/URL 时才退回内存实现且重启即清空，生产模式禁止内存回退）。
任务视图上的 `evidence` 是「本次执行已取到的全部证据」，与结论是否已产出无关：工具一返回它就在，
结论里的 `result.evidence` 是同一批（结论说明自己建立在哪些事实上）。

每条证据除 `source`、`observedAtMillis`、`rawReference` 外，`metadata` 里带统计口径：`windowSeconds`（窗口秒数，`0` 表示时点快照）、
`sampleSize`（样本量），以及该证据的资源维度（`routeId` / `hostPort` / `component`）。样本不足时如实写「无法判断」，
不用空样本冒充「已恢复」。故障调查的假设集包含「该路由的某个上游实例返回了 5xx」：只有窗口内该实例样本达到阈值（5 条）
且确有 5xx 才判 `CONFIRMED` 并点名实例；样本达标且全部非 5xx 判 `REJECTED`；窗口内没有任何转发记录时判 `UNKNOWN`，
并明确说明「不能据此认定异常已恢复」。

`GET /api/agent/tasks/{taskId}` 与 SSE 快照里的 `taskType` 只有两个取值，对应两条真实存在的执行路径：

- `CONVERSATION`：人工会话。由模型自己决定查哪些只读工具、查几次，因此不预先产出计划（`plan` 为空，
  `executedCapabilities` 仍如实列出实际跑过的能力）。
- `INVESTIGATION`：告警等机器事件触发的自动调查，带 `plan`（`goal`、`hypotheses`、`steps`；每步含 `capability`、`reason`、
  `target`、`required`）与 `executedCapabilities`（实际调用或按事实跳过的只读能力）。

`taskType` 是给用户看的执行形态，必须与实际发生的动作一致。快照里没有 `intent` 这类字段：主路径不做意图预分类，
「这句话是想查询、解释还是调查」由模型在对话中自行决定，不存在一份需要展示的判定结果。
模型可以调用提案工具登记待人工审批的版本权重变更，但不能直接提交管理写请求；变更记录不增加新的 `taskType`。

任务事件流 `GET /api/agent/tasks/{taskId}/events` 用 `text/event-stream` 推送该任务的全部结构化事件：SSE 事件名即事件类型，
数据是完整的事件信封（`eventId`、`taskId`、`type`、`timestampMillis`、`payload`）。建连时先补发一份 `SNAPSHOT`
（任务视图 + 已产生的解读文本 + 已覆盖的事件序号 `coveredEventId`），随后按增量推送 `TASK_STARTED`、`STEP_STARTED`、
`STEP_COMPLETED`、`STEP_FAILED`、`EVIDENCE_ADDED`、`ANALYSIS_DELTA`、`CLARIFICATION_REQUIRED` 等；
任务进入终态（`TASK_COMPLETED`/`TASK_FAILED`/`TASK_CANCELLED`）或停在澄清点时收尾并关闭连接。
调查计划与能力执行进展不是过程日志，而是结果的一部分：它们随 `SNAPSHOT` 全量快照推送（覆盖语义），
中途接入或断线重连的客户端都能还原「计划查什么、实际查了什么」。
事实来源始终是 `GET /api/agent/tasks/{taskId}`：任何事件表达的信息都必须能查到，丢事件、断连接都不影响任务继续执行。
连接空闲超时 180 秒，超时或断线后前端重连并靠补发快照对齐，不会丢内容。任务不存在、已不可观察或不属于当前用户时回 `404`。

## Agent Workbench 接口

### 会话与消息

- `POST /api/agent/sessions`：新建会话，返回 `Session`（`sessionId`、`userId`、`title`、`activeIncidentId`、`status`、时间戳、`incidentIds`）。标题留空时由第一句提问推导。
- `GET /api/agent/sessions`：返回**当前用户**的会话列表（按创建顺序）。
- `PATCH /api/agent/sessions/{sessionId}`：重命名当前用户的会话标题（请求体 `{"title":"..."}`，去空白后长度 1~60 字符，需 `INVESTIGATE` 权限）。标题为空或超长回 `400`（`BAD_REQUEST`），会话不属于当前用户回 `404`，成功回 `200` 与更新后的 `Session` 并记 `SESSION_RENAMED` 审计。
- `DELETE /api/agent/sessions/{sessionId}`：删除当前用户的会话并级联清理下属工作台记录（消息、事件、任务），同时保留独立执行审计（需 `INVESTIGATE` 权限，记 `SESSION_DELETED`）。会话不属于当前用户回 `404`；触发删除保护时回 `409`（错误码 `SESSION_TASK_RUNNING`、`SESSION_HAS_PENDING_ACTIONS`、`SESSION_HAS_UNVERIFIED_ACTIONS`、`SESSION_HAS_PENDING_CONFIG_ACTIONS` 或 `SESSION_DELETE_CONFLICT`）。
- `POST /api/agent/sessions/{sessionId}/messages`：请求体只有 `message` 必填：

| 字段 | 说明 |
| --- | --- |
| `message` | 用户这一轮的话，必填；支持「为什么 /api/demo/tt 调用失败？」这类自然语言 |
| `path` / `service` / `instance` | 可选的「高级上下文」手工指定项，三者互斥，优先级 path > service > instance |
| `fromMillis` / `toMillis` | 可选时间范围（毫秒时间戳）；要么都不填，要么填成合法闭区间，否则回 `400` |

响应为 `202 Accepted` + `{"sessionId":...,"taskId":...,"status":"PENDING"}`：提交只做校验与登记，目标解析与调查执行
都在后台 worker 里进行，因此本接口不会被模型调用阻塞。进度用 `GET /api/agent/tasks/{taskId}` 与任务事件流观察。

- 同一会话已有执行中的任务时回 `409` + `{"code":"SESSION_TASK_RUNNING","message":...,"taskId":"<在跑的任务>"}`：
  一个会话同时只允许一个主动调查任务在跑。
- 任务容量或执行队列已满时回 `429` + `{"code":"TASK_BUSY","message":"调查任务繁忙，请稍后再试"}`。
- 对象识别不出来时不猜、也不拦下对话：这次任务不挂事件（`incidentId` 为空），模型照常按全局口径作答。
  只有**告警调查**会在缺少必要信息时停在 `WAITING_INPUT`，`clarification` 是要补充的问题；用户回复后由会话的下一次任务继续
  （本阶段不做同一任务的原地恢复）。

支持的问法与落点（人工提问都走同一条路径：模型自己决定查什么、怎么答；下表列的是实际发生的动作）：

| 问法示例 | 落点 |
| --- | --- |
| `网关 QPS 多少？` | 智能问答：模型调 `GATEWAY_METRICS_QUERY` 取窗口事实后作答；一句话问几件事就查几次 |
| `order-service 几个健康实例？` | 智能问答：模型调 `INSTANCE_QUERY`，按解析出的服务统计健康实例数 |
| `/api/demo/tt 命中了哪条路由？` | 智能问答：模型调 `ROUTE_QUERY`，回答命中的路由事实 |
| `为什么 /api/demo/tt 调用失败？` | 智能问答：模型自行决定查哪几项（例如路由 → 实例 → 指标 → 追踪）并组织回答；识别出对象时按对象聚合成事件 |
| `你能做什么？` | 智能问答：模型回答当前真实能力清单（路由 / 实例 / 网关指标 / 追踪 / 配置 / 注册事件 / 历史日志 / 运维知识） |
| `你好` / 闲聊 | 智能问答：不查任何数据，直接回答；不会反问「请给出请求路径」 |
| `把 order-03 摘掉` | 能力边界：当前受控变更只支持版本权重调整，不支持摘实例；模型可查询事实并说明限制 |
| `把 order-api 的 v2 流量占比改为 20%` | 查询路由并登记待审批权重变更；必须由当前用户人工批准后才执行 |
| `每天 9 点自动巡检并发邮件` | 能力边界：不接入调度与通知，如实说明未开放 |

`planning`（轮数 / 能力调用次数 / 单轮步数）上限见 `configuration-reference`；触顶时任务会把限制写进
`limitations` 并如实上报未执行的步骤，不会假装查完。

### 工作台聚合视图

`GET /api/agent/sessions/{sessionId}/workspace?limit=20` 一次返回
`{"session":...,"messages":[...],"incidents":[...],"tasks":[...],"activeIncident":...}`，省掉前端为每个任务各发一次请求。
`limit` 只约束任务条数（默认 20，上限 100），`tasks` 按创建时间倒序；完整任务详情仍由 `GET /api/agent/tasks/{taskId}` 按需取。
会话不属于当前用户时回 `404`。

### 上下文与追问

同一个会话里的后续消息不是独立问题：编排层会带上**最近 N 条消息**（`rover.agent.context.recent-message-limit` 配置，
默认 8）+ **当前事件上下文** + **当前结构化调查对象** + **该事件的关键证据**，因此「为什么没有实例？」「那昨天呢？」
「只看刚才那个服务」这类追问能落在同一事件上。事件复用规则是**目标一致就沿用当前事件**（本轮显式给出时间范围时，
顺带更新该事件的时间范围）；只有解析出明确的不同对象时才另开事件并把它设为当前事件。解析不出新对象时，
沿用当前事件的目标属于会话连续性，不算猜测；确实没有可继承目标时任务停在 `WAITING_INPUT` 等用户补充信息，
这一轮不产生事件、也不发起调查。
事件上的 `summary` 与 `status` 是「最近一轮结论」的聚合口径：有新调查挂上来即转 `INVESTIGATING`，出结论即转 `RESOLVED` 并更新摘要。

`message` 为空或超过 1000 字回 `400`。`GET /api/agent/tasks/{taskId}` 只返回属于当前用户的记录，否则回 `404`。

### 用户身份

`userId` 一律取自后端认证上下文（`Authentication.getName()`），也就是登录账号；请求体里没有也不接受
`userId` 字段，前端提交同名 JSON 字段会被忽略。会话、任务与事件的查询都按该身份过滤，默认用户只能看到自己的记录。

### 事件接入（告警 → 自动调查）

`POST /api/agent/events/ingest` 是给监控系统用的机器入口：把一条告警转成「哪条路由 + 什么时间窗 + 怀疑什么」，
Admin 为它独立开会话、记一笔 `ALERT` 来源的事件，并复用与人工提问完全相同的取数链路开展调查。

| 字段 | 必填 | 说明 |
| --- | --- | --- |
| `Idempotency-Key` 请求头 | 是 | 来源生成的投递 ID；同来源下需唯一，重试必须复用 |
| `path` | 是 | 要排查的路由前缀，例如 `/api/demo/tt`；缺失或空白回 `400` |
| `alertKey` | 是 | 告警规则/指纹，标识 firing 与 resolved 属于同一轮生命周期 |
| `state` | 是 | `FIRING` 创建调查，`RESOLVED` 关闭本轮并取消仍在运行的调查 |
| `message` | 否 | 告警文本（含现象与怀疑点） |
| `fromMillis` / `toMillis` | 否 | 观测窗口（毫秒时间戳）；两者必须成对给出，只给一个回 `400` |

- 首次 `FIRING` 响应 `202` + 受理结果；相同投递重试响应 `200` 并返回原任务。相同 delivery ID 内容不同或活动告警键参数冲突返回 `409`。`RESOLVED` 响应 `202`，不创建新调查。
- 投递回执保留 90 天；告警生命周期记录持续保留。需要登录，来源由认证上下文决定；载荷中的身份字段不能改变归属。
- 告警各开独立会话，默认归属认证调用者。`ROVER_AGENT_ALERT_OWNER`（`rover.agent.alerts.owner-user-id`）
  可将新告警映射到一个现有处理账号；`Incident.triggeredBy` 独立保留原来源，工作台展示二者。
  只有处理账号能轮询详情、订阅 SSE、打开工作台和继续提问；配置了不同处理账号时，来源账号仍能提交，读取这些资源返回 `404`。
  这是单账号过渡映射，团队队列和 RBAC 尚未实现。历史事件来源未知时为 null，旧无归属会话不会自动重新分配。
- 指定窗口贯穿日志、追踪/事件筛选和规则；当前路由/实例/配置只作参考，实时指标不能回溯该范围。
  没有窗口内样本不代表没有故障。证据元数据说明请求窗口及 `temporalScope`，详见 [Ops Agent](ops-agent.zh-CN.md)。
- Agent 不会主动去监控源头拉取：主动巡检（定时自巡检、自建 `INSPECTION` 事件）尚未实现，这一步仍由监控系统推送。

```bash
curl -s -X POST -b "$jar" -H "X-XSRF-TOKEN: $token" -H "Idempotency-Key: monitor-delivery-123" -H "Content-Type: application/json" \
  -d '{"path":"/api/demo/tt","alertKey":"orders-5xx","state":"FIRING","message":"5xx 突增多","fromMillis":1735689600000,"toMillis":1735776000000}' \
  "http://127.0.0.1:9090/api/agent/events/ingest"
```

### 调用示例

```bash
# 新建会话
sessionId=$(curl -s -b "$jar" -H "X-XSRF-TOKEN: $token" -H "Content-Type: application/json" \
  -d '{}' http://127.0.0.1:9090/api/agent/sessions | sed -E 's/.*"sessionId":"([^"]*)".*/\1/')

# 提问（自然语言）；202 返回 {"sessionId":...,"taskId":...,"status":"PENDING"}
taskId=$(curl -s -b "$jar" -H "X-XSRF-TOKEN: $token" -H "Content-Type: application/json" \
  -d '{"message":"为什么 /api/demo/tt 调用失败？"}' \
  "http://127.0.0.1:9090/api/agent/sessions/$sessionId/messages" | sed -E 's/.*"taskId":"([^"]*)".*/\1/')

# 追问（沿用当前事件，可手工指定时间范围）
curl -s -b "$jar" -H "X-XSRF-TOKEN: $token" -H "Content-Type: application/json" \
  -d '{"message":"那昨天呢？","fromMillis":1735689600000,"toMillis":1735776000000}' \
  "http://127.0.0.1:9090/api/agent/sessions/$sessionId/messages"

# 工作台聚合 / 任务详情 / 任务事件流
curl -s -b "$jar" "http://127.0.0.1:9090/api/agent/sessions/$sessionId/workspace"
curl -s -b "$jar" "http://127.0.0.1:9090/api/agent/tasks/<taskId>"
curl -N -b "$jar" "http://127.0.0.1:9090/api/agent/tasks/<taskId>/events"
```

## 请求示例

以下示例假定已按下文「鉴权、会话与 CSRF」登录，得到 `$jar`（Cookie 文件）与登录后重新读取的 `$token`。

读取仪表盘的 1 分钟窗口：

```bash
curl -b "$jar" "http://127.0.0.1:9090/api/live?range=60"
```

新增或更新路由：

```bash
revision=$(curl -s -b "$jar" http://127.0.0.1:9090/api/routes | sed -E 's/.*"revision":([0-9]+).*/\1/')
operationId="manual-$(date +%s)-$RANDOM-$RANDOM"
curl -X POST "http://127.0.0.1:9090/api/routes" \
  -b "$jar" -H "X-XSRF-TOKEN: $token" -H "Content-Type: application/json" \
  -d "{\"revision\":$revision,\"operationId\":\"$operationId\",\"id\":\"demo-api\",\"businessPrefix\":\"/api\",\"targets\":[{\"serviceName\":\"demo-service\",\"weight\":100}],\"stripPrefix\":\"\"}"
```

更新配置：

```bash
curl -X POST "http://127.0.0.1:9090/api/configs" \
  -b "$jar" -H "X-XSRF-TOKEN: $token" -H "Content-Type: application/json" \
  -d '{"component":"gateway","key":"gateway.trace.sampleRate","value":"1"}'
```

新增/更新、调权重和回滚必须带读取时的 `revision`。新操作使用新 `operationId`，超时后用原 ID 查询；
POST 不传操作号时 Admin 代为生成。删除接口需要前缀与 revision，操作号当前由 Admin 生成。

路由请求体字段应与 Gateway 的路由模型一致；配置更新的 `component` 只能是 `gateway` 或 `nameserver`，`key` 和 `value` 会由下游组件再次校验。`gateway.loadbalance.strategy` 属于启动/插件装配配置，不通过 Admin API 修改。

## 鉴权、会话与 CSRF

- 免登录路径：`/login.html`、`POST /login`、`/api/auth/status`，静态资源 `/css/**`、`/js/**`、`/vendor/**`、`/images/**`、`/favicon.svg`、`/favicon.ico`、`/error`，以及 Actuator 探活与指标端点 `/actuator/health`、`/actuator/health/**`、`/actuator/prometheus`（其余 Actuator 端点须登录）。
- 未登录时的差别：`/api/*` 回 `401` 与 `{"code":401,"message":"请先登录控制台"}`；页面请求 302 到 `/login.html`。
- `GET /api/auth/status` 返回 `authEnabled`、`authenticated`、`username`、`permissions`、`writesStopped`、`usingDefaultPassword`、`csrfToken`、`csrfHeaderName`、`csrfParameterName` 与 `sessionTimeoutSeconds`。
- 写请求（`POST` / `PUT` / `PATCH` / `DELETE`）必须带 CSRF 头 `X-XSRF-TOKEN`，令牌取自 `XSRF-TOKEN` cookie（`GET /api/auth/status` 会顺手把 cookie 铺上，也可直接读该接口的 `csrfToken` 字段）；缺失或不匹配回 `403`。
- 登录成功后 Spring Security 会**轮换** CSRF 令牌，因此调用方每次写请求都应从 cookie 现读令牌，不要缓存。
- 初始口令与自助改密：`admin_user` 为空时，Admin 优先使用 `rover.admin.bootstrap-password`（`ROVER_ADMIN_BOOTSTRAP_PASSWORD`，配置时须至少 12 位）播种 `admin` 账号，未配置时回退默认弱口令 `admin`（此时 `/api/auth/status` 返回 `usingDefaultPassword: true`）。已登录用户可调用 `POST /api/auth/password` 提交 `{"currentPassword":"...","newPassword":"..."}` 自助改密（新口令 12~256 字符，不能为 `admin` 或与当前口令相同），成功后立即轮换 Session ID 并落 `PASSWORD_CHANGED` 审计。
- 登录防爆破限流（`LoginRateLimiter`）：按「来源 IP + 规范化用户名」在滑动窗口内计数（默认 5 分钟内失败 10 次触发锁定）。普通登录失败统一 302 到 `/login.html?error=1`（不区分账号不存在或口令错误）；达到锁定阈值后 `POST /login` 直接 302 到 `/login.html?locked=1` 直至窗口过期。
- 响应安全头与开放重定向防护：控制台响应默认附加 `X-Frame-Options: DENY`、`X-Content-Type-Options: nosniff`、`Referrer-Policy: no-referrer` 与 `Content-Security-Policy`（含 `default-src 'self'`、`frame-ancestors 'none'`、`base-uri 'self'`、`form-action 'self'`）。登录后的 `redirect` 参数仅接受单斜杠开头的站内相对路径，拒绝 `//`、反斜杠 `\`（防 WHATWG URL `/\evil.com` 绕过）与控制字符。
- 会话 cookie 名为 `ROVERADMIN_SESSION`（HttpOnly、SameSite=Strict），超时取 `server.servlet.session.timeout`（默认 30 分钟，以 `GET /api/auth/status` 的 `sessionTimeoutSeconds` 为准）；登录成功会更换 session id。
- 登出只认 `POST /api/logout`：GET 登出无法被 CSRF 保护，恶意页面可以借浏览器把操作者踢下线。
- SSE 接口 `GET /api/agent/tasks/{taskId}/events` 未登录同样回 `401`。浏览器 `EventSource` 无法附加自定义请求头，
  它只靠会话 Cookie 鉴权；该接口是 GET，不需要 CSRF 头，登出后连接随会话失效。

带登录态的脚本调用：

```bash
jar=$(mktemp)
token=$(curl -s -c "$jar" http://127.0.0.1:9090/api/auth/status | sed -E 's/.*"csrfToken"[[:space:]]*:[[:space:]]*"([^"]*)".*/\1/')
curl -s -b "$jar" -c "$jar" -o /dev/null -w '%{http_code}\n' \
  -d "username=admin&password=你的口令&_csrf=$token" http://127.0.0.1:9090/login
# 登录后令牌被轮换，写请求前重新读一次
token=$(curl -s -b "$jar" -c "$jar" http://127.0.0.1:9090/api/auth/status | sed -E 's/.*"csrfToken"[[:space:]]*:[[:space:]]*"([^"]*)".*/\1/')
curl -s -b "$jar" -H "X-XSRF-TOKEN: $token" http://127.0.0.1:9090/api/model/config
```

订阅某任务的事件流（`-N` 关闭 curl 缓冲，才能看到分块实时到达；未登录时这里会直接回 `401`）：

```bash
curl -N -b "$jar" "http://127.0.0.1:9090/api/agent/tasks/<taskId>/events"
```

## 受控变更接口

变更只能由 Agent 对话中的提案工具创建，人工接口负责查看和处置。当前唯一类型是版本权重调整，
不支持摘实例、删除路由、重启进程或任意配置修改。用户身份取自登录上下文，所有 POST 操作都需要 CSRF 令牌。

| 操作 | 允许的状态 | 行为 |
| --- | --- | --- |
| `approve` / `reject` | `PENDING_APPROVAL` | 批准后执行，或拒绝且不提交写请求 |
| `rollback` | `SUCCESS` | 预检当前权重，再补偿到变更前值；不会覆盖后续人工修改 |
| `resolve` | `UNCERTAIN` | 使用原 operationId 确认结果，禁止用新 ID 盲目重提 |

处置接口返回 `200` 和最新变更记录；`SUCCESS` / `ROLLED_BACK` 表示提交与回读一致，
失败或结果未知也会在记录状态里明确表达。同步批准/回滚会等待预检、提交与回读；`200` 本身不等于变更成功。
不存在或不属于当前用户时返回 `404`，不允许的状态或并发处置冲突返回 `409`。

主要字段：`actionId`、`sessionId`、`taskId`、`type`、`status`、`routeId`、`serviceName`、`group`、
`beforeWeight` / `desiredWeight`、`requestedValue` / `requestedUnit`、`beforeTrafficPercent` / `desiredTrafficPercent`、
`expectedRevision` / `appliedRevision`、`applyOperationId` / `rollbackOperationId`、`preview`、`impact`、`errorMessage`、
审批人与时间戳。操作细节见 [Ops Agent：受控变更](./ops-agent.zh-CN.md)。

## 模型配置接口

`GET /api/model/config` 返回当前配置、生效状态与预设：

| 字段 | 说明 |
| --- | --- |
| `enabled` / `baseUrl` / `model` / `timeoutSeconds` | 当前保存的配置值；超时收敛在 1~300 秒 |
| `source` | `FILE`（页面保存过）、`ENV`（环境变量播种，尚无配置文件）、`NONE`（未配置） |
| `configured` | 启用且地址与模型名都不为空，表示"配过" |
| `available` | 已构建出可用的模型客户端，表示"当前可用"；与 `configured` 是两件事 |
| `applied` | 已生效的配置与当前保存的配置是否一致；`false` 表示需重新保存 |
| `description` / `buildId` / `appliedAt` / `lastError` | 生效模型描述、生效版本号、生效时间、最近一次错误 |
| `apiKeyMasked` | 只可能是 `******` 或空串；明文与密文都不会出现在任何响应里 |
| `apiKeyReadable` / `masterKeyState` | 密钥能否解密；`masterKeyState` 为 `MISMATCH` 时需要在页面上重新填写密钥 |
| `configFile` | 配置文件绝对路径，便于备份与排障 |
| `vendor` / `vendors` | 当前厂商及后台映射清单：`deepseek`、`zhipu`、`custom`，含地址、主模型与快速模型 |
| `fastConfigured` / `fastBaseUrl` / `fastModel` / `fastApiKeyMasked` | 可选快速模型及密钥掩码；未配置时回退主模型 |
| `presets` / `fastPresets` | 兼容旧调用方的模型预设；当前页面使用 `vendors` |

`POST /api/model/config` 接受 `enabled`、`vendor`、`apiKey`、`clearApiKey` 与 `timeoutSeconds`。
`vendor=deepseek|zhipu` 时地址与模型由后台映射；`vendor=custom` 时可填 `baseUrl`、`model` 及可选
`fastBaseUrl`、`fastModel`、`fastApiKey`、`clearFastApiKey`。不传 vendor 的旧调用仍可按提交地址推断厂商。

- 不带 `apiKey` 字段、或传 `******`：保留已存密钥。传空字符串或 `"clearApiKey":true` 会清除；控制台留空时不发送该字段，以保留已存密钥。
- `enabled=false` 只停用模型能力，配置仍保留；启用时 `baseUrl` 与 `model` 都不能为空，地址须以 `http://` 或 `https://` 开头。
- 保存成功后新客户端立即生效，同时返回 `message`（"模型配置已生效，无需重启 Admin"或"已保存，但当前不可用"）。

`POST /api/model/test` 与 `POST /api/model/verify` 都返回 `ok`、`latencyMs`（毫秒，失败为 -1）、`errorCode`、
`message`、`model`、`baseUrlHost`，verify 另带 `buildId` 与 `appliedAt`。`errorCode` 取值：`AUTH`、`PERMISSION`、
`QUOTA`、`MODEL_NOT_FOUND`、`BAD_REQUEST`、`NETWORK`、`SERVER`、`TIMEOUT`、`UNKNOWN`，以及 verify 专用的
`NOT_CONFIGURED`、`UNAVAILABLE`。两者区别：test 用请求体里的候选值探活、不落盘、不影响当前生效配置；verify
对当前已生效的配置再跑一次，用来证明"生效的正是这次保存的配置"。

## 响应与错误

- 成功响应为 JSON。配置更新至少返回 `component`、`key` 和 `message`，部分配置会附带 `payload`。
- 未登录访问 `/api/*` 回 `401` + `{"code":401,"message":"请先登录控制台"}`；写请求缺 CSRF 头回 `403`；触发登录防爆破锁定时 `POST /login` 302 重定向到 `/login.html?locked=1`；Agent 任务容量或队列已满时 `POST /api/agent/sessions/{sessionId}/messages` 回 `429`（`TASK_BUSY`）。
- 下游组件返回客户端错误时，Admin 原样透传状态码与原始 `message`（例如路由版本冲突仍是 `409`，文案来自下游）；
  只有完全拿不到下游响应（连接失败或超时）才回 `502` + 通用文案，并记一条 WARN 日志。
- 指标聚合接口在旧版本组件缺少指标端点时，会返回包含 `error` 的结构化 JSON，而不是让整个仪表盘崩溃。
- 避免把 `X-Rover-Admin-Token`、协议 token、Cookie 或完整请求体写入日志。

## 轻量调用建议

- `/api/live` 只在仪表盘可见时按约 1 秒轮询；后台标签页和其他页面不持续请求此接口。
- `/api/metrics` 与 `/api/metrics/routes` 在指标诊断页可见时约每 10 秒刷新；全局使用 Gateway 配置窗口，路由可选 60/300 秒。
- `/api/overview` 适合低频探活，避免把它当作高频监控采集接口。
- `/api/traces` 的数据量受 Gateway 采样率和环形缓冲限制；排查慢请求时优先使用 `slow=1`，避免长期打开全量采样。
- 写接口成功后再刷新列表，避免重复提交同一个配置或路由变更。

Admin API 是同版本控制面接口。客户端只应依赖本文列出的路径、参数和字段，避免依赖未文档化的聚合内部字段；升级 Gateway、Nameserver 和 Admin 时应保持同一版本。
