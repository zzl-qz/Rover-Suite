# 生产部署示例

Rover-Suite 定位为轻量单机或中小规模内网/容器化部署。生产部署至少应把业务入口、注册协议端口、管理端口与 Admin 控制台划分在明确的网络边界内。

小团队最短清单（含「是 / 不是」边界）：[小团队上线 10 条](./small-team-go-live.zh-CN.md)。

## 可抄改的配置样例、Helm Chart 与可观测性套件

完整 YAML 模板（含 TLS/mTLS/SNI、主动健康检查、OTLP、SQLite/MySQL/PostgreSQL 存储、路由插件模板、限流与严格安全说明）：

- [`deploy/production/README.md`](../deploy/production/README.md)
- [`deploy/production/rover-nameserver.example.yml`](../deploy/production/rover-nameserver.example.yml)
- [`deploy/production/rover-gateway.example.yml`](../deploy/production/rover-gateway.example.yml)
- [`deploy/production/admin-application.example.yml`](../deploy/production/admin-application.example.yml)
- **Kubernetes Helm Chart**：[`deploy/helm/rover-suite/`](../deploy/helm/rover-suite/Chart.yaml) 与安装说明 [`deploy/helm/README.md`](../deploy/helm/README.md)（内置 HPA、PDB、`/healthz`+`/readyz` 探针、TLS/mTLS Secret 挂载、非 root 只读根文件系统、K8s `Ingress`/`HTTPRoute` Watch RBAC、Redis 集群限流与 ZGC 开关）
- **Grafana + Prometheus 监控告警套件**：[`deploy/observability/README.md`](../deploy/observability/README.md)（`grafana-dashboard-rover-gateway.json` 与 `prometheus-alerts-rover.yml`，100% 对齐 `/_manage/prometheus` 指标）

本地 Docker 一键起见 [`deploy/docker/README.md`](../deploy/docker/README.md)（**仅演示**，勿把 demo token 直接上公网）；单机 systemd unit 示例见 [`deploy/systemd/README.md`](../deploy/systemd/README.md)。

## 原生 BoringSSL TLS、入站/出站 mTLS、HTTP/2 与 gRPC

Gateway 默认 `netty` 引擎已内置原生 BoringSSL（`io.netty:netty-tcnative-boringssl-static:2.0.69.Final`），并**原生支持**：

- **原生 BoringSSL 加速（TLS 1.3 新建握手 +87.1%）**：Linux/macOS 自动启用（`sslProvider=OPENSSL, openSslAvailable=true`），原生库不可用时自动回退 JDK TLS。上线后可通过 `GET /_manage/status` 或 `roverctl doctor` 直接核验（`SSL Provider: OK OPENSSL (BoringSSL, native=true)`）。
- **入站 TLS 1.3 / 1.2、多域名 SNI 与入站 mTLS**：通过 `rover.gateway.tls.*` 配置默认证书、多域名 `sniCerts`（精确与 `*.example.com` 通配）以及入站 mTLS（`clientAuth: NONE | OPTIONAL | REQUIRE`、`trustCertPath`、`forwardClientCertHeaders`）。开启 mTLS 后自动剥离客户端伪造的 `X-Client-Cert-*` 头并向后端透传经 TLS 验真的 `X-Client-Cert-CN` 与 64 位 SHA-256 `X-Client-Cert-Fingerprint`。内置 ALPN 自动协商 `h2` 与 `http/1.1`（明文端口自动探测 `h2c`），并支持 `SniCertRegistry` / `GatewayHttpServer.reloadTls(...)` 原子证书热重载。
- **端到端 HTTPS / WSS / HTTP/2 / gRPC 与出站 mTLS**：默认 `outbound=netty` 原生支持 `http://`、`https://`、`ws://`、`wss://`、`h2://`、`h2c://`、`grpc://`、`grpcs://` 上游，自动携带 SNI、执行 RFC 2818 主机名校验，并支持自定义信任 CA（`outboundTrustCertPath`）与出站 mTLS 客户端证书（`outboundCertPath` + `outboundKeyPath` + 可选 `outboundKeyPassword`）。

```yaml
rover:
  gateway:
    tls:
      enabled: true
      certPath: /etc/rover/certs/server.crt
      keyPath: /etc/rover/certs/server.key
      http2Enabled: true
      clientAuth: REQUIRE               # NONE | OPTIONAL | REQUIRE
      trustCertPath: /etc/rover/certs/client-ca.crt
      forwardClientCertHeaders: true    # 剥离伪造头，透传验真 CN 与 SHA-256 指纹
      outboundTrustCertPath: /etc/rover/certs/upstream-ca.crt
      outboundCertPath: /etc/rover/certs/gateway-client.crt
      outboundKeyPath: /etc/rover/certs/gateway-client.key
```

你既可以直接由 Rover Gateway 终止客户端 HTTPS/mTLS/h2/gRPC，也可以按需在前端叠加云 LB / Nginx（用于边缘 DDoS / L4 负载均衡）；若前置代理，务必配置 `rover.gateway.server.trustedProxies`，确保 `ip-restriction`、`rate-limit` 与每 IP 长连接上限拿到真实客户端 IP。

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

## 多节点实时配置同步与 Admin HA 分布式租约

### 1. 多节点 Gateway 实时配置同步（`rover.gateway.sync.*`）

多副本 Gateway 共享外部 PostgreSQL / MySQL 时，开启 `rover.gateway.sync.*` 即可实现百毫秒内自动热同步路由与插件变更（真 Docker E2E 实测：Redis 7.4 Pub/Sub **57.8 ms**，PostgreSQL 16 `LISTEN/NOTIFY` **88.3 ms**）：

```yaml
rover:
  gateway:
    sync:
      enabled: true
      type: redis                       # redis | postgresql | polling
      channel: rover:config:sync        # Redis 默认值；PG 默认值为 rover_config_sync
      redisHost: redis.internal
      redisPort: 6379
      redisPassword: "${ROVER_REDIS_PASSWORD}"
      # 若 type: postgresql 且已使用 PG storage，可省略 pgUrl 自动复用存储配置
```

跨副本分布式限流（`rate-limit` `policy: redis`）与跨节点代理缓存（`proxy-cache` `store: redis`）底层统一共享 `io.lettuce:lettuce-core:6.3.2.RELEASE` 连接池（支持单机、TLS `rediss://`、Sentinel、Cluster），Redis 故障时自动降级本地 GCRA（0 个 500）。

### 2. Admin HA 主备分布式租约（`rover.cluster.lease.*`）

多副本 `rover-admin` 接入共享 MySQL / PostgreSQL 后，自动通过 `JdbcDistributedLeaseManager`（SQL 表 `rover_cluster_leases`）完成单主抢占、定时续租与防脑裂单调递增 `fencingToken`（真 Docker PostgreSQL E2E 实测：`kill -9` 主节点 `admin-a` 后备节点 `admin-b` 在 TTL 到期后自动接管，`fencingToken` 从 `1 → 2`）：

```yaml
rover:
  cluster:
    lease:
      enabled: true
      node-id: "${HOSTNAME}"            # 每个 Admin 副本唯一标识
      name: rover-admin-leader
      ttl-seconds: 15
      renew-interval-seconds: 5
```

可通过 `GET /api/cluster/lease`（复用已登录 Admin `READ` 鉴权）实时查看当前 `leader`、`ownerId`、`fencingToken` 与过期时间戳。

## Kubernetes Helm 一键部署与 Grafana/Prometheus 可观测套件

### 1. 生产 Helm Chart（`deploy/helm/rover-suite/`）

一键部署多副本生产集群（PostgreSQL + Redis + TLS/mTLS + Generational ZGC + K8s `Ingress`/`HTTPRoute` Watch RBAC）：

```bash
helm upgrade --install rover deploy/helm/rover-suite \
  --namespace rover-system --create-namespace \
  --set global.auth.existingSecretName=rover-auth \
  --set gateway.storage.type=postgresql \
  --set gateway.storage.external.url="jdbc:postgresql://postgres.db.svc.cluster.local:5432/rover_gateway" \
  --set gateway.storage.external.existingSecretName=rover-db-creds \
  --set gateway.redis.enabled=true \
  --set gateway.redis.host="redis-master.redis.svc.cluster.local" \
  --set gateway.redis.existingSecretName=rover-redis-creds \
  --set gateway.tls.enabled=true \
  --set gateway.tls.secretName=rover-gateway-tls \
  --set gateway.tls.clientAuth=OPTIONAL \
  --set gateway.tls.trustCertSecretName=rover-mtls-ca \
  --set gateway.server.reusePort=true \
  --set gateway.jvm.gcMode=zgc-generational \
  --set gateway.k8sSync.enabled=true
```

完整参数表、HPA/PDB 配置与 `helm lint` 校验见 [`deploy/helm/README.md`](../deploy/helm/README.md)。

### 2. Grafana 监控大盘与 Prometheus 告警规则（`deploy/observability/`）

- 在 Grafana v10+ 中导入 [`deploy/observability/grafana-dashboard-rover-gateway.json`](../deploy/observability/grafana-dashboard-rover-gateway.json)，开箱展示 QPS、状态码、P95/P99 延迟、活跃 SSE/WS 流、网关拒绝原因（`inflight_limit`、`circuit_open`、`no_upstream`）、路由维度分布及 JVM 堆/GC 指标；
- 将 [`deploy/observability/prometheus-alerts-rover.yml`](../deploy/observability/prometheus-alerts-rover.yml) 加载到 Prometheus 并采集 `/_manage/prometheus`（采集配置详见 [`deploy/observability/README.md`](../deploy/observability/README.md)）。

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

## 容器容量参考与 Generational ZGC 调优建议

以下数据来自隔离 Docker Linux Epoll 容器实测（`maven:3.9-eclipse-temurin-25`、原生 BoringSSL、`workerThreads` 自动收敛、`io.netty.leakDetection.level=disabled`、默认 `INFO` 日志，每档 3 轮中位数；完整报告见 [性能基准与生产调优指南](./PERFORMANCE_BENCHMARK.zh-CN.md) 与 [性能报告](./performance-report.zh-CN.md)）：

| 容器规格（JVM 参数） | 实测场景 | 中位 QPS / 吞吐 | P50 / P99 延迟 | 稳态容器 RSS |
| --- | --- | --- | --- | --- |
| **2C / 2G**（`-Xms512m -Xmx512m`） | 0 插件 HTTP 透传（`c=50`） | **35.1k ~ 49.5k QPS**（`hey` 15s: 35.1k~35.6k；`roverctl` 最高 49.5k） | P50 `0.61~0.80 ms` / P99 `2.88~3.30 ms` | **~624 MiB** |
| **4C / 4G**（`-Xms1g -Xmx1g`） | 0 ~ 7+1 插件 HTTP 代理链（含 WAF + JWT + W3C） | **50.9k ~ 59.6k QPS**（0 插件 59.6k / 7+1 插件 50.9k~54.4k） | P50 `0.50~0.71 ms` / P99 `1.77~2.82 ms` | **~1.18 ~ 1.20 GiB** |
| **4C / 4G**（`-Xms1g -Xmx1g`） | 原生 BoringSSL HTTPS/TLS 1.3（`EL=true`, `c=32`） | **43.1k ~ 46.0k QPS**（新建 TLS 1.3 握手 **4,247.5 hs/s**，较 JDK **+87.1%**） | P50 `0.59~0.61 ms` / P99 `2.06~2.31 ms` | **~1.18 ~ 1.20 GiB** |
| **4C / 4G**（`-Xms1g -Xmx1g`） | 端到端 `h2c://` 与 `grpc://`（`c=32`, 15s） | `h2c`: **55.4k QPS** / `grpc`: **49.8k QPS** | P99 `1.57~1.85 ms` | **~1.20 GiB** |
| **4C / 4G**（`-Xms1g -Xmx1g`） | 企业插件链（`c=32`, 15s） | Redis Lua 限流 **33.8k** / Redis 缓存 **39.5k** / Gzip 6KB **30.4k** / RS256 **43.1k 热、36.4k 冷** | P50 `0.63~0.85 ms` / P99 `2.15~3.57 ms` | **~1.19 ~ 1.23 GiB** |
| **4C / 4G**（`-Xms1g -Xmx1g`） | 1 MB 大包流式 GET（`c=20`, 12s） | **6.66 ~ 6.98 GB/s**（较无缓冲 Nginx 1.31.11 **+90.3%**） | P50 `2.3 ms` / P99 `6.7 ms` | **~1.20 ~ 1.24 GiB** |

### Generational ZGC 与内核 Socket 调优

- **Generational ZGC（JDK 25 用 `-XX:+UseZGC`；JDK 21 用 `-XX:+UseZGC -XX:+ZGenerational`）**：在 4C/4G Docker `c=256 × 20ms` 慢上游实测中，分代 ZGC 将 **JVM 最大 STW 停顿缩短 170 倍（`6.788 ms → 0.040 ms` / 40 µs）**、**总 STW 耗时降低 97.4%**，且吞吐与 G1GC 持平、CPU 与 RSS 略低。尾延迟敏感生产网关建议优先开启（Helm 支持 `--set gateway.jvm.gcMode=zgc-generational`）。
- **内核 Socket 选项**：Linux Epoll / macOS KQueue 生产环境可按需启用 `rover.gateway.server.reusePort: true` 与 `rover.gateway.server.tcpFastOpen: 256`；`workerThreads` 保持默认 `0` 即可在容器 CPU 配额内自动收敛至 `[2, 16]`。
- **选型建议**：常规中小团队入口起步可直接给 Gateway 分配 **2C/2G（`-Xms512m -Xmx512m`）**；需要高并发 TLS/mTLS、WAF/RS256、gRPC 或大流量流式转发时升级至 **4C/4G（`-Xms1g -Xmx1g -XX:MaxDirectMemorySize=1g`）**。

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
