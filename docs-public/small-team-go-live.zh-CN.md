# 小团队上线 10 条

面向 **单机 / 小规模内网与容器部署** 的最短上线清单。详细配置与探针样例见[生产部署](./production-deployment.zh-CN.md)；配置模板见 [`deploy/production`](../deploy/production/README.md)。

## 适用边界

| 是 | 不是 |
| --- | --- |
| 小团队、内网或容器化单机/多副本 Gateway（2C/2G 实测 **37.9k~41.9k QPS**，4C/4G 0~7 插件 **46.8k~56.7k QPS**，详见 [性能基准](./PERFORMANCE_BENCHMARK.zh-CN.md)） | Nameserver 集群 HA / 跨机房注册表 |
| 内存注册 + 推送与对账 + 主动上游健康检查 | Nameserver 进程挂了自动从磁盘恢复注册表（需业务重注册） |
| 原生入站 TLS/SNI/ALPN `h2`/`h2c` + 端到端 HTTPS/WSS/HTTP/2/gRPC + 12 大内置路由插件（含 WAF/JWT/KeyAuth/限流） | 跨机房全局分布式限流 / 多租户 IAM 平台 |
| 默认零配置 SQLite 单文件存储，多节点可无缝切换 MySQL / PostgreSQL | 替代超大型云厂商全托管 API 平台 |
| 网关原生终止 HTTPS（亦可按需前置云 LB / Nginx 并配 `trustedProxies`） | — |

## 上线 10 条

1. **抄生产样例，勿抄 demo。** 使用 `deploy/production/*.example.yml`，替换全部 `REPLACE_*`、内网 IP 与路由。
2. **开启严格安全并修改默认口令。** 设置 `ROVER_STRICT_SECURITY=true`（空 token 拒绝启动）；首次启动 Admin 前设置 `ROVER_ADMIN_BOOTSTRAP_PASSWORD`，或首次登录后立刻改掉默认 `admin` 密码（登录接口自带防爆破限流）。
3. **管理面与业务面隔离。** Nameserver 协议口（8888）/ 管理口（8889）、Gateway `/_manage/**`、Admin（9090）与 Actuator（默认 `127.0.0.1:9091`）仅限内网或运维网段，Admin 不挂公网。
4. **协议 token 与管理 token 分开。** 均用长随机串；单个 Admin 的 `admin-token` 需与所管理 Gateway/Nameserver 的 `adminToken` 一致。
5. **按需配置原生 TLS 与关闭闲置入口。** 需要 HTTPS/h2/gRPC 时直接开启 `rover.gateway.tls.*`（如前置了云 LB/Nginx 则同步配置 `server.trustedProxies`）；无跨语言 HTTP 注册/发现需求时保持 `clientApiEnabled: false`，无跨域需求保持 `cors.enabled: false`。
6. **选定存储并按规范备份。** 单机直接用默认 SQLite（Gateway `routes.overlay.json.state.db`、Admin `./rover-logs/rover.db`）；多节点直接切换 `storage.type` 为 `mysql` 或 `postgresql`。升级前跑 `deploy/scripts/backup-overlays.sh`，并另行备份 SQLite/外置库与 Admin `master.key`。
7. **固定启动顺序。** Nameserver → Gateway → 业务服务 / Admin；systemd 示例见 [`deploy/systemd/README.md`](../deploy/systemd/README.md)。
8. **把探针与主动探活接入运维体系。** Kubernetes 使用免鉴权 `GET /healthz`（存活）与 `GET /readyz`（就绪/优雅摘流），监控面配合 `GET /_manage/health`（带 token）；按需开启 `rover.gateway.healthCheck.*` 主动剔除故障上游；上线前后跑一遍 `roverctl doctor`。
9. **保持默认 `INFO` 日志与合理资源规格。** 内置 `logback.xml` 默认 `INFO`（`-Drover.log.level=INFO`），`workerThreads` 保持 `0` 自动收敛 `[2, 16]`；常规入口建议 2C/2G（`-Xms512m -Xmx512m`，稳态 RSS ~624 MiB）起步，高并发 TLS/WAF/gRPC/大包流式建议 4C/4G（`-Xms1g -Xmx1g`，稳态 RSS ~1.17~1.25 GiB）。
10. **接受内存注册边界。** Nameserver 进程停止后实例表清空，恢复依赖业务重注册或滚动重启，不按「静默 HA」理解。

做完 1～10 仍卡 404/502/注册，走[故障排查](./troubleshooting.zh-CN.md)。发布版本前再过一遍[发布检查清单](./release-checklist.zh-CN.md)。
