# 故障排查

[English](./troubleshooting.md) · [ROVERCTL 运维 CLI](./ROVERCTL.zh-CN.md) · [路由级插件](./ROUTE_PLUGINS.zh-CN.md) · [文档索引](./README.md)

这份文档用于快速定位 Rover-Suite 的常见运行问题。建议先用 `roverctl doctor` 做一键体检或按现象查表，再打开对应组件日志。

## 1. 常见现象速查

| 现象 | 优先检查 |
| --- | --- |
| Gateway 找不到实例 | Nameserver TCP 地址、协议 token、服务名和心跳间隔 |
| Admin 显示组件离线 | Gateway/Nameserver 管理地址、管理 token、管理端口 ACL |
| 配置保存失败 | 字段类型、枚举值、热更新标记和组件日志（注意 `gateway.loadbalance.strategy` 不可热更新） |
| 路由返回 404 | `businessPrefix`、`hosts`、`methods`、`conditions`、`stripPrefix`、发现模式和实例健康状态 |
| 路由返回 401 / 403 / 429 | 检查是否命中路由级插件（`key-auth` / `jwt-auth` / `ip-restriction` / `waf` / `rate-limit` / `ext-plugin-pre-req`）或全局限流 |
| 路由返回 502 | 上游地址是否可达、TLS 证书校验、HTTP/2 或 gRPC 协议 scheme、连接超时、服务是否已注册 |
| 路由返回 503 | 看 `X-Rover-Reject-Reason`：`NO_UPSTREAM` 没实例（含主动健康检查摘除），`INFLIGHT_LIMIT` 在途满，`CIRCUIT_OPEN` 候选都被熔断；限流是 `429` |
| HTTP 注册或发现返回 401 | `Authorization: Bearer` 是否等于 Nameserver 协议 token |
| 管理接口返回 401 | `X-Rover-Admin-Token` 是否等于目标组件管理 token（注意 `/healthz` 与 `/readyz` 免鉴权） |
| 实例频繁下线 | 心跳超时、网络抖动、实例注册的 host/port 是否可达，或主动健康检查阈值过严 |
| 日志量增长过快 | 访问日志是否为 DEBUG，或是否开启 `filters.accessLog` |
| 入站 HTTPS / 出站 TLS 握手失败 | `rover.gateway.tls.*` 证书与私钥 PEM 路径、`sniCerts` 域名、出站 CA 信任链，见第 4.1 节 |
| HTTP/2 / gRPC 调用异常或 Trailers 丢失 | 目标 scheme（`h2://` / `h2c://` / `grpc://` / `grpcs://`）、`tls.http2Enabled`、`streamIdleTimeoutSeconds`，见第 4.3 节 |
| 想确认当前出站或 I/O 实现 | 启动日志里的 `outbound=`（默认 `netty`）与 `ioTransport=`（Docker Linux 容器里 `auto` 一般为 `epoll`） |

## 2. 先确认组件是否在线（含 `roverctl doctor` 与 K8s 探针）

### 2.1 一键集群体检（推荐：`roverctl doctor`）

如已构建 [`roverctl`](./ROVERCTL.zh-CN.md)，可直接一条命令巡检 Gateway 状态、路由修订号、插件注册数、实例隔离存储、指标自检以及 Nameserver 状态：

```bash
roverctl doctor \
  --gateway http://127.0.0.1:80 \
  --nameserver http://127.0.0.1:8889 \
  --token "<admin-token>"

# 静态路由模式可跳过 Nameserver 检查
roverctl doctor --gateway http://127.0.0.1:80 --skip-nameserver
```

任一必检项异常、隔离存储不可用或指标自检不一致时，`roverctl doctor` 会明确打印失败项并返回非零退出码 `1`。

### 2.2 直接探测健康与就绪端点

Gateway 提供面向 K8s / 负载均衡器的免鉴权探针 `/healthz`（存活）与 `/readyz`（就绪，停机摘流阶段立即返回 `503`），同时 Gateway 与 Nameserver 均提供管理健康检查 `/_manage/health`（配置了管理 token 时需携带 `X-Rover-Admin-Token`）：

```bash
# K8s 存活 / 就绪探针（免鉴权）
curl -i http://127.0.0.1:80/healthz
curl -i http://127.0.0.1:80/readyz

# 管理口健康检查
curl -H "X-Rover-Admin-Token: <gateway-admin-token>" \
  http://127.0.0.1:80/_manage/health

curl -H "X-Rover-Admin-Token: <nameserver-admin-token>" \
  http://127.0.0.1:8889/_manage/health
```

如果健康检查不通，优先确认监听地址、端口映射、防火墙和 token。

## 3. Gateway 找不到实例

这种问题通常出现在服务未注册、服务名不一致或 Gateway 订阅未完成时。

建议按顺序检查：

1. Nameserver 是否已启动，并监听 Gateway 配置中的地址。
2. 业务服务的 `serviceName`、`group` 是否与路由 `targets` 中选中的版本一致。
3. Java Starter、[`clients/`](../clients/README.md) SDK 或 HTTP Registrar 是否已经注册成功。
4. 协议 token 是否一致。
5. 实例注册的 `host:port` 是否能从 Gateway 进程访问。
6. 若启用了主动健康检查（`rover.gateway.healthCheck.enabled: true`），确认实例没有被主动探测判为不健康（见第 4.4 节）。

如果 Gateway 先于 Nameserver 启动，当前版本会依赖后续对账补齐发现。默认情况下最长可能等待约 30 秒；本地调试时也可以重启 Gateway。

## 4. 路由返回 404 与协议/插件/探针专项排障

404 多数来自路由匹配或路径改写。重点看这几个字段：

| 字段 | 检查点 |
| --- | --- |
| `businessPrefix` | 请求路径是否匹配该前缀（或 `:param` / `*wildcard` 路径模式） |
| `hosts` / `methods` / `conditions` / `priority` | Radix 多维路由约束是否与当前请求的 `Host`、HTTP 方法、请求头或 Query 一致 |
| `stripPrefix` | 转发给上游前是否正确裁剪路径 |
| `targets[].serviceName` / `group` | 是否能在 Nameserver 中找到对应服务与组的健康实例 |
| `targetUrl/targetUrls` | 静态上游地址与协议 scheme（`http://`、`https://`、`h2://`、`h2c://`、`grpc://`、`grpcs://`）是否可达 |

如果使用 Admin 或 `roverctl` 修改过路由，Gateway 路由事务库（默认 SQLite 单文件 `config/routes.overlay.json.state.db`，亦可通过 `rover.gateway.storage.type` 配置 `mysql` / `postgresql` / 历史兼容 `h2`）会整体覆盖 YAML 路由；仅在首次迁移时读取旧 `routes.overlay.json`。不要随意删除数据库或见证文件解锁，见[持久回执与恢复](gateway-operation-receipts.zh-CN.md)。

### 4.1 原生 TLS / SNI 证书与出站 HTTPS / WSS 排障

Gateway 已原生支持**入站 TLS / SNI / ALPN（`h2` / `http/1.1`）**，且默认 `outbound=netty` 原生支持出站 `http://`、`https://`、`ws://`、`wss://`、HTTP/2 与 gRPC，**不再需要**为 HTTPS 上游把出站切回 `jdk`（`rover.gateway.proxy.outbound: jdk` 仅保留作历史回滚/对照路径，不支持 HTTP/2 / gRPC 多路复用）。

遇到 TLS 握手或证书报错时按顺序检查：

1. **入站证书与私钥**：开启 `rover.gateway.tls.enabled: true` 时，`certPath` 与 `keyPath` 必填，且需为可读的 PEM 格式证书链与 PKCS#8 私钥；若私钥加密，补齐 `keyPassword`。
2. **多域名 SNI 匹配**：确认客户端 TLS ClientHello 携带的 SNI 域名与 `rover.gateway.tls.sniCerts` 中的键名一致（未命中 SNI 键时回落到默认 `certPath` / `keyPath`）。
3. **协议版本**：默认启用 `TLSv1.3` 与 `TLSv1.2`（`rover.gateway.tls.protocols`）；若老旧客户端仅支持更低版本，请升级客户端而非降级安全基线。
4. **出站 HTTPS / WSS 证书校验失败（502）**：自签或私有 CA 上游请在 `rover.gateway.tls.outboundTrustCertPath` 指向私有根 CA PEM 证书；仅限本地/测试环境临时排障时才使用 `outboundInsecureSkipVerify: true`。

### 4.2 WAF 与路由级插件拦截排障

如果请求未到达上游即返回 `401` / `403` / `429` / 自定义状态码，或响应头/路径被改写，优先排查路由级插件（见 [ROUTE_PLUGINS.zh-CN.md](./ROUTE_PLUGINS.zh-CN.md)）：

1. **查看生效插件与模板**：调用 `GET /_manage/plugins`（携带 `X-Rover-Admin-Token`）确认当前已注册插件、模板（`pluginConfigs`）及路由挂载清单。
2. **定位常见拦截插件**：
   - `waf`：触发 `sqli` / `xss` / `path-traversal` / `cmd-injection` / `ssrf` / `scanner` 或 `customKeywords` 规则时在 `block` 模式下返回 `403`；灰度验证阶段可先设为 `mode: log` 仅打观测日志不拦截，并确认正常业务参数没有被误杀（注意 `maxInspectChars` 扫描上限默认 `4096`）。
   - `ip-restriction`：黑名单优先于白名单；若经过前置反向代理（Nginx / SLB），核对客户端真实 IP 与代理透传配置。
   - `key-auth` / `jwt-auth`：核对请求头名称（默认 `X-API-Key` / `Authorization: Bearer `）、算法（`HS256`/`HS384`/`HS512`，强制拒绝 `alg: none`）、`issuer` / `audience` / `exp` 与 `clockSkewSeconds`。
   - `rate-limit`：路由级 `rate-limit` 命中返回 `429`（并自动跳过全局 `RateLimitFilter`）；检查 `key`（`route`/`ip`/`path`/`header:<Name>`）与限流阈值。
   - `ext-plugin-pre-req`：确认外部 Rust / Python Runner 进程（[`ext-runners/`](../ext-runners/README.md)）正在监听 `socket`（`unix://...` 或 `tcp://...`），检查 `timeoutMillis` 与是否需要开启 `allowDegradation: true` 在 Runner 异常时降级放行。
3. **紧急止血与回滚**：无需重启 Gateway，通过 `PUT /_manage/routes/plugins` 将问题插件设为 `"_disabled": true` 即可原子关闭，或调用 `POST /_manage/routes/rollback` 秒级回退到上一正常 `revision`。

### 4.3 HTTP/2（`h2` / `h2c`）与 gRPC 双向流 / Trailers 排障

Gateway 入站在 TLS 模式下通过 ALPN 自动协商 `h2` / `http/1.1`（`rover.gateway.tls.http2Enabled` 默认 `true`），明文端口通过 `Http2CleartextDetector` 自动探测 HTTP/2 Prior Knowledge（`h2c` / 明文 gRPC）；出站由 `NettyHttp2UpstreamClient` 按 scheme 多路复用转发。

排查清单：

1. **核对上游协议 scheme**：明文 HTTP/2 或 gRPC 上游需配置 `h2c://host:port` 或 `grpc://host:port`；TLS 上游需配置 `h2://host:port` 或 `grpcs://host:port`；且 `rover.gateway.proxy.outbound` 必须为默认的 `netty`（`jdk` 不支持 HTTP/2 / gRPC 多路复用）。
2. **检查 gRPC 请求识别与 Trailers**：Gateway 通过 `Content-Type: application/grpc` 前缀识别 gRPC 请求，完整透传一元、服务端流、客户端流与双向流以及尾部 `grpc-status` / `grpc-message` Trailers；若前端代理改写了 `Content-Type` 或将请求降级为 HTTP/1.1，会导致客户端收不到 Trailers。
3. **排查长流中途断开或 `DEADLINE_EXCEEDED`**：长耗时流式 RPC 或双向流请核对路由级 `requestTimeoutMillis` 与 `streamIdleTimeoutSeconds`（以及入站 `idleTimeoutSeconds`），避免空闲超时过短提前关闭流；上游连接失败或超时时，HTTP/2 gRPC 通道会自动映射为对应 `grpc-status`（例如超时映射为 `DEADLINE_EXCEEDED`）。

### 4.4 主动健康检查与 `/healthz` / `/readyz` 排障

1. **上游被误摘除导致 `503 NO_UPSTREAM`**：检查 `rover.gateway.healthCheck` 配置——若 `type: http`，核对 `httpPath`（默认 `/health`）、`expectedStatuses`（默认 `200..299`）、`timeoutMillis`（默认 `1500`）与 `unhealthyThreshold`（默认 `3`）；若上游仅开放 TCP 端口无健康 HTTP 端点，将 `type` 设为 `tcp`。注意主动健康检查默认关闭（`enabled: false`），开启或修改参数需重启 Gateway。
2. **`/readyz` 返回 `503`**：`/healthz` 仅反映进程存活；`/readyz` 在 Gateway 启动未完成或收到停机信号进入优雅摘流（Graceful Shutdown）后会立即返回 `503`，引导 K8s Service / LB 停止新流量导入。若正常运行期持续 `503`，检查启动日志确认端口绑定、路由加载与事务库初始化是否成功。

## 5. 路由返回 502 或 503

502 更常见于上游连接失败或响应异常。503 更常见于无可用实例、资源不足或插件拒绝。

建议先看 Gateway 日志中的路由命中和上游地址，再检查：

在 Admin「指标诊断」选择该路由，可比较版本请求数、5xx、连接失败、超时与上游实例 P95。
无实例/全熔断拒绝属于累计计数，需结合窗口样本判断当前状态；空实例行也可能只是没有流量，不能等同于健康。

- 上游进程是否还在运行。
- 上游端口是否能从 Gateway 所在机器访问。
- Nameserver 实例是否健康。
- 自定义 Filter 是否调用了 `context.reject(...)`。
- 内置限流或自定义限流是否返回了 `429`；熔断全开是 `503 CIRCUIT_OPEN`。

## 6. 配置修改不生效

配置来源按这个顺序理解：

```text
classpath 默认 YAML
  ↓
外部 config/rover-*.yml
  ↓
Admin runtime overlay
```

如果 `rover.gateway.adminEnabled: true`，Admin 保存过的运行时配置会写入 `config/gateway-runtime.overlay.json`。它会在下次启动时覆盖 YAML 中的同名字段。

如果希望重新以 YAML 为准，可以先停止进程，再确认或移除对应 overlay 文件。

## 7. 排障日志怎么开

默认 INFO 会记录启动、热更新、鉴权失败、上游错误和协议错误。请求完成、路由命中、Nameserver TCP 连接变化默认是 DEBUG。

Logback 示例：

```xml
<logger name="com.rover.gateway.core.filter" level="DEBUG"/>
<logger name="com.rover.nameserver.core.server.NameserverServerHandler" level="DEBUG"/>
```

排查结束后建议恢复默认级别，避免长期高频日志影响磁盘和 I/O。

## 8. 性能问题看哪里

先在 Admin 实时仪表盘看流量与资源，再打开「指标诊断」查看全局 P99、路由版本和上游实例；慢请求细节到「请求追踪」查看。
使用步骤与统计口径见 [Admin 手册](./admin-guide.zh-CN.md)。容量评估请看独立的[性能报告与压测方法](./performance-report.zh-CN.md)，其中记录了测试前提、可复现命令和数据解读边界。
