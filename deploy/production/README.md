# 小团队单机 / 内网生产配置样例

本目录是**可抄改的生产姿态模板**，不是 Docker Compose 演示配置。

- 演示一键起：[`../docker/README.md`](../docker/README.md)（固定 demo token，勿直接上公网）
- 完整部署指南：[`../../docs-public/production-deployment.zh-CN.md`](../../docs-public/production-deployment.zh-CN.md)
- 配置项总表：[`../../docs-public/configuration-reference.zh-CN.md`](../../docs-public/configuration-reference.zh-CN.md)

## 目录清单与构建产物

| 文件 | 用途 |
| --- | --- |
| [`rover-nameserver.example.yml`](rover-nameserver.example.yml) | Nameserver 内网生产配置样例 |
| [`rover-gateway.example.yml`](rover-gateway.example.yml) | Gateway 生产配置样例（含原生 TLS/SNI、主动健康检查、OTLP、SQLite/MySQL/PG 存储与 12 插件模板示例） |
| [`admin-application.example.yml`](admin-application.example.yml) | Admin Spring Boot 生产配置样例（含 `storage.*` 与独立回环 Actuator Prometheus 端口） |
| [`agent-telemetry.example.yml`](agent-telemetry.example.yml) | Ops Agent 外部遥测源追加配置示例 |
| [`prometheus-agent.rules.yml`](prometheus-agent.rules.yml) | Prometheus 告警规则模板（覆盖队列、任务失败/拒绝、模型故障与停滞） |

仓库根目录执行 `mvn -DskipTests package` 后，三个可执行产物固定位于：

- `rover-nameserver-bootstrap/target/app.jar`
- `rover-gateway-bootstrap/target/app.jar`
- `rover-admin/target/app.jar`

## 用法

1. 复制样例到运行目录（避免提交真实 token 与私钥）：

```bash
mkdir -p config
cp deploy/production/rover-nameserver.example.yml config/rover-nameserver.yml
cp deploy/production/rover-gateway.example.yml config/rover-gateway.yml
# Admin（可选）
cp deploy/production/admin-application.example.yml /path/to/admin/config/application.yml
```

2. 替换占位符与网络绑定：
   - 把所有 `REPLACE_*` 换成足够长的随机串；协议 token 与管理 token 分开。当前同一 Admin 同时管理两端时，其 `rover.admin.admin-token` 需与 Gateway / Nameserver 的 `adminToken` 一致；Gateway 的 `discovery.nameserver.token` 需与 Nameserver 的 `token` 一致。
   - 把 `bindHost` / `manageBindHost` 改成内网 IP（样例中为 `10.0.10.x`）。

3. 原生 TLS、存储与线程参数：
   - **原生 TLS/SNI/HTTP/2**：Gateway 默认 `netty` 出站已完整支持 `http/https/ws/wss/h2/h2c/grpc/grpcs`；如需网关直接终止客户端 HTTPS，在 `rover-gateway.yml` 中开启 `rover.gateway.tls.enabled: true` 并配置 PEM `certPath` / `keyPath`（及可选 `sniCerts`），无需为 `https://` 上游切换旧版 `jdk` 出站。
   - **存储选型**：Gateway 与 Admin 默认均为零配置 **SQLite** 单文件（Gateway 为 `config/routes.overlay.json.state.db`，Admin 为 `./rover-logs/rover.db`）；多节点共享状态时直接把 `storage.type` 改为 `mysql` 或 `postgresql` 并填写 JDBC `url`/`username`/`password`。
   - **线程与日志**：`rover.gateway.server.workerThreads` 默认 `0` 自动收敛在 `[2, 16]`；内置 `logback.xml` 默认根级别为 `INFO`（`-Drover.log.level=INFO`），无需在生产开启全量 `DEBUG`。

4. 正式机开启严格安全与初始口令保护：

```bash
export ROVER_STRICT_SECURITY=true
export ROVER_ADMIN_BOOTSTRAP_PASSWORD="REPLACE_WITH_STRONG_ADMIN_PASSWORD"
# 或 JVM：-Drover.strictSecurity=true -Drover.log.level=INFO
```

5. 启动顺序：**先 Nameserver，再 Gateway，再业务服务 / Admin**（Admin 只放运维网段；首次登录后确认已替换默认口令，若开启模型加密请独立保管 `ROVER_ADMIN_MASTER_KEY`）。

6. 生产 Admin 样例默认开启 Prometheus 指标并将 Actuator 绑定在 `127.0.0.1:9091`（不经登录会话认证，仅供同机 Prometheus 或受控代理抓取，勿暴露到公网或业务网卡）。加载 [`prometheus-agent.rules.yml`](prometheus-agent.rules.yml) 前按本机队列配置与监控路由规范调整阈值。

## 探活、巡检与备份

- **Kubernetes / LB 探针（免鉴权）**：Gateway 业务口原生提供 `GET /healthz`（存活：`200 UP` / `503 DOWN`）与 `GET /readyz`（就绪：`200 READY` / 优雅摘流立即 `503 DRAINING`），不占业务在途许可；
- **管理面探活（需 `X-Rover-Admin-Token`）**：`GET /_manage/health` 与 `GET /_manage/status`；
- **上线巡检**：使用 [`roverctl doctor`](../../docs-public/ROVERCTL.zh-CN.md) 一次性核验 Gateway/Nameserver 健康、已注册插件、实例隔离与自检；
- **备份**：`../scripts/backup-overlays.sh` 覆盖 YAML 与 `*-runtime.overlay.json`；单机 SQLite 库（Gateway `.state.db` 与 Admin `rover.db`）需停进程或使用 SQLite 在线备份，MySQL / PostgreSQL 使用标准数据库快照；Admin 模型配置与主密钥独立备份；
- **其他相关**：systemd 示例见 [`../systemd/README.md`](../systemd/README.md)，本地冒烟见 `../scripts/smoke-compose.sh`。
