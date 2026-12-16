# Rover-Admin 使用手册

[Admin API](./admin-api.zh-CN.md) · [文档索引](./README.md)

Rover-Admin 是可选的同源静态控制台。它不保存 Gateway 或 Nameserver 的业务配置，主要通过管理 API 读取快照，
并把路由和运行时配置更新转发给组件。

## 启动

```bash
mvn -pl rover-admin spring-boot:run
```

默认地址：`http://127.0.0.1:9090/`。生产环境请复制 `rover-admin/src/main/resources/application.yml` 到受保护的外部配置，设置 Gateway、Nameserver 管理地址、非空 `rover.admin.admin-token` 与 `rover.admin.bootstrap-password`（或在首次登录后立即改密）；如需从默认嵌入式 SQLite 切换到 MySQL / PostgreSQL，一并配置 `rover.admin.storage.*`。

控制台采用全新 framed-sheet 控制面板布局，侧栏按「观测与诊断」「流量与治理」「智能与系统」三组收口。

## 页面

| 页面 | 用途 |
| --- | --- |
| 仪表盘 | 瞬时与近窗 QPS、延迟、状态码、在途请求、JVM/Nameserver 概览、SRE 安全姿态横幅、实时暂停/继续与快捷入口 |
| 指标诊断 | Gateway 全量快照，以及路由下的版本和上游实例观测 |
| 请求追踪 | 查看 Gateway 已采样的请求时间线并按条件筛选 |
| 最近事件 | 按类型与服务筛选注册、注销、推送和剔除事件 |
| 路由管理 | Radix Tree 多维路由编辑、灰度权重、路由插件编排抽屉、实例隔离与关键字搜索 |
| 插件中心（`plugins`） | 已注册路由插件目录与执行优先级管线、来源筛选（`BUILTIN`/`SPI`/`CUSTOM`）、挂载路由直达与可复用 `pluginConfigs` 模板热更新 |
| 实例管理 | 查看 Nameserver 注册实例、搜索与「仅看不健康」筛选，以及 `curl` / Python / Node.js / Go 多语言 SDK 接入引导 |
| Agent 工作台 | 三栏工作台：左侧会话搜索/行内重命名/受保护删除、中间多轮对话与基于真实路由/服务的动态提示词、右侧标签化 Inspector（调查 / 接管 / 自动策略，展示真实 `storageType`） |
| 配置管理 | 修改支持热更新的 Gateway/Nameserver 配置 |
| 模型配置 | 选择厂商、配置密钥或自定义模型，保存后立即生效 |

Agent 工作台采用三栏布局：左侧会话栏按「今天 / 昨天 / 更早」分组，支持**会话搜索**、**行内重命名**（`PATCH /api/agent/sessions/{sessionId}`，1~60 字符）和**受保护删除**（`DELETE /api/agent/sessions/{sessionId}`，存在在跑任务或未决/未核验变更时拒绝删除）；中间对话区在空态基于当前 Gateway 真实路由与注册服务生成**动态提示词卡片**，主输入框只需用自然语言描述问题（如「为什么 /api/demo/tt 调用失败？」），「高级上下文」折叠区可手工指定 route / service / instance 与时间范围；右侧采用**标签化 Inspector**（「调查」展示当前事件上下文、证据与变更卡；「接管」展示真实 `storageType`（`SQLITE` / `MYSQL` / `POSTGRESQL` / `H2` / `MEMORY`）、Schema 版本、紧急停写/双人恢复审批与对账队列；「自动策略」管理预授权策略与影子认证）。

同一个会话里的后续提问会作为追问落在当前事件上（「为什么没有实例？」「那昨天呢？」），
目标发生变化时才另开事件。会话、消息、事件、任务、步骤与证据都写在配置的记录库里（`rover.admin.storage.*`，默认嵌入式 SQLite WAL `./rover-logs/rover.db`，支持无缝切换 `mysql` / `postgresql` / `h2`；`rover.admin.log-store-path` 兼容旧版路径配置），**重启后还在**：历史会话可以直接打开回看，
接着追问会沿用当时的事件。重启时仍在执行的任务会被标成「已中断」并写明最近的安全恢复点，
已经取到的步骤与证据照旧可查，不会变成一片空白。仅当未配置任何持久化路径或 URL 时才退回内存实现（生产模式禁止内存回退）。

人工对话需要可用模型；未配置或不可用时会明确提示，不编造诊断。告警调查链仍可使用规则诊断，保留步骤、证据与局限说明。首次启动可用以下环境变量配置模型：

| 变量 | 取值 |
| --- | --- |
| `ROVER_AGENT_MODEL_CHAT` | `openai` |
| `ROVER_AGENT_API_KEY` | 所选 OpenAI 兼容服务的密钥 |
| `ROVER_AGENT_BASE_URL` | 服务地址；该服务要求时需带 `/v1` |
| `ROVER_AGENT_MODEL` | 该服务支持且支持工具调用的模型名 |

这些环境变量现在只作为**首次启动播种**：仅在还没有模型配置文件时生效。在「模型配置」页保存过一次之后就以文件为准，
再改这些环境变量也不会覆盖文件。既有启动方式仍然可用，不算失效；长期使用建议改用「模型配置」页（见下文）。

密钥不要写入仓库。会话、调查事件和证据写入记录库，被证据确认的根因按路由或服务记在 `resource_note`；Nameserver 最近注册事件仍是内存快照。诊断只读管理快照，不向业务路径发请求。对话还可提议版本权重调整，只有人工批准后才由执行器提交，并回读验证；其他写操作尚不支持。

配置模型后，答案会边生成边写进回答气泡（控制台用 SSE 订阅增量；连接断开不影响调查，页面轮询会把最终全文补齐）。
一次提问只有一条回答：步骤、计划、证据与假设收在气泡上方默认收起的过程条里，点「查看调查过程」展开。
调查跑完时结论会作为一条 Agent 回复落进会话，气泡优先显示模型解读（任务结果里的 `aiAnalysis`），
没有解读时退回规则结论；「已开始 / 已继续调查…」这类受理播报只留在过程里，不再占着答案的位置。

## 首次登录与安全加固

打开控制台会先停在登录页。账号存储在记录库同一份数据库的 `admin_user` 表里（默认嵌入式 SQLite WAL，路径 `./rover-logs/rover.db`，支持通过 `rover.admin.storage.*` 切换 `mysql` / `postgresql`（别名 `pg`） / `h2`）。只有 `admin_user` 表还是空的时候才会播种默认账号 `admin`：若配置了 `rover.admin.bootstrap-password`（`ROVER_ADMIN_BOOTSTRAP_PASSWORD`，至少 12 位）则以此为初始口令，否则回退为默认口令 `admin`。库里已经有账号时，重启不会把口令改回去。

当控制台仍在使用默认弱口令 `admin` 时，仪表盘顶部会展示高风险 **SRE 安全姿态横幅**（依据 `/api/auth/status` 的 `usingDefaultPassword` 字段），并提供一键入口打开**自助改密弹窗**（也可随时点击左侧栏底部的「改密」按钮进入）。提交后调用 `POST /api/auth/password`（新口令 12~256 字符，禁止与默认口令或当前口令相同），修改成功后立即轮换 Session ID 并记录审计日志。

其他安全行为：

- 登录页：`/login.html`；会话 Cookie 为 `ROVERADMIN_SESSION`（`HttpOnly`、`SameSite=Strict`），会话超时默认 30 分钟。
- 登出只认 `POST /api/logout`（GET 登出无法被 CSRF 保护，故不支持）。
- 登录防爆破限流（`LoginRateLimiter`）：按「来源 IP + 规范化用户名」在 5 分钟滑动窗口内累计失败次数（默认 10 次触发锁定），锁定期间 `POST /login` 直接 302 重定向到 `/login.html?locked=1`。
- 响应安全头与开放重定向防护：响应统一输出 `X-Frame-Options: DENY`、`X-Content-Type-Options: nosniff`、`Referrer-Policy: no-referrer` 与 `Content-Security-Policy`（含 `frame-ancestors 'none'`、`default-src 'self'` 等），并拦截登录后 `redirect` 参数中的 `//` 与反斜杠 `\` 绕过。

Windows 上没有 POSIX 文件权限，可用下面命令去掉继承权限并只授予当前用户，加固模型配置文件：

```
icacls "<file>" /inheritance:r /grant:r "%USERNAME%:F"
```

## Agent 接口与执行限制

人工提问使用 `POST /api/agent/sessions/{sessionId}/messages`，会话重命名与删除使用 `PATCH/DELETE /api/agent/sessions/{sessionId}`；任务详情、SSE、取消和告警接入等契约见
[Admin API](./admin-api.zh-CN.md)。待审批变更只支持版本权重调整：先核对改前/改后与影响，再人工批准或拒绝。
批准后同步预检、提交与回读；成功后可补偿回滚。结果未知时先确认原操作结果，不能盲目重复批准。

每个任务共用模型调用、Token、总时限和重复工具结果预算，默认分别为 20 次模型调用、每次 4096 输出 Token、
累计 100000 Token、**300 秒**（`rover.agent.limits.task-timeout-seconds`），以及同一工具参数连续 3 次相同结果。预算耗尽会停止任务并保留已收集证据；
完整配置项见 [配置项参考](./configuration-reference.zh-CN.md)。

## 模型配置

入口是控制台左侧导航「模型配置」。选择 DeepSeek 或智谱后，服务地址、主模型和快速模型由后台映射，只需填写密钥与超时。选择「自定义 / 本地」时可填写服务地址、主模型和可选快速模型。

四个按钮：

- **保存并生效**：保存配置并立即替换客户端，**无需重启 Admin**。
- **测试连接（不保存）**：用表单当前候选值探活，不落盘、不影响已生效配置，固定 8 秒超时。
- **验证已生效配置**：对当前已生效的配置再跑一次连接测试。
- **清除已存密钥**：清除已保存的 API Key。

密钥处理：API Key 留空 = 不改动已存密钥；只有点「清除已存密钥」或在保存时传 `clearApiKey:true` 才会清除。

**如何证明不重启即生效**：保存后「生效状态」卡的"生效版本 #N"与"生效时间"会变化；也可以调用 `POST /api/model/verify`
拿到 `buildId`，确认生效的正是刚保存的配置。构建失败时会保留上一个可用客户端，并在 `lastError` 里给出原因。

存储与备份：

- 模型配置文件（`ROVER_ADMIN_MODEL_CONFIG_FILE`，默认工作目录下的 `config/admin-model.properties`）保存非密钥字段，
  其中 `api-key-enc` 是 AES-256-GCM 密文。它和 Gateway / Nameserver 的本地运行时配置放在同一个 `config/` 目录里，
  随项目一起维护与备份；整个 `config/` 已在 `.gitignore` 中，文件缺失时启动会自动创建一个空配置。
- 主密钥文件（`ROVER_ADMIN_MASTER_KEY_FILE`，默认与模型配置文件同级的 `master.key`）在首次加密时自动生成。
- 密钥与主密钥文件必须**分开备份**：放在一起等于没加密。
- Windows 上没有 POSIX 文件权限，机密性来自 AES-GCM 加密而不是文件模式；建议用
  `icacls "<file>" /inheritance:r /grant:r "%USERNAME%:F"` 加固（启动日志会打印两条加固命令）。

| 变量 | 默认值 | 含义 |
| --- | --- | --- |
| `ROVER_ADMIN_MODEL_CONFIG_FILE` | 工作目录下 `config/admin-model.properties` | 模型配置文件路径 |
| `ROVER_ADMIN_MASTER_KEY` | 空 | base64 解出 32 字节则直接用作 AES 密钥，否则按口令用 PBKDF2-HMAC-SHA256（65536 轮）派生 |
| `ROVER_ADMIN_MASTER_KEY_FILE` | 与配置文件同级的 `master.key` | 主密钥文件；首次加密时自动生成 32 字节随机主密钥并落盘 |

内置厂商映射（以页面从后台读取的值为准）：

| 厂商 | 服务地址 | 主模型 | 快速模型 |
| --- | --- | --- | --- |
| DeepSeek | `https://api.deepseek.com` | `deepseek-chat` | 未单独配置，复用主模型 |
| 智谱 GLM | `https://open.bigmodel.cn/api/paas/v4` | `glm-4.6` | `glm-4-flash` |
| 自定义 / 本地 | 手工填写 | 手工填写 | 可选，未配置时回退主模型 |

快速模型用于目标解析和调查规划，主模型用于对话与解读。自定义模式也支持无鉴权的本地 Ollama / vLLM。
支持思考的智谱和 DeepSeek 模型通过可解析 `reasoning_content` 的客户端接入；有思考增量时工作台显示「深度思考」。
厂商预设不会因手填模型名改变；需要其他模型时使用自定义模式。

页面还包含三张状态卡：生效状态、连接测试、效果验证。

## 页面速览

下面的截图采集自真实运行的本地 Nameserver、Gateway、Admin 与演示后端。指标和追踪来自实际 HTTP 模拟请求，
包含正常、慢请求和错误响应；它们不是生产流量，也不代表固定的默认数据量。Agent 和模型页展示未配置外部模型的真实状态。

### 1. 仪表盘：先看流量，再看资源

![Admin 仪表盘概览](images/admin/01-dashboard-overview.jpg)

仪表盘把数据分成三层：

- **瞬时**：上一整秒完成的请求、在途请求和当前连接数；空闲时显示 0 是正常的。
- **近窗**：最近 1 分钟或 5 分钟的 QPS、延迟、状态码、路由 Top 和错误。
- **累计/进程**：JVM 堆、CPU、线程、GC、运行时长和进程号。

QPS 曲线的纵轴会按实际峰值自动调整，它不是 Gateway 的容量上限。状态码图用于区分正常响应、客户端问题和 Gateway / 上游问题。顶栏支持**实时暂停/继续**（冻结图表便于排查毛刺），仪表盘顶部还内置 **SRE 安全姿态横幅**，自动提示默认弱口令（带一键改密弹窗）、生产停写状态、Gateway/Nameserver 未配 `adminToken`、Nameserver HTTP Client API 未配协议 token 及不健康注册实例（带一键跳转筛选）。

![Admin 仪表盘进程与环境](images/admin/02-dashboard-process.jpg)

进程区域适合排查“请求变慢但错误率不高”的情况：观察堆使用、老年代、CPU、线程和 GC 是否持续上升；环境区域则确认
Gateway 端口、发现模式、负载均衡策略、Nameserver 端口和心跳超时。

### 2. 请求追踪：定位慢在哪里

![请求追踪列表](images/admin/03-traces-list.jpg)

请求追踪只显示 Gateway 已采样的请求。可以按 `traceId`、路径或“只看慢请求”过滤。采样率越高，观测越完整，但对
Gateway 的记录和内存开销也越大。

![请求追踪阶段详情](images/admin/04-traces-detail.jpg)

点击一行会展开阶段耗时：接收/解码、Filter 链、路由匹配、服务发现、负载均衡、上游处理和响应写回。通常应先看占比最高
的阶段；上游处理占比高，优先检查后端服务，而不是先调 Gateway。

### 3. 路由管理：修改请求如何到达服务

![路由列表](images/admin/05-routes-list.jpg)

路由列表支持关键字搜索（按路由 ID、前缀、域名、HTTP 方法、目标服务/分组、静态地址、模板 ID 或已挂载插件筛选），展示 `businessPrefix` 及 Radix 元信息标签（`P<priority>`、HTTP 方法、Host 规则）、版本目标及其权重、静态目标、`stripPrefix` 与插件编排摘要。保存后会请求 Gateway 热更新并落盘；修改前应确认前缀不会与其他路由重叠。

![路由编辑抽屉](images/admin/06-route-editor.jpg)

编辑抽屉支持 Radix Tree 多维路由字段与上游目标配置：

- **Radix Tree 多维匹配字段**：`businessPrefix`（支持 `:param` 参数段与 `*wildcard` 通配符）、`hosts`（域名匹配，逗号分隔，支持 `*.svc.local` 通配域名）、`methods`（HTTP 方法多选，留空匹配全部）和 `priority`（显式优先级整数，数值越大越优先，留空默认 `0`）。路由上已有的 `conditions`、`requestTimeoutMillis`、`streamIdleTimeoutSeconds`、`pluginConfigId` 与 `plugins` 字段在抽屉保存时会自动保留，不会被覆盖清空。
- 动态发现时先选「注册中心」或「静态地址」。选注册中心填 `targets`，每项是 `{serviceName, group, weight}`：
  这里复用注册中心的 `group`（通用业务分组）作为灰度维度，`weight: 0` 表示暂停该版本而不删掉它；
  同一条路由的所有 target 必须同一个 `serviceName`。
- 选静态地址填 `targetUrl` / `targetUrls`。
- 整机是 `static` 时只填静态地址。
- 同一条路由不要 `targets` 和静态地址两套都留着。
- `stickyHeader` 可选，指定粘性选版本用的请求头（默认回退客户端 IP）。
- `stripPrefix` 决定转发给上游时是否移除匹配前缀。建议每条自己写，不要依赖全局 `rewrite.stripPrefix`。

保存前编辑器会先预览逐条差异（`ADDED` / `REMOVED` / `MODIFIED`）。每次保存都带上它读到的 `revision`；
如果别人先改了路由，Gateway 返回 `409`，页面会刷新到最新 `revision` 并要求重新保存，而不是静默覆盖。

点击路由行的「编排插件」按钮可打开独立的**路由插件抽屉**（调用 `PUT /api/routes/plugins`）：

- 可绑定可复用插件模板（`pluginConfigId`），并实时预览模板内继承/被行内覆盖的插件清单；
- 支持从 **12 个内置插件预设**（`mock-response`、`ip-restriction`、`waf`、`cors`、`fault-injection`、`key-auth`、`jwt-auth`、`ext-plugin-pre-req`、`rate-limit`、`header-rewrite`、`response-rewrite`、`traffic-mirror`）一键添加，也可输入自定义 SPI 插件名；
- 支持单个插件的 `_disabled` 临时停用开关、`_priority` 优先级覆盖，以及提交前的前端 JSON 语法校验与格式化；
- 遇到 `409` 版本冲突时自动刷新路由表与插件目录，防止覆盖并发修改；超时后按同一 `operationId` 自动回查对账。

### 3.0.1 插件中心（`plugins`）

从侧栏进入「插件中心」可查看 Gateway 已注册的全部路由插件（`GET /api/plugins`）并管理可复用插件组合模板（`GET/PUT /api/plugin-configs`）：

- **已注册插件目录**：顶部展示按默认优先级从小到大排列的执行管线，支持关键字搜索与来源筛选（`全部来源` / `BUILTIN` / `SPI` / `CUSTOM`），并列出每款插件已挂载的路由数量与一键跳转按钮。
- **可复用插件模板（`pluginConfigs`）**：支持新增、编辑与热更新公共插件组合（如 `CORS + 限流 + JWT 鉴权`），复用 12 款插件预设、`_disabled`/`_priority` 与前端 JSON 校验；保存后立即对所有引用该模板的路由生效。详见 [路由插件手册](./ROUTE_PLUGINS.zh-CN.md)。

### 3.1 指标诊断与版本指标

![全局指标诊断](images/admin/11-metrics-global.jpg)

![路由版本与上游实例诊断](images/admin/12-metrics-route.jpg)

从侧栏「指标诊断」、仪表盘入口或路由列表的「诊断」按钮进入。全局快照展示采样估计的 P95/P99、
全部已观测路由/上游以及累计拒绝和连接重试。全局使用网关配置的 `windowSeconds`，路由详情则独立选择 1m/5m。
全局耗时为网关端到端口径，实例耗时为上游往返口径。仅在页面可见时每 10 秒读取一次；刷新失败保留上次成功数据和
时间戳，并明确提示。采集关闭、没有样本、读取失败分别展示；缺失值和无请求时的耗时显示 `—`。

路由详情通过同源 `/api/metrics/routes` 获取。选择器包含已配置但没有流量的路由和历史已观测路由；
无 ID 的路由无法独立诊断。仪表盘展开的上游命中次数为启动以来累计值，窗口计数应在诊断详情查看。
实例行为空也可能是路由未知，不代表实例健康。P99 当前只提供全局维度。

对版本化路由，`GET /_manage/metrics/routes?routeId=..&range=60|300` 返回声明版本 `targets`、按版本聚合的
`byVersion`，以及核对「声明版本 vs 观测版本」的 `versionCheck`。版本指标复用「路由 × 实例」维度（每个转发过的
实例带上自己的 `group`），因此不新增第二套存储，仍遵守 5 分钟滑动窗口。

时间口径是**刻意混用**的：`windowRequests`、`status5xx`、`connectFail`、`timeout`、`avgMillis`、`p95Millis`、
`sampleSize`、`sufficient`、`errorRate` 是窗口口径；而 `noUpstreamRejects` / `circuitOpenRejects` 是路由维度的
**累计**拒绝计数。因此 `capacityProblem`（「该版本自启动以来出现过无实例 / 全熔断的 503」）只是保守信号，
不等于当前窗口一定有问题。窗口样本数低于 `sampleThreshold`（`5`）的版本不足以据此判定（`sufficient=false`）；
`p95Millis` 是版本内各实例 p95 的最大值（保守上界），不是版本真实的 p95。

### 4. 实例管理：确认 Nameserver 是否有可用后端

![实例管理](images/admin/07-instances.jpg)

实例页展示服务名、实例 ID、地址、分组、健康状态、临时实例、权重、最近心跳和空闲时间，支持关键字搜索（服务名、实例 ID、`host:port`、分组）、「仅看不健康」筛选与一键复制实例地址。页面还内置**多语言 HTTP SDK 接入引导**，按当前 Nameserver 管理端口、鉴权配置和样例服务动态生成 `curl`、Python、Node.js、Go 的注册/心跳/发现代码片段供一键复制。Gateway 找不到服务时，先在这里确认实例是否存在且健康，再检查路由和服务名是否一致。

### 5. 最近事件：看 Nameserver 发生过什么

![最近事件](images/admin/08-events.jpg)

事件列表是固定容量的环形缓冲，最多保留最近 200 条。筛选器固定包含注册、注销、心跳剔除、标记不健康和变更推送五类；没有
发生过的类型筛选后会显示 0 条。心跳和查询等高频操作只进入指标计数，不逐条写入事件列表，以免淹没生命周期事件。

### 6. 配置管理：只改明确支持热更新的项

![配置管理概览](images/admin/09-configs-overview.jpg)

配置页按 Gateway 和 Nameserver 展示。绿色“可热更新”表示保存后可以立即应用；修改后才会出现保存按钮，撤销可以恢复本次读取
到的值。Gateway 区域还包含默认关闭的本地限流：可选择令牌桶或滑动窗口、配额维度和阈值；它按单个 Gateway 实例计数，不能替代
需要跨实例一致性的业务限流。同一页还有默认关闭的进程内熔断：连续失败阈值、休息时间和 `recovery`（到期全开 / 只发一个探测）。
熔断按上游 `host:port` 计数，不跨 Gateway 共享。`gateway.retry.enabled` 打开后，连不上且请求还没发出去时换下一台，最多 1 次。

主动实现 `ConfigurablePlugin` 的插件会显示在 Gateway 配置中，和内置配置一样支持保存、撤销、校验与热更新；
只有当前已装配且主动声明配置项的插件会出现。没有实现该可选接口时，不出现插件配置项是正常状态，不代表插件未加载。

![配置管理详情](images/admin/10-configs-detail.jpg)

几个容易混淆的配置：

- `gateway.loadbalance.strategy` 属于启动/插件装配配置，不在 Admin 配置管理中修改；请在 `rover-gateway.yml` 中配置内置策略、SPI `name()` 或实现类全名，然后重启 Gateway。
- `gateway.trace.sampleRate` 才接受 `0~1` 的小数，`0` 表示只记录慢请求，`1` 表示全量记录。
- 指标窗口单位是秒，超时和健康检查配置通常是毫秒。

保存失败时避免连续重复提交；先看字段类型、取值范围和组件日志。Admin 只是管理面，最终校验和生效仍由 Gateway 或
Nameserver 完成。

### 7. Agent 工作台与模型配置

![Agent 工作台](images/admin/13-agent-workbench.jpg)

工作台持久保留会话、任务和调查上下文，支持会话搜索、行内重命名（`PATCH /api/agent/sessions/{sessionId}`）与受保护删除（`DELETE /api/agent/sessions/{sessionId}`），空态按当前真实路由与服务生成动态提示词，右侧以标签化 Inspector（「调查」「接管」「自动策略」）收口并展示真实 `storageType`（`SQLITE` / `MYSQL` / `POSTGRESQL` / `H2` / `MEMORY`）。未配置模型时会明确提示；配置可用模型后，对话可查询真实管理快照，也可登记待审批的版本权重变更。批准、拒绝、回滚和结果确认的边界见 [Admin API](./admin-api.zh-CN.md)。

![模型配置](images/admin/14-model-config.jpg)

厂商映射由后台提供，自定义模式可填写本地或其他兼容模型。截图展示独立演示配置中的厂商选择，尚未保存，未配置外部模型或密钥。

## 轻量使用原则

- 仪表盘可见时才请求实时数据；离开页面或切到后台标签会停止实时轮询。
- 非仪表盘页面只做低频探活和按页面读取，避免对 Gateway/Nameserver 产生观察流量。
- Admin 不直连业务服务，只调用组件管理口。
- 生产环境应限制 `9090` 的访问来源，避免把 Admin 暴露到公网。

## 常见操作

负载均衡策略请在 Gateway 配置文件里选择 `round_robin`、`random`、`weighted_round_robin`、`ip_hash`、`least_connections`，或填写插件 SPI `name()` / 实现类全名。
`gateway.trace.sampleRate` 才是可在 Admin 中热更新的 0~1 小数采样率。

保存失败时先查看具体字段错误，避免重复提交同一个无效值；失败不会代表组件已经应用了新配置。
