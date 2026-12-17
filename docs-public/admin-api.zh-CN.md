# Rover-Admin API

Admin API 默认与控制台同源，地址为 `http://127.0.0.1:9090`，所有接口前缀为 `/api`。Admin 调用 Gateway 和 Nameserver 管理接口，不保存它们的业务配置；记录库保存登录账号、遥测与诊断日志历史、审计记录以及 Admin HA 分布式主备租约（`rover_cluster_leases`）。存储层默认采用嵌入式 SQLite（WAL 模式，默认文件 `./rover-logs/rover.db`，`rover.admin.storage.type=sqlite`），并可通过 `rover.admin.storage.{type,path,url,username,password,max-pool-size}` 无缝切换 `mysql` / `postgresql`（别名 `pg`） / 兼容 `h2`（旧版 `rover.admin.log-store-path` 在 `storage.path` 与 `storage.url` 均为空时仍作为嵌入式路径回退）。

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
| GET | `/api/plugins` | 已注册 Gateway 路由插件目录（18 大内置插件）、可复用模板及各路由挂载摘要 |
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
| GET | `/api/cluster/lease?leaseName=` | 只读查询 Admin HA 分布式主备租约状态（`nodeId`、`leader`、`ownerId`、`fencingToken`、`expiresAtMillis`、`expired`） |
| GET | `/api/auth/status` | 登录态、权限、`writesStopped`、`usingDefaultPassword`、会话超时与 CSRF 令牌；免登录 |
| POST | `/api/auth/password` | 当前已登录用户自助修改口令：请求体 `{"currentPassword":"...","newPassword":"..."}`（12~256 字符），成功后立即轮换 Session ID |
| POST | `/login` | 表单登录（`username`、`password`、`_csrf`）；成功 302 到校验后的 `redirect` 或 `/`，失败 302 到 `/login.html?error=1`，触发防爆破锁定 302 到 `/login.html?locked=1` |
| POST | `/api/logout` | 登出，成功后回 200；只认 POST |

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

查询 Admin HA 主备租约状态：

```bash
curl -b "$jar" "http://127.0.0.1:9090/api/cluster/lease"
```

新增/更新、调权重和回滚必须带读取时的 `revision`。新操作使用新 `operationId`，超时后用原 ID 查询；
POST 不传操作号时 Admin 代为生成。删除接口需要前缀与 revision，操作号当前由 Admin 生成。

路由请求体字段应与 Gateway 的路由模型一致；配置更新的 `component` 只能是 `gateway` 或 `nameserver`，`key` 和 `value` 会由下游组件再次校验。`gateway.loadbalance.strategy` 属于启动/插件装配配置，不通过 Admin API 修改。

## 集群主备租约接口

`GET /api/cluster/lease` 暴露 `JdbcDistributedLeaseManager` 维护在共享 `rover_cluster_leases` 表中的高可用主备租约状态（对应 `rover.cluster.lease.*`），复用标准 `/api/*` 登录态与 `READ` RBAC 鉴权。

| 字段 | 说明 |
| --- | --- |
| `leaseName` | 查询的租约名（默认取 `rover.cluster.lease.default-lease-name`，即 `rover-admin-leader`） |
| `nodeId` | 当前 Admin 副本节点标识 |
| `leader` | 当前节点是否正持有有效主租约 |
| `ownerId` | 当前主租约持有者节点 ID（无主时为空串） |
| `fencingToken` | 单调递增的防脑裂代际令牌（无主时为 `0`） |
| `expiresAtMillis` | 租约过期时间戳（毫秒） |
| `updatedAtMillis` | 最近一次心跳续租时间戳（毫秒） |
| `expired` | 在 `observedAtMillis` 时刻该租约是否已过期 |
| `observedAtMillis` | 服务端观测时间戳（毫秒） |

## 鉴权、会话与 CSRF

- 免登录路径：`/login.html`、`POST /login`、`/api/auth/status`，静态资源 `/css/**`、`/js/**`、`/vendor/**`、`/images/**`、`/favicon.svg`、`/favicon.ico`、`/error`，以及 Actuator 探活与指标端点 `/actuator/health`、`/actuator/health/**`、`/actuator/prometheus`（其余 Actuator 端点须登录）。
- 未登录时的差别：`/api/*` 回 `401` 与 `{"code":401,"message":"请先登录控制台"}`；页面请求 302 到 `/login.html`。
- `GET /api/auth/status` 返回 `authEnabled`、`authenticated`、`username`、`permissions`、`writesStopped`、`usingDefaultPassword`、`csrfToken`、`csrfHeaderName`、`csrfParameterName` 与 `sessionTimeoutSeconds`。
- 写请求（`POST` / `PUT` / `PATCH` / `DELETE`）必须带 CSRF 头 `X-XSRF-TOKEN`，令牌取自 `XSRF-TOKEN` cookie（`GET /api/auth/status` 会顺手把 cookie 铺上，也可直接读该接口的 `csrfToken` 字段）；缺失或不匹配回 `403`。
- 登录成功后 Spring Security 会**轮换** CSRF 令牌，因此调用方每次写请求都应从 cookie 现读令牌，不要缓存。
- 实时 RBAC 校验：`GET` / `HEAD` / `OPTIONS` 与 `POST /api/auth/password` 要求 `READ` 权限，其余写请求（`POST` / `PUT` / `PATCH` / `DELETE`）要求 `MANAGE_SYSTEM` 权限。进程优雅停机期间 Admin 会置 `writesStopped` 并拦截非只读写入（回 `403`）。
- 初始口令与自助改密：`admin_user` 为空时，Admin 优先使用 `rover.admin.bootstrap-password`（`ROVER_ADMIN_BOOTSTRAP_PASSWORD`，配置时须至少 12 位）播种 `admin` 账号，未配置时回退默认弱口令 `admin`（此时 `/api/auth/status` 返回 `usingDefaultPassword: true`）。已登录用户可调用 `POST /api/auth/password` 提交 `{"currentPassword":"...","newPassword":"..."}` 自助改密（新口令 12~256 字符，不能为 `admin` 或与当前口令相同），成功后立即轮换 Session ID 并落 `PASSWORD_CHANGED` 审计。
- 登录防爆破限流（`LoginRateLimiter`）：按「来源 IP + 规范化用户名」在滑动窗口内计数（默认 5 分钟内失败 10 次触发锁定）。普通登录失败统一 302 到 `/login.html?error=1`（不区分账号不存在或口令错误）；达到锁定阈值后 `POST /login` 直接 302 到 `/login.html?locked=1` 直至窗口过期。
- 响应安全头与开放重定向防护：控制台响应默认附加 `X-Frame-Options: DENY`、`X-Content-Type-Options: nosniff`、`Referrer-Policy: no-referrer` 与 `Content-Security-Policy`（含 `default-src 'self'`、`frame-ancestors 'none'`、`base-uri 'self'`、`form-action 'self'`）。登录后的 `redirect` 参数仅接受单斜杠开头的站内相对路径，拒绝 `//`、反斜杠 `\`（防 WHATWG URL `/\evil.com` 绕过）与控制字符。
- 会话 cookie 名为 `ROVERADMIN_SESSION`（HttpOnly、SameSite=Strict），超时取 `server.servlet.session.timeout`（默认 30 分钟，以 `GET /api/auth/status` 的 `sessionTimeoutSeconds` 为准）；登录成功会更换 session id。
- 登出只认 `POST /api/logout`：GET 登出无法被 CSRF 保护，恶意页面可以借浏览器把操作者踢下线。

带登录态的脚本调用：

```bash
jar=$(mktemp)
token=$(curl -s -c "$jar" http://127.0.0.1:9090/api/auth/status | sed -E 's/.*"csrfToken"[[:space:]]*:[[:space:]]*"([^"]*)".*/\1/')
curl -s -b "$jar" -c "$jar" -o /dev/null -w '%{http_code}\n' \
  -d "username=admin&password=你的口令&_csrf=$token" http://127.0.0.1:9090/login
# 登录后令牌被轮换，写请求前重新读一次
token=$(curl -s -b "$jar" -c "$jar" http://127.0.0.1:9090/api/auth/status | sed -E 's/.*"csrfToken"[[:space:]]*:[[:space:]]*"([^"]*)".*/\1/')
curl -s -b "$jar" http://127.0.0.1:9090/api/cluster/lease
```

## 响应与错误

- 成功响应为 JSON。配置更新至少返回 `component`、`key` 和 `message`，部分配置会附带 `payload`。
- 未登录访问 `/api/*` 回 `401` + `{"code":401,"message":"请先登录控制台"}`；写请求缺 CSRF 头或缺少对应 RBAC 权限回 `403`；触发登录防爆破锁定时 `POST /login` 302 重定向到 `/login.html?locked=1`。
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
