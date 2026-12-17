# Rover-Admin 使用手册

[Admin API](./admin-api.zh-CN.md) · [文档索引](./README.md)

Rover-Admin 是可选的同源静态控制台。它不保存 Gateway 或 Nameserver 的业务配置，主要通过管理 API 读取快照，
并把路由和运行时配置更新转发给组件。

## 启动

```bash
mvn -pl rover-admin spring-boot:run
```

默认地址：`http://127.0.0.1:9090/`。生产环境请复制 `rover-admin/src/main/resources/application.yml` 到受保护的外部配置，设置 Gateway、Nameserver 管理地址、非空 `rover.admin.admin-token` 与 `rover.admin.bootstrap-password`（或在首次登录后立即改密）；如需从默认嵌入式 SQLite 切换到 MySQL / PostgreSQL，一并配置 `rover.admin.storage.*`。

控制台采用 framed-sheet 轻量控制面板布局，聚焦纯粹的 Gateway 与 Nameserver 运维管理，侧栏按「观测与诊断」「流量与治理」「系统配置」分组。登录账号、遥测与诊断日志历史（`/api/logs`）、审计记录与多副本 HA 主备租约（`rover_cluster_leases`、`/api/cluster/lease`）统一落盘在配置的记录库中（`rover.admin.storage.*`，默认嵌入式 SQLite WAL `./rover-logs/rover.db`，支持无缝切换 `mysql` / `postgresql` / 兼容 `h2`；`rover.admin.log-store-path` 兼容旧版路径配置）。

## 页面

| 页面 | 用途 |
| --- | --- |
| 仪表盘 | 瞬时与近窗 QPS、延迟、状态码、在途请求、JVM/Nameserver 概览、SRE 安全姿态横幅、实时暂停/继续与快捷入口 |
| 指标诊断 | Gateway 全量快照，以及路由下的版本和上游实例观测 |
| 请求追踪 | 查看 Gateway 已采样的请求时间线并按条件筛选 |
| 最近事件 | 按类型与服务筛选注册、注销、推送和剔除事件 |
| 路由管理 | Radix Tree 多维路由编辑、灰度权重、路由插件编排抽屉、实例隔离与关键字搜索 |
| 插件中心（`plugins`） | 已注册路由插件目录（18 大内置插件）与执行优先级管线、来源筛选（`BUILTIN`/`SPI`/`CUSTOM`）、挂载路由直达与可复用 `pluginConfigs` 模板热更新 |
| 实例管理 | 查看 Nameserver 注册实例、搜索与「仅看不健康」筛选，以及 `curl` / Python / Node.js / Go 多语言 SDK 接入引导 |
| 配置管理 | 修改支持热更新的 Gateway/Nameserver 配置 |

## 首次登录与安全加固

打开控制台会先停在登录页。账号存储在记录库同一份数据库的 `admin_user` 表里（默认嵌入式 SQLite WAL，路径 `./rover-logs/rover.db`，支持通过 `rover.admin.storage.*` 切换 `mysql` / `postgresql`（别名 `pg`） / `h2`）。只有 `admin_user` 表还是空的时候才会播种默认账号 `admin`：若配置了 `rover.admin.bootstrap-password`（`ROVER_ADMIN_BOOTSTRAP_PASSWORD`，至少 12 位）则以此为初始口令，否则回退为默认口令 `admin`。库里已经有账号时，重启不会把口令改回去。

当控制台仍在使用默认弱口令 `admin` 时，仪表盘顶部会展示高风险 **SRE 安全姿态横幅**（依据 `/api/auth/status` 的 `usingDefaultPassword` 字段），并提供一键入口打开**自助改密弹窗**（也可随时点击左侧栏底部的「改密」按钮进入）。提交后调用 `POST /api/auth/password`（新口令 12~256 字符，禁止与默认口令或当前口令相同），修改成功后立即轮换 Session ID 并记录审计日志。

其他安全行为：

- 登录页：`/login.html`；会话 Cookie 为 `ROVERADMIN_SESSION`（`HttpOnly`、`SameSite=Strict`），会话超时默认 30 分钟。
- 登出只认 `POST /api/logout`（GET 登出无法被 CSRF 保护，故不支持）。
- 登录防爆破限流（`LoginRateLimiter`）：按「来源 IP + 规范化用户名」在 5 分钟滑动窗口内累计失败次数（默认 10 次触发锁定），锁定期间 `POST /login` 直接 302 重定向到 `/login.html?locked=1`。
- 响应安全头与开放重定向防护：响应统一输出 `X-Frame-Options: DENY`、`X-Content-Type-Options: nosniff`、`Referrer-Policy: no-referrer` 与 `Content-Security-Policy`（含 `frame-ancestors 'none'`、`default-src 'self'` 等），并拦截登录后 `redirect` 参数中的 `//` 与反斜杠 `\` 绕过。

## 集群主备租约（Admin HA）

当多副本 Admin 共享 MySQL 或 PostgreSQL 数据库（`rover.admin.storage.type=mysql|postgresql`）时，`JdbcDistributedLeaseManager` 通过 `rover_cluster_leases` 表协调主备选主与续租（`rover.cluster.lease.*`，默认租约名 `rover-admin-leader`，TTL 15 秒，续租间隔 5 秒）。可通过 `GET /api/cluster/lease` 查看当前 `nodeId`、`leader`、`ownerId`、防脑裂单调递增 `fencingToken` 及过期时间（详见 [Admin API：集群主备租约接口](./admin-api.zh-CN.md#集群主备租约接口)）。

## 页面速览

下面的截图采集自真实运行的本地 Nameserver、Gateway、Admin 与演示后端。指标和追踪来自实际 HTTP 模拟请求，
包含正常、慢请求和错误响应；它们不是生产流量，也不代表固定的默认数据量。

### 1. 仪表盘：先看流量，再看资源

![Admin 仪表盘概览](images/admin/01-dashboard-overview.jpg)

仪表盘把数据分成三层：

- **瞬时**：上一整秒完成的请求、在途请求和当前连接数；空闲时显示 0 是正常的。
- **近窗**：最近 1 分钟或 5 分钟的 QPS、延迟、状态码、路由 Top 和错误。
- **累计/进程**：JVM 堆、CPU、线程、GC、运行时长和进程号。

QPS 曲线的纵轴会按实际峰值自动调整，它不是 Gateway 的容量上限。状态码图用于区分正常响应、客户端问题和 Gateway / 上游问题。顶栏支持**实时暂停/继续**（冻结图表便于排查毛刺），仪表盘顶部还内置 **SRE 安全姿态横幅**，自动提示默认弱口令（带一键改密弹窗）、Gateway/Nameserver 未配 `adminToken`、Nameserver HTTP Client API 未配协议 token 及不健康注册实例（带一键跳转筛选）。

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
- 支持从 **18 个内置插件预设**（`access-log`、`mock-response`、`proxy-cache`、`ip-restriction`、`request-validation`、`waf`、`cors`、`circuit-breaker`、`fault-injection`、`key-auth`、`jwt-auth`、`ext-plugin-pre-req`、`rate-limit`、`grpc-transcode`、`header-rewrite`、`response-rewrite`、`response-compress`、`traffic-mirror`）一键添加，也可输入自定义 SPI 插件名；
- 支持单个插件的 `_disabled` 临时停用开关、`_priority` 优先级覆盖，以及提交前的前端 JSON 语法校验与格式化；
- 遇到 `409` 版本冲突时自动刷新路由表与插件目录，防止覆盖并发修改；超时后按同一 `operationId` 自动回查对账。

### 3.0.1 插件中心（`plugins`）

从侧栏进入「插件中心」可查看 Gateway 已注册的全部路由插件（`GET /api/plugins`）并管理可复用插件组合模板（`GET/PUT /api/plugin-configs`）：

- **已注册插件目录**：顶部展示按默认优先级从小到大排列的执行管线，支持关键字搜索与来源筛选（`全部来源` / `BUILTIN` / `SPI` / `CUSTOM`），并列出每款插件已挂载的路由数量与一键跳转按钮。
- **可复用插件模板（`pluginConfigs`）**：支持新增、编辑与热更新公共插件组合（如 `CORS + 限流 + JWT 鉴权`），复用 18 款插件预设、`_disabled`/`_priority` 与前端 JSON 校验；保存后立即对所有引用该模板的路由生效。详见 [路由插件手册](./ROUTE_PLUGINS.zh-CN.md)。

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

## 轻量使用原则

- 仪表盘可见时才请求实时数据；离开页面或切到后台标签会停止实时轮询。
- 非仪表盘页面只做低频探活和按页面读取，避免对 Gateway/Nameserver 产生观察流量。
- Admin 不直连业务服务，只调用组件管理口。
- 生产环境应限制 `9090` 的访问来源，避免把 Admin 暴露到公网。

## 常见操作

负载均衡策略请在 Gateway 配置文件里选择 `round_robin`、`random`、`weighted_round_robin`、`ip_hash`、`least_connections`，或填写插件 SPI `name()` / 实现类全名。
`gateway.trace.sampleRate` 才是可在 Admin 中热更新的 0~1 小数采样率。

保存失败时先查看具体字段错误，避免重复提交同一个无效值；失败不会代表组件已经应用了新配置。
