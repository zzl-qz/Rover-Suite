# 生产部署示例

Rover-Suite 定位为轻量单机或中小规模内网/容器化部署。生产部署至少应把业务入口、注册协议端口、管理端口与 Admin 控制台划分在明确的网络边界内。

小团队最短清单（含「是 / 不是」边界）：[小团队上线 10 条](./small-team-go-live.zh-CN.md)。

## 可抄改的配置样例

完整 YAML 模板（含 TLS/SNI、主动健康检查、OTLP、SQLite/MySQL/PostgreSQL 存储、路由插件模板、限流与严格安全说明）：

- [`deploy/production/README.md`](../deploy/production/README.md)
- [`deploy/production/rover-nameserver.example.yml`](../deploy/production/rover-nameserver.example.yml)
- [`deploy/production/rover-gateway.example.yml`](../deploy/production/rover-gateway.example.yml)
- [`deploy/production/admin-application.example.yml`](../deploy/production/admin-application.example.yml)

本地 Docker 一键起见 [`deploy/docker/README.md`](../deploy/docker/README.md)（**仅演示**，勿把 demo token 直接上公网）；单机 systemd unit 示例见 [`deploy/systemd/README.md`](../deploy/systemd/README.md)。

## TLS、HTTP/2、gRPC 与网络拓扑

Gateway 默认 `netty` 引擎已**原生支持**：

- **入站 TLS 1.3 / 1.2 终止与多域名 SNI**：通过 `rover.gateway.tls.*` 配置默认证书与多域名 `sniCerts`（支持精确域名与通配符 `*.example.com`），内置 ALPN 自动协商 `h2` 与 `http/1.1`（明文端口同样支持自动探测 `h2c`），运行期可通过 `SniCertRegistry` / `GatewayHttpServer.reloadTls(...)` 原子热重载证书；
- **端到端 HTTPS / WSS / HTTP/2 / gRPC 出站**：默认 `outbound=netty` 原生支持 `http://`、`https://`、`ws://`、`wss://`、`h2://`、`h2c://`、`grpc://`、`grpcs://` 上游，自动携带 SNI 并做 RFC 2818 主机名校验（私有 CA 通过 `rover.gateway.tls.outboundTrustCertPath` 注入，无需切换到旧版 `jdk` 出站）。

你既可以直接由 Rover Gateway 终止客户端 HTTPS/h2/gRPC，也可以按需在前端叠加云 LB / Nginx（用于边缘 DDoS / L4 负载均衡）；若前置代理，务必配置 `rover.gateway.server.trustedProxies`，确保 `ip-restriction`、`rate-limit` 与每 IP 长连接上限拿到真实客户端 IP。

## 最小安全加固配置

1. **开启严格安全**：在正式机设置 `ROVER_STRICT_SECURITY=true`（或 `-Drover.strictSecurity=true`），空 `adminToken` 或空 Nameserver 协议 `token` 会直接拒绝启动。
2. **协议 token 与管理 token 分离**：均使用长随机串。当前单个 Admin 持有一个 `rover.admin.admin-token`，同时管理 Gateway 与 Nameserver 时该值需与两端 `adminToken` 一致。
3. **修改 Admin 默认口令并启用防爆破**：首次建库前通过环境变量 `ROVER_ADMIN_BOOTSTRAP_PASSWORD`（对应 `rover.admin.bootstrap-password`）指定强口令；开启 `rover.agent.production-mode=true` 时将直接禁止默认 `admin/admin`。已建库环境首次登录后务必在控制台弹窗或 `POST /api/auth/password` 改密（自动轮换会话 ID）。Admin 登录接口内置按「来源 IP + 账号」的防爆破限流（5 分钟内失败 10 次触发锁定）。
4. **管理面隔离与主密钥独立**：Nameserver 管理口（`8889`）、Gateway `/_manage/**`、Admin 控制台（`9090`）与 Actuator 管理口（默认绑定 `127.0.0.1:9091`）仅限运维网段或本机访问。若启用了 Ops Agent 模型加密，设置 `ROVER_ADMIN_MASTER_KEY` 或把 `master-key-file` 放到独立卷。
5. **关闭不用的入口**：无跨语言服务注册/发现需求时设 `rover.nameserver.clientApiEnabled: false`；无浏览器跨域需求时设 `rover.gateway.cors.enabled: false`。

```bash
export ROVER_STRICT_SECURITY=true
export ROVER_ADMIN_BOOTSTRAP_PASSWORD="REPLACE_WITH_STRONG_ADMIN_PASSWORD"
# 或 JVM：java -Drover.strictSecurity=true -jar ...
```

```yaml
rover:
  nameserver:
    bindHost: 10.0.10.11
    manageBindHost: 10.0.10.11
    token: "REPLACE_WITH_LONG_PROTOCOL_TOKEN"
    adminToken: "REPLACE_WITH_LONG_MANAGEMENT_TOKEN"
    clientApiEnabled: false
  gateway:
    port: 443
    adminToken: "REPLACE_WITH_LONG_MANAGEMENT_TOKEN"
    server:
      bindHost: 10.0.10.12
      workerThreads: 0 # 0=自动按 CPU 收敛至 [2, 16]
    tls:
      enabled: true
      certPath: /etc/rover/certs/default.crt
      keyPath: /etc/rover/certs/default.key
      http2Enabled: true
    cors:
      enabled: false
```

## 存储选型：单节点 SQLite vs 多节点 MySQL / PostgreSQL

Gateway（路由变更回执、实例隔离、配置动作）与 Admin（运行证据、遥测、账号、Agent 状态）均已支持统一多数据库抽象：

| 部署形态 | 推荐引擎 | 默认落盘 / 配置要点 | 备份策略 |
| --- | --- | --- | --- |
| **单机 / 小团队默认** | `sqlite`（默认，零配置） | Gateway 默认 `config/routes.overlay.json.state.db`（附 `.fence.json` 见证文件）；Admin 默认 SQLite WAL `./rover-logs/rover.db` | 先停进程或使用 `sqlite3 .backup` 做一致性备份，勿在写入中直接粗暴拷贝 WAL 散文件 |
| **多节点共享 / 集中式生产** | `mysql`（MySQL 8）或 `postgresql`（PostgreSQL 16） | 在 `rover.gateway.storage.*` 与 `rover.admin.storage.*` 填入 `type`、`url`、`username`、`password`、`maxPoolSize`（默认 `10`），启动自动建表/迁移 | 使用数据库标准逻辑/物理备份（`mysqldump` / `pg_dump`），多节点共享同一状态库 |
| **历史兼容** | `h2` | 仅用于兼容早期 `<path>.mv.db` 文件平滑迁移 | 迁移完成后建议切至 `sqlite` / `mysql` / `postgresql` |

## Kubernetes 探针、主动健康检查与启动顺序

### 1. 启动顺序与故障窗口

1. **先 Nameserver，再 Gateway，再业务服务 / Admin。**
2. Nameserver 短暂不可用时，Gateway 对**已缓存**的服务实例仍可正常转发；恢复后通过推送与周期对账自动对齐。
3. Nameserver 当前为单机内存注册表，进程崩溃重启后需业务重新注册（不是静默集群 HA）。

### 2. Kubernetes `/healthz` 与 `/readyz` 探针

Gateway 业务端口内置免鉴权 K8s 探针（不占用业务在途许可）：

| 端点 | 鉴权 | 响应与语义 |
| --- | --- | --- |
| `GET /healthz` | 免鉴权 | 存活探针（`livenessProbe`）：正常 `200 {"status":"UP"}`，关闭终态 `503 {"status":"DOWN"}` |
| `GET /readyz` | 免鉴权 | 就绪探针（`readinessProbe`）：可接流 `200 {"status":"READY"}`，进入优雅摘流立即 `503 {"status":"DRAINING"}` |
| `GET /_manage/health` | 管理 token | 管理面健康检查：`{"status":"UP","component":"..."}` |
| `GET /_manage/status` | 管理 token | 组件详细状态（路由数、实例数、传输层等） |

Kubernetes Deployment 探针参考（开启 TLS 时把 `scheme` 设为 `HTTPS`）：

```yaml
livenessProbe:
  httpGet:
    path: /healthz
    port: 80
  initialDelaySeconds: 10
  periodSeconds: 10
readinessProbe:
  httpGet:
    path: /readyz
    port: 80
  initialDelaySeconds: 5
  periodSeconds: 5
  failureThreshold: 2
```

### 3. 主动上游健康检查

除被动熔断外，生产建议按需开启 `rover.gateway.healthCheck.*`（默认关闭，未开启零线程开销），定期对静态/动态上游实例发起 TCP 或 HTTP 探活并在连续失败达到 `unhealthyThreshold` 时自动摘除：

```yaml
rover:
  gateway:
    healthCheck:
      enabled: true
      type: http          # tcp | http
      httpPath: /health
      intervalMillis: 5000
      timeoutMillis: 1500
      unhealthyThreshold: 3
      healthyThreshold: 2
      expectedStatuses: [200, 204]
```

## 容器容量参考（Docker 实测基线）

以下数据来自 Phase 2 Docker Linux 容器独占零噪音实测（Netty Epoll、`workerThreads` 自动收敛、`io.netty.leakDetection.level=disabled`、默认 `INFO` 日志，每档 3 轮中位数，详见 [性能基准与生产调优指南](./PERFORMANCE_BENCHMARK.zh-CN.md)）：

| 容器规格（JVM 参数） | 实测场景 | 中位 QPS / 吞吐 | P50 / P99 延迟 | 稳态容器 RSS |
| --- | --- | --- | --- | --- |
| **2C / 2G**（`-Xms512m -Xmx512m`） | 0 插件 HTTP 透传（`hey c=50`） | **37.9k ~ 41.9k QPS**（`EL=false`: 37,879 / `EL=true`: 41,940） | P50 `0.80 ms` / P99 `3.30~5.20 ms` | **~624 MiB** |
| **4C / 4G**（`-Xms1g -Xmx1g`） | 0 ~ 7 插件 HTTP 代理链（含 WAF + JWT + W3C） | **46.8k ~ 56.7k QPS**（0 插件 55.8k / 5 插件 56.7k / 7 插件 46.8k~50.4k） | P50 `0.50~0.69 ms` / P99 `1.66~2.85 ms` | **~1.17 ~ 1.20 GiB** |
| **4C / 4G**（`-Xms1g -Xmx1g`） | 入站原生 HTTPS/TLS 代理（`EL=true`, `c=32`） | **38.3k QPS** | P50 `0.64 ms` / P99 `2.29 ms` | **~1.19 GiB** |
| **4C / 4G**（`-Xms1g -Xmx1g`） | 端到端 `h2c://` 多路复用（`c=32`） | **37.4k QPS** | P50 `0.75 ms` / P99 `2.34 ms` | **~1.21 GiB** |
| **4C / 4G**（`-Xms1g -Xmx1g`） | 端到端 `grpc://`（`grpc-status: 0`, `c=32`） | **33.9k QPS** | P50 `0.83 ms` / P99 `2.65 ms` | **~1.22 GiB** |
| **4C / 4G**（`-Xms1g -Xmx1g`） | 1 MB 大包流式 GET（`c=20`） | **6.87 GB/s**（`6,870.5 req/s`，直连保留率 `88.1%`） | P50 `2.4 ms` | **~1.23 ~ 1.25 GiB** |

> 选型建议：常规中小团队入口起步可直接给 Gateway 分配 **2C/2G（`-Xms512m -Xmx512m`）**；需要高并发 TLS/WAF/gRPC 或大流量流式转发时升级至 **4C/4G（`-Xms1g -Xmx1g -XX:MaxDirectMemorySize=1g`）**。`workerThreads` 保持默认 `0` 即可在容器配额内自动收敛至 `[2, 16]`。

## 日志配置（默认 `INFO`）

Gateway 与 Nameserver 均内置 `logback.xml`，默认根级别为 `INFO`（`io.netty` 与 `com.zaxxer.hikari` 固定 `WARN`），可通过 `-Drover.log.level=DEBUG` 临时提高全局级别，或单独在自定义 Logback 配置中仅打开目标 logger：

```xml
<logger name="com.rover.gateway.core.filter.AccessLogFilter" level="DEBUG"/>
<logger name="com.rover.gateway.core.filter.RouteMatchFilter" level="DEBUG"/>
<logger name="com.rover.gateway.core.filter.UpstreamSelectFilter" level="DEBUG"/>
<logger name="com.rover.gateway.core.filter.ProxyForwardFilter" level="DEBUG"/>
<logger name="com.rover.nameserver.core.server.NameserverServerHandler" level="DEBUG"/>
```

如需彻底不装配访问日志过滤器以减少热路径分支，可设 `rover.gateway.filters.accessLog: false`。

## 升级前检查与 `roverctl doctor` 巡检

- **备份配置与存储**：
  - 跑 `./deploy/scripts/backup-overlays.sh`（备份 YAML 与 `*-runtime.overlay.json`）；
  - 单机 SQLite 模式另行备份 Gateway `config/routes.overlay.json.state.db`（及 `.fence.json`）与 Admin `./rover-logs/rover.db`（备份前停进程或使用 SQLite 在线备份）；MySQL / PostgreSQL 模式在升级前完成数据库快照；
  - 独立备份 Admin 模型配置与主密钥（`master.key` / `ROVER_ADMIN_MASTER_KEY`）。
- **上线前后一键诊断**：使用 [`roverctl`](ROVERCTL.zh-CN.md) 执行全栈巡检，自动核验 Gateway 与 Nameserver 健康态、已注册插件、实例隔离与自检项：

```bash
roverctl doctor \
  --gateway http://GW_HOST:80 \
  --nameserver http://NS_HOST:8889 \
  --token YOUR_ADMIN_TOKEN
```

- 滚动升级期间保持协议 token 与管理 token 不变；登录后检查 Admin `/api/overview`、路由数、健康实例数与错误率（鉴权说明见 [Admin API](./admin-api.zh-CN.md#鉴权会话与-csrf)）。
- 本地发布冒烟：`./deploy/scripts/smoke-compose.sh`（需本机 Docker）。
