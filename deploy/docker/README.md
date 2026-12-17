# Docker Compose 本地一键启动

需要 Docker Desktop 24+（或 OrbStack / Docker Engine）与 Compose v2。所有 `Dockerfile.*` 均基于 `maven:3.9-eclipse-temurin-17` 多阶段构建对应模块的 `target/app.jar`，运行在 `eclipse-temurin:17-jre` 镜像中。

此示例用于**本地验收**，启动四个容器：Nameserver、Gateway、Admin 和 demo 服务。默认只发布本机端口，配置中的 token **仅用于演示**，生产环境必须替换。

```bash
cd deploy/docker
docker compose up --build
```

访问：

- Admin: <http://127.0.0.1:9090>
- Gateway demo: <http://127.0.0.1:8080/api/hello>
- Gateway 探针（免鉴权）: <http://127.0.0.1:8080/healthz> / <http://127.0.0.1:8080/readyz>
- Nameserver HTTP: <http://127.0.0.1:8889>

Gateway 动态路由使用 `targets: [{serviceName, group, weight}]`；本例未指定 group，目标权重为 100。在 Admin「指标诊断」查看全局 P99 和完整上游；路由「诊断」入口可查看版本与实例窗口指标。`smoke-compose.sh` 会以默认 `admin` 账号登录，再检查 overview 和完整指标；自定义账号可设置 `SMOKE_ADMIN_USER`、`SMOKE_ADMIN_PASSWORD`。操作与统计口径见 [Admin 使用手册](../../docs-public/admin-guide.zh-CN.md)。

停止并清理：

```bash
docker compose down
```

## 姿态说明与容器生产挂载要点

| 项 | 本 Compose 演示 | 容器化生产建议 |
| --- | --- | --- |
| token | 固定 demo 串 | 随机长串，见 [`../production/README.md`](../production/README.md) |
| 严格安全与初始口令 | 未开 | `ROVER_STRICT_SECURITY=true` + `ROVER_ADMIN_BOOTSTRAP_PASSWORD` |
| Gateway / Admin 存储 | Admin 挂载 `admin-data:/app/rover-logs`（SQLite WAL `rover.db`）；Gateway 的 `/app/config` 为 `:ro` | 单节点持久化 Gateway SQLite 时，额外挂可写卷（如 `gateway-data:/app/data` 并配 `rover.gateway.storage.path: /app/data/rover-gateway.db`）；多节点直接设 `storage.type=mysql` 或 `postgresql` |
| 原生 TLS / SNI 证书 | 演示未开 TLS | 只读挂载证书卷（如 `./certs:/etc/rover/certs:ro`）并在 `rover-gateway.yml` 启用 `rover.gateway.tls.*` |
| 容器探针 | — | 使用免鉴权 `GET /healthz`（存活）与 `GET /readyz`（就绪/优雅摘流），不占业务在途许可 |
| 线程与日志 | 默认 `workerThreads=0`、`INFO` 日志 | Linux 容器自动激活 Netty Epoll，`workerThreads=0` 按容器 CPU 配额自动收敛 `[2, 16]`；默认 `logback.xml` 根级别 `INFO`（`-Drover.log.level=INFO`） |
| CORS / HTTP API | 便于本机调试全部开启 | 按需开启，无需求则关；管理口与 Admin 勿暴露公网 |

**勿把本演示配置直接用于公网。** 生产部署请参考 [`../production/README.md`](../production/README.md)、Kubernetes [`../helm/README.md`](../helm/README.md)、监控大盘 [`../observability/README.md`](../observability/README.md) 与 [`docs-public/production-deployment.zh-CN.md`](../../docs-public/production-deployment.zh-CN.md)。

## 本机验收脚本

```bash
# 仓库根目录
./deploy/scripts/smoke-compose.sh
# 排障时保留容器：SMOKE_KEEP=1 ./deploy/scripts/smoke-compose.sh
```

`smoke-compose.sh` 验证幸福路径：启动后 `/api/hello`、Admin 登录与核心接口正常。

观察服务发现故障摘除行为（追加启动 `demo-b`）：

```bash
./deploy/scripts/demo-fault.sh
# 排障时保留：FAULT_KEEP=1 ./deploy/scripts/demo-fault.sh
```

历史对照记录（`20260826-155804` 本机 Compose 样本，非 SLA）：

| 场 | 做法 | 本场 |
| --- | --- | --- |
| 1 | 20 次 hello | 10 / 10 交替 |
| 2 | `docker stop` 其中一个 | 立刻躲开（注销） |
| 3 | `docker kill` 其中一个 | 立刻躲开（TCP 断连，Nameserver 清临时实例） |
| 3b | `docker pause` 其中一个 | 约 **35s** 躲开（连接还在、心跳停；过期 30s + 检查 5s） |
| 4 | 停 Nameserver | 约 2s 内仍可转到缓存里的两个实例 |
| 5 | 停最后一个实例 | 立刻 502；历史旧版约 **17s** 首次 `503 NO_UPSTREAM` |

> 说明：当前实现已接纳更新 revision 的空推送并立即清空该组，历史场景 5 的约 17 秒仅留作旧版对照；只有丢失推送、连接中断或旧包被拒时才靠周期对账修复。强杀快不代表心跳超时为 0，心跳过期请以「连接还在、心跳停」验证。

`hello` 响应里的 `host` 来自 `rover.nameserver.host`，用来区分两个 demo。默认四件套仍只有一个 demo，日常 `docker compose up` 无需叠加 `docker-compose.fault.yml`。

## 容器限额压测与实测容量参考

### 1. Docker 4C/4G & 2C/2G 独占压测参考（Wave 2 & Phase 3 实测）

在 Linux 容器（Netty Epoll + 原生 BoringSSL、`workerThreads` 自动收敛、默认 `INFO` 日志）下，Gateway 实测容量参考（3 轮中位数，完整数据与调优参数见 [`docs-public/PERFORMANCE_BENCHMARK.zh-CN.md`](../../docs-public/PERFORMANCE_BENCHMARK.zh-CN.md)）：

- **2C/2G（`-Xms512m -Xmx512m`）**：0 插件 HTTP 透传（`c=50`）最高 **49.5k QPS**（`hey` 15s 稳态 `35.6k @ 105% CPU`，P50 `0.61–0.80 ms`），稳态容器 RSS **~624 MiB**；
- **4C/4G（`-Xms1g -Xmx1g`）**：0 插件直通 **59.6k QPS**、7+1 插件 WAF+JWT+W3C 链 **50.9k ~ 54.4k QPS**、原生 BoringSSL TLS 1.3 Keep-Alive **43.1k ~ 46.0k QPS**（全握手 **4,247.5 hs/s**，`+87.1%`）、端到端 `h2c://` **55.4k QPS**、端到端 `grpc://` **49.8k QPS**、1 MB 流式 GET **6.50 GiB/s**（同机对比 Nginx 带宽 `+90.3%`），稳态容器 RSS **~1.17 ~ 1.25 GiB**。

### 2. 小团队限额 Compose 脚本（无 Admin）

仅启动 **Gateway + Nameserver + demo**，限制 CPU/内存模拟资源受限环境（不启 Admin 避免抢占资源）：

```bash
brew install hey   # 只需一次
# small 档：约 4C8G 限额
./deploy/scripts/bench-small-team.sh
# tiny 档：约 2C4G 限额
BENCH_PROFILE=tiny ./deploy/scripts/bench-small-team.sh
# 保留运行环境便于排查：BENCH_KEEP=1 ./deploy/scripts/bench-small-team.sh
```

限额编排文件：

- [`docker-compose.perf-small.yml`](./docker-compose.perf-small.yml)
- [`docker-compose.perf-tiny.yml`](./docker-compose.perf-tiny.yml)

脚本同时测试经 Gateway（`8080`）与直连 demo（`8082`）两路对照，完整解读见 [`docs-public/performance-report.zh-CN.md`](../../docs-public/performance-report.zh-CN.md) 与 [`docs-public/PERFORMANCE_BENCHMARK.zh-CN.md`](../../docs-public/PERFORMANCE_BENCHMARK.zh-CN.md)。

升级前备份配置：

```bash
./deploy/scripts/backup-overlays.sh deploy/docker/config
```
