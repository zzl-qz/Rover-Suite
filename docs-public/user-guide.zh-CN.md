# 使用指南

[English](./user-guide.md) · [文档索引](./README.md)

这份指南说明 Rover-Suite 的日常配置与运行。如果还没有跑过 demo，请先阅读[快速上手](./quick-start.zh-CN.md)。
服务提供方的完整生命周期见[服务注册指南](./service-registration.zh-CN.md)。

## 1. 进程与端口

| 进程或监听器 | 默认值 | 用途 |
| :--- | :--- | :--- |
| Nameserver TCP | `8888` | Java 注册、Gateway 查询/订阅、实例推送 |
| Nameserver HTTP | `8889` | `/_manage/**` 与可选的 `/v1/client/**` 注册 |
| Gateway HTTP | 内置 YAML 为 `80` | 业务流量和 Gateway 管理接口；本地建议改为 `8080` |
| demo backend | `8081` | 示例 `demo-service` |
| Admin | `9090` | 可选 Web 管理台 |

Nameserver HTTP 不是独立组件。将 `managePort` 设为 `0` 会同时关闭管理 API 和 HTTP Registration API（内部配置名称为 Client API）。

## 2. 配置加载

独立进程的启动配置优先级为：

```text
工作目录 config/<file>.yml
  > classpath <file>.yml
  > 代码默认值
```

主要内置配置文件：

- [`rover-nameserver.yml`](../rover-nameserver-bootstrap/src/main/resources/rover-nameserver.yml)
- [`rover-gateway.yml`](../rover-gateway-bootstrap/src/main/resources/rover-gateway.yml)

修改配置前，建议将完整内置文件复制到 `./config/`。外部文件会成为启动配置源，不会与 classpath
文件按文本逐项合并。当前独立 YAML loader 不展开 `${ENV_VAR}`；请通过受保护的挂载文件或部署流程生成配置，避免提交真实 token。

YAML 加载后，已支持的运行时配置可能被以下文件覆盖：

- `config/nameserver-runtime.overlay.json`
- `config/gateway-runtime.overlay.json`
- `config/routes.overlay.json`
- `config/routes.overlay.json.state.mv.db` 与配套 `routes.overlay.json.state.fence.json`（新路由事务存储）

路由事务库优先于旧 JSON 和 YAML，旧 JSON 仅在尚无事务库时用于迁移。不要删除文件来重置回执；见[持久回执与恢复](gateway-operation-receipts.zh-CN.md)。
监听端口、绑定地址、token、发现类型、HTTP Registration API 开关、插件目录与 CORS 都属于启动配置，修改后需重启。

若不部署 Admin，Gateway 可配置 `rover.gateway.adminEnabled: false`：Gateway 会跳过自己的 runtime/route overlay，
`/_manage/**` 也不可用，业务转发和 Nameserver 发现不受影响。该开关不会删除历史 overlay；以后重新开启 Admin 时它们仍会恢复覆盖。

## 3. 配置 Nameserver

一份面向生产的基础配置如下：

```yaml
rover:
  nameserver:
    port: 8888
    bindHost: 10.0.0.10
    managePort: 8889
    manageBindHost: 10.0.0.10
    token: "请替换为协议 token"
    adminToken: "请替换为不同的管理 token"
    clientApiEnabled: false
    heartbeatTimeoutMillis: 15000
    healthCheckIntervalMillis: 5000
    instanceExpireMillis: 30000
    pushEnabled: true
```

只有非 Java 服务需要 HTTP 注册时才开启 `clientApiEnabled`。在线实例是纯内存的租约软状态；Nameserver 不会主动探测业务端口，也不恢复历史注册。设计原因见[架构说明](./architecture.zh-CN.md)。

## 4. 配置 Gateway 发现

### Nameserver 动态发现

```yaml
rover:
  gateway:
    port: 8080
    discovery:
      type: nameserver
      nameserver:
        address: 10.0.0.10:8888
        token: "与 Nameserver 协议 token 一致"
        reconcileIntervalMs: 30000
    loadbalance:
      strategy: round_robin
```

Gateway 的 token 键是 `rover.gateway.discovery.nameserver.token`，值要与 Nameserver 的
`rover.nameserver.token` 一致。Gateway 保持本地实例缓存，接收快照推送，并定期查询对账；业务请求不会每次同步访问 Nameserver。

### 静态上游

不需要注册发现时可以使用静态模式：

```yaml
rover:
  gateway:
    discovery:
      type: static
    routes:
      - id: static-orders
        businessPrefix: /orders
        targetUrls:
          - http://10.0.1.10:8080
          - http://10.0.1.11:8080|200
        stripPrefix: /orders
```

`|200` 后缀是可选权重。静态上游与 Nameserver 发现共用
`round_robin`、`random`、`weighted_round_robin`、`ip_hash`、`least_connections` 五种负载均衡策略。
当前静态上游只使用 URL 的 scheme、host 与 port；避免在 `targetUrl` / `targetUrls` 中配置基路径，路径变换统一使用路由的 `stripPrefix`。

整机只选一种注册中心：`static` / `nameserver` / `nacos`。选了 `nameserver` 或 `nacos` 后，个别路由仍可只写 `targetUrls`，不必再开一个静态网关。一条路由不要同时写 `targets` 和 `targetUrl`/`targetUrls`。

Nacos 发现需要 `-Pnacos` 打包，示例见 [`deploy/docker/config/rover-gateway-nacos.yml`](../deploy/docker/config/rover-gateway-nacos.yml)。整机静态见 [`deploy/docker/config/rover-gateway-static.yml`](../deploy/docker/config/rover-gateway-static.yml)。

默认 classpath 的 `rover-gateway.yml` 不再叠三种场景注释。全局 `rewrite.stripPrefix` 建议留空，前缀改写写在每条路由上，避免新路由忘写时继承 `/api`。

### 上游 HTTP 与 HTTPS

默认出站是 Netty，只转发 `http://` 上游。浏览器或调用方的 HTTPS 请在 Gateway 前面的反向代理上终止，Gateway 到业务服务走内网 HTTP。

上游地址必须是 `https://` 时，把 `rover.gateway.proxy.outbound` 设为 `jdk`。这是第一版 JDK `HttpClient`（强制 HTTP/1.1），自带 TLS，也用于回滚和对照。切换后吞吐会回到 JDK 出站那一档，数字见[性能报告](./performance-report.zh-CN.md)。

默认配置下，启动或热更新写入 `https://` 会被拒绝，避免配置通过、请求才失败。

## 5. 定义路由

Nameserver 动态路由示例（同一服务两个版本）：

```yaml
routes:
  - id: order-api
    businessPrefix: /api/orders
    targets:
      - serviceName: order-service
        group: v1
        weight: 95
      - serviceName: order-service
        group: v2
        weight: 5
    stripPrefix: /api
```

| 字段 | 含义 |
| :--- | :--- |
| `id` | 唯一路由标识 |
| `businessPrefix` | 匹配入站请求的路径前缀 |
| `targets` | 版本化上游：`{serviceName, group, weight}`；复用注册中心的 `group`（通用业务分组）作为灰度维度，`weight: 0` 表示暂停该版本 |
| `stickyHeader` | 可选的粘性键请求头；不写则回退客户端 IP |
| `targetUrl` / `targetUrls` | 静态路由的固定上游列表 |
| `stripPrefix` | 转发前移除的前缀；设为 `""` 保留完整路径 |

一条路由二选一：写 `targets` 走注册中心，或写 `targetUrl`/`targetUrls` 走静态地址，不能写在同一条上。旧的扁平
`serviceName` / `group` 字段已删除。动态模式下可以混这两种路由，但不能混在同一条上。同一条路由的所有 target
必须是同一个 `serviceName`；详见[配置项参考：路由字段](./configuration-reference.zh-CN.md#路由字段)与
[Gateway 版本化灰度发布](./gateway-gray-release.zh-CN.md)。

## 6. 注册服务提供方

- Spring Boot 服务：使用 Starter，无需修改启动类。参见
  [Java Starter 注册](./service-registration.zh-CN.md#2-java-spring-boot-starter)。
- Node.js、Python、Go、长驻 PHP 或 C++：使用小型 HTTP Registrar。参见
  [HTTP 注册](./service-registration.zh-CN.md#3-httpjson-注册)。

当前 Maven 坐标使用 `1.0.0-SNAPSHOT`，不建议视为已发布到公共仓库。独立本地项目引用 Starter 前，
请先在本源码仓库执行 `mvn clean install -DskipTests`；正式发布后再替换为对应版本。

## 7. 管理接口与 Admin

Nameserver 本地内置配置的 `adminToken` 为空，所以以下请求无需请求头：

```bash
curl http://127.0.0.1:8889/_manage/status
curl http://127.0.0.1:8889/_manage/instances
```

`adminToken` 非空时，管理请求需要：

```text
X-Rover-Admin-Token: <adminToken>
```

Bearer 协议 token 不能代替管理请求头，管理请求头也不能访问 `/v1/client/**`。需要鉴权隔离时，为两个域配置不同 token。

当前内置管理端点：

| 组件 | 路径与方法 | 用途 |
| :--- | :--- | :--- |
| Gateway | `GET /_manage/status` | 监听端口、发现类型、路由与运行时状态 |
| Gateway | `GET/PUT/POST/DELETE /_manage/routes` | 查看路由表（含 `revision`、`appliedOperationId`），或整表替换、新增/更新、删除路由。所有写路径都必须带 `revision`；版本过期会返回 `409` 并带回 `currentRevision` |
| Gateway | `POST /_manage/routes/preview` | 只回逐条差异（`ADDED` / `REMOVED` / `MODIFIED`）与校验结果，不落盘、不生效 |
| Gateway | `POST /_manage/routes/targets/weight` | 放量 / 停推一个版本的权重（`routeId`、`serviceName`、`group`、`weight`）；内部仍走整表乐观锁变更 |
| Gateway | `POST /_manage/routes/rollback` | 回滚到最近某次已应用的 `toRevision`；回滚本身是一次新变更，不会覆盖别人的并发修改 |
| Gateway | `GET /_manage/routes/operations/{operationId}` | 请求超时后确认是否已执行：`APPLIED` / `CONFLICT` / `REJECTED` / `FAILED`（提交过但落盘失败）/ `UNKNOWN`（没有记录），并回带 `currentRevision` |
| Gateway | `GET /_manage/discovery/snapshot` | 网关**自己观察到的** `service@group` 视图：`revision`、`epoch`、实例数与健康数；静态发现时 `supported=false` |
| Gateway | `GET/POST /_manage/configs` | 查看或更新已登记的运行时配置 |
| Gateway | `GET /_manage/metrics`、`/metrics/live`、`/metrics/selfcheck`、`/prometheus` | JSON 指标、轻量 live（`range=60/300`；无 p99/上游 Top，路由 Top 短缓存）、自检与 Prometheus 文本 |
| Gateway | `GET /_manage/metrics/routes` | 单条路由下各上游实例的窗口观测，外加声明的 `targets`、按版本聚合的 `byVersion` 与 `versionCheck`（`routeId`、`range=60/300`）；只输出窗口内有转发的实例行，指标采集关闭时回 `enabled=false` 且 `rows` 为空 |
| Gateway | `GET /_manage/traces` | 有界请求时间线；支持 `traceId`、`path`、`slow`、`error` 查询参数（后者为 `1` 或 `true` 时只回状态码 ≥ 500 的链路） |
| Nameserver | `GET /_manage/status`、`/instances` | 运行状态与当前内存实例 |
| Nameserver | `GET /_manage/instances/snapshot` | 按 `service+group` 归并的可核对实例视图，带 `revision`/`epoch` 及每个实例的 id、host、port、group、weight、健康、临时标记与最近心跳 |
| Nameserver | `GET/POST /_manage/configs` | 查看或更新已登记的运行时配置 |
| Nameserver | `GET /_manage/metrics`、`/metrics/live`、`/events` | 注册指标、轻量实时快照与近期事件 |

版本维度指标**不新增存储**，而是复用既有的「路由 × 上游实例」维度：每个转发过的实例带上自己的 `group`，
`/_manage/metrics/routes` 把这些行按版本汇总。因此它仍然遵守 5 分钟滑动窗口与
`route_upstream_sum_equals_instance_sum` 不变式。`targets` 是配置声明的版本清单（`serviceName`、`group`、
`weight`、`label`、`clusterKey`）；`byVersion` 给出每个版本的 `windowRequests`、`status5xx`、`connectFail`、
`timeout`、`avgMillis`、`p95Millis`、`sampleSize`、`sufficient`、`errorRate` 与 `capacityProblem`；
`versionCheck` 用 `sampleThreshold`（`5`）、`declaredGroups`、`observedGroups`、`missingGroups`、
`unexpectedGroups` 核对「声明版本」与「观测版本」。

**时间口径是刻意混用的，务必分清。** `windowRequests`、`status5xx`、`connectFail`、`timeout`、`avgMillis`、
`p95Millis`、`sampleSize`、`sufficient`、`errorRate` 都是**窗口内**口径（`range=60/300`）；而
`noUpstreamRejects` 与 `circuitOpenRejects` 取自路由维度的**累计**拒绝计数（与 `resources.rejects.noUpstream`
/ `circuitOpen` 同一套累计口径），**不带时间衰减**——这样就不必为版本维度再建一套按时间环的存储。因此
`capacityProblem` 表示「该版本自启动以来出现过无实例 / 全熔断的 503」，是一个**保守信号**，不等于「当前窗口内一定有问题」。
判断某个版本当前是否异常，应以 `windowRequests`、`status5xx`、`sampleSize` 为主；窗口样本数低于
`sampleThreshold`（`5`）时不足以据此判定（`sufficient=false`）。另外 `p95Millis` 是版本内各实例 p95 的**最大值**
（保守上界），没有做跨实例样本合并，不要当成该版本真实的 p95。

Rover-Admin 是可选组件：

```bash
mvn -pl rover-admin spring-boot:run
```

打开 `http://127.0.0.1:9090`。仅在**仪表盘页签可见**时每秒拉 `/api/live` 看瞬时流量与 JVM；切走页面或浏览器标签页进入后台会停止 live，避免空转观察税。组件状态约 15 秒刷新（`/api/overview`）。
Gateway 的 live 快照已再瘦身（不算 p99 / 上游 Top；路由 Top 约 5 秒缓存）。
请求追踪遵循 Gateway `gateway.trace.sampleRate`：`0` 只记慢请求（默认）；在 Admin 配置里改成 `1`
即可采集普通流量，无需重启。

在侧栏「指标诊断」查看全局 P95/P99、完整路由/上游和累计拒绝/重试；从路由行「诊断」进入版本与实例明细，
切换 1/5 分钟并核对配置权重与实际请求。全局快照使用 Gateway 配置窗口，路由窗口单独选择。
样本不足或没有记录不能认定健康，版本 P95 是实例 P95 的最大值；截图和口径见 [Admin 手册](./admin-guide.zh-CN.md)。

若 Gateway 不在默认端口（仓库常见默认是 `80`），请把 Rover-Admin 的 Gateway 地址改成对应监听口。

## 8. 可选部署加固

Rover 默认采用全网卡监听与空 token，目的是本地或可信网络零配置启动；项目不强制一套安全策略。
部署跨越信任边界时，可按需选择以下措施：

- 将 `8888` 和 `8889` 绑定到内网地址，并通过网络策略或防火墙限制来源。
- 为协议面和管理面配置非空、不同的 token。
- 未使用 HTTP 注册时保持 `/v1/client/**` 关闭。
- Gateway `/_manage/**` 与业务流量共用 Gateway 监听端口。要配置非空 Gateway `adminToken`，并在外层代理/ACL 中只允许可信来源访问管理路径。
- TCP `8888`、Nameserver HTTP 和 Gateway HTTP 都没有内置 TLS。token 只做鉴权，不提供加密：TCP 放在私网/VPN/TLS 隧道，HTTP 在可信代理上终止 HTTPS。
- 注册 Gateway 真正可达的地址；跨主机或 Pod 避免使用 `127.0.0.1`。
- 每个可并发访问的副本需要使用唯一 `instanceId`。
- 业务端口 ready 后再注册，优雅退出时关闭 Registrar。
- 监控注册失败、过期摘除、可用实例数和 Gateway 上游失败。

Rover-Suite 当前面向小团队的单机或可信网络部署，不是面向公网的多租户控制面。需要对外暴露控制端口时，
由部署方选择相应加固方式；边界说明见[架构非目标](./architecture.zh-CN.md#7-明确非目标)。

## 9. 当前运行边界

- 当前是单节点 `1.0.0-SNAPSHOT`，不提供 Nameserver 高可用或在线实例持久化恢复。
- 发现链路是“推送优先、周期查询对账兜底”，不是强实时一致。最后一个实例注销或过期时，服务端会 bump `revision`
  并推空名单，Gateway 认下这包空推送后**立即清空该组**，请求随即转为 `503 NO_UPSTREAM`；只有“不比本地新”的空包
  才会被当作乱序旧包丢弃（推空保护），那种情况才需要等下一次对账补齐（兜底对账默认最长约 30 秒）。
  本地 Compose 场景（`demo-fault.sh`）旧的实测是“停最后一个实例后立刻 502、约 17 秒后才变成 `503`”，
  这正是空推送被拒造成的；该数字需按新行为重新实测。
- 如果 Gateway 启动时 Nameserver 不可用，初始订阅失败后可能等到下一次对账才补齐，默认最长约 30 秒。
- `group` 是注册中心的通用业务分组（可隔离环境/租户/机房），版本化路由（`targets`）只是**复用它作为灰度维度**，它不是专门的版本字段。按 group 路由可用：Gateway 按 `serviceName + group` 订阅与查询，多组推送按 `serviceName + group` 分键彼此隔离且互不回落。它仍是业务分组维度，不是硬租户边界。具体说明见[服务注册指南](./service-registration.zh-CN.md#23-当前分组边界)。
- Gateway 只返回健康实例。当某服务的所有实例都不健康时，候选列表为空，请求得到 `503 NO_UPSTREAM`，**没有**「全不健康就退回全部缓存」的 fail-open 兜底。某个 `group`（版本）没有健康实例时同样严格 503，绝不静默改投另一个版本，因此「没有可接流实例」与「上游返回 5xx」在指标上始终可区分。
- Gateway 代理普通 HTTP/1.1 与 SSE；SSE 依据上游 `text/event-stream` 识别，按块 flush，无总响应体大小上限，并由 `proxy.streamIdleTimeoutSeconds` 控制无数据超时。默认请求体上限 1 MiB，普通响应体硬上限 16 MiB。
- Gateway 代理 WebSocket HTTP Upgrade，握手后双向转发帧；活跃会话数由 `server.maxWebSocketConnections` 限制。当前上游仅支持 `ws://`；客户端 HTTPS/WSS 需由外层代理终止 TLS。
- 长连接指标：SSE 的 `rover_gateway_request_duration_ms` 只记到首包，整条流的存活时间单独记入 `rover_gateway_stream_duration_seconds`；客户端主动断开订阅不算错误。
- 长连接排空：路由被删、路由目标被移除或权重归零、实例被隔离、实例从服务发现下线时，连在其上的 SSE/WebSocket 会被优雅结束（SSE 正常收尾、WebSocket 收到 Close `1001`），客户端重连后走最新路由。只改超时、前缀等不影响目标的编辑不会打断存量连接。
- 长连接准入（限流、熔断是按请求设计的，长连接另有闸门）：`server.maxStreamsPerIp` 限制每个客户端 IP 的 SSE + WebSocket 并发；`server.streamConnectRatePerSecond` 是建连速率的令牌桶，用来吸收重连风暴。被拒返回 `429`（总量上限仍是 `503`），并带随机抖动的 `Retry-After`，客户端需自行实现重试并遵守该间隔。`Accept: text/event-stream` 的请求和 WebSocket 握手在连上游之前就被拒；不带该头的 SSE 请求只有等上游响应才能识别，在那一刻补做准入。网关前有负载均衡或 CDN 时请配置 `server.trustedProxies`，否则客户端 IP 就是负载均衡器的 IP。进程内请求限流（`filters.rateLimit`）仍会作用在握手请求上，但维度只有全局 / 路径，不区分客户端。
- 熔断与长连接：SSE 收到响应头 / WebSocket 完成 `101` 即视为上游健康，不再等流结束；网关自己的准入拒绝不计入实例失败，半开探测被这样拒掉时会归还探测名额。
- 停机：SSE 与 WebSocket 在 3 秒排空窗口的前一半内随机错开优雅结束，避免客户端在同一毫秒集体重连。
- 路由级覆盖：路由可单独配置 `requestTimeoutMillis`（上游请求 / WebSocket 握手超时，`1..3600000`）和 `streamIdleTimeoutSeconds`（SSE/WS 无数据超时，`0` 表示不限，上限 `86400`）；不写则用全局 `proxy.*`。HTTP/SSE 覆盖仅对默认 Netty 出站生效，WebSocket 使用独立代理路径。
- 网关进程不终止客户端 HTTPS，也不在默认出站路径上对上游做 TLS。
- 静态上游 URL 只保留 scheme、host 与 port，不保留 URL 基路径。

这些边界不影响普通单机 HTTP API 与默认空 group 场景，但对强一致摘除、分组隔离、流式协议或公网控制面有要求时需要评估。

## 10. 常见问题

| 现象 | 常见原因 |
| :--- | :--- |
| 修改配置不生效 | 进程的工作目录不对、运行时 overlay 覆盖，或该配置需要重启。 |
| Java 服务鉴权失败 | 应用的 `rover.nameserver.token` 与 Nameserver 不一致。 |
| Gateway 无法发现服务 | 检查 `rover.gateway.discovery.nameserver.address` 和 `.token`；它们是 Gateway 配置，不是 Starter 配置。 |
| Nameserver 已恢复但 Gateway 仍无实例 | 当前初始订阅失败可能等到下一次对账；等待 `reconcileIntervalMs` 或重启 Gateway。 |
| 最后一个实例退出后仍短暂收到转发 | 检查该组的新 revision 和空快照是否已到 Gateway；更新的空推送会清空该组。丢失推送或连接中断时由周期对账修复。 |
| HTTP Registrar 收到 `404 NOT_FOUND` | `clientApiEnabled` 未开启、路径错误或 HTTP 监听器未启动。开启 Registration API 后需重启。 |
| HTTP Registrar 收到 `409 STALE_SESSION` | 另一个进程注册了相同 `serviceName + instanceId`。每副本应使用唯一 ID，每端点只有一个 owner。 |
| 实例可见但不可达 | 注册的 host/port 对 Gateway 不可达。 |
| YAML 路由被忽略 | 路由事务库（或未迁移的旧 JSON）正在整体覆盖 YAML 路由。 |
| 启动或热更新提示只支持 http 上游 | 默认 Netty 出站不转发 `https://`。改成 `http://`，或设 `proxy.outbound: jdk`。 |
| 想确认当前 I/O 实现 | 看启动日志里的 `ioTransport=`。Docker Linux 容器里 `auto` 一般为 epoll；在 macOS 上直接运行进程才是 kqueue。 |
| 自定义 LB 在 Admin 看不到 | 正常。`gateway.loadbalance.strategy` 是启动/插件装配配置，请在 `rover-gateway.yml` 中填写内置策略、SPI `name()` 或实现类全名并重启 Gateway；Admin 不再提供修改入口，避免覆盖自定义插件。 |

以下为历史测试对照，最后实例摘除时间不代表当前实现。

本地 Compose 想把发现故障跑一遍，用 `./deploy/scripts/demo-fault.sh`。
本场参考：20 次 hello 为 10 / 10；`docker stop` / `docker kill` 其中一个都是立刻躲开（注销或 TCP 断连清理）；
`docker pause` 约 35 秒躲开（心跳停、连接还在）；停 Nameserver 约 2 秒内仍能转；停最后一个实例立刻 502，约 17 秒后 `503 NO_UPSTREAM`。
说明见 [Docker Compose](../deploy/docker/README.md)。

延伸阅读：[服务注册指南](./service-registration.zh-CN.md)、[架构说明](./architecture.zh-CN.md)、
[二次开发指南](./development-guide.zh-CN.md)。
