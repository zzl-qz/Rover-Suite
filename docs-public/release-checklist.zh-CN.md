# 发布前检查清单

[English](./release-checklist.md) · [文档索引](./README.md)

正式发布前，建议在干净工作区、目标 JDK（17+）和目标 Docker 环境中完成以下检查：

## 1. 代码质量、多语言构建与测试

```bash
# 升级前备份配置、overlay 与持久化数据库（指向你的 config 目录）
./deploy/scripts/backup-overlays.sh
# 或：./deploy/scripts/backup-overlays.sh deploy/docker/config

# Java Checkstyle 0 违规门禁 + 打包 + 依赖树
mvn -o checkstyle:check
mvn -DskipTests package
mvn dependency:tree -DoutputFile=target/dependency-tree.txt

# Admin 前端 JS 测试（Node 18+）
node --test rover-admin/src/test/js/*.test.cjs

# 多语言工具链与 SDK 构建测试（离线零外部依赖）
(cd roverctl && cargo test --offline && cargo build --release --offline)
(cd ext-runners/rust-runner && cargo test --offline)
python3 -m unittest ext-runners/python-runner/test_runner.py
python3 -m unittest clients/python/test_rover_nameserver.py
node --test clients/node/rover-nameserver.test.mjs
(cd clients/go && go test ./...)

# 一键冒烟（build → up → health/overview/业务路径 → down）
./deploy/scripts/smoke-compose.sh
```

也可以逐步手跑（含 K8s 探针与 `roverctl doctor`）：

```bash
docker compose -f deploy/docker/docker-compose.yml build
docker compose -f deploy/docker/docker-compose.yml up -d
curl -fsS http://127.0.0.1:8080/healthz
curl -fsS http://127.0.0.1:8080/readyz
curl -fsS -H "X-Rover-Admin-Token: rover-compose-gateway-admin-token" \
  http://127.0.0.1:8889/_manage/health
curl -fsS -H "X-Rover-Admin-Token: rover-compose-gateway-admin-token" \
  http://127.0.0.1:8080/_manage/health
# 如已构建 roverctl，可一键巡检集群健康、插件注册与指标自检：
./roverctl/target/release/roverctl doctor \
  --gateway http://127.0.0.1:8080 \
  --nameserver http://127.0.0.1:8889 \
  --token rover-compose-gateway-admin-token
jar=$(mktemp)
token=$(curl -fsS -c "$jar" http://127.0.0.1:9090/api/auth/status | sed -E 's/.*"csrfToken"[[:space:]]*:[[:space:]]*"([^"]*)".*/\1/')
curl -fsS -b "$jar" -c "$jar" --data-urlencode 'username=admin' \
  --data-urlencode 'password=admin' --data-urlencode "_csrf=$token" http://127.0.0.1:9090/login
curl -fsS -b "$jar" http://127.0.0.1:9090/api/overview
curl -fsS -b "$jar" http://127.0.0.1:9090/api/metrics
curl -fsS -b "$jar" 'http://127.0.0.1:9090/api/metrics/routes?routeId=demo-api&range=300'
rm -f "$jar"
curl http://127.0.0.1:8080/api/hello
docker compose -f deploy/docker/docker-compose.yml down
```

上面使用本地演示默认账号；记录库中的账号不同时，冒烟脚本可通过 `SMOKE_ADMIN_USER`、
`SMOKE_ADMIN_PASSWORD` 覆盖。组件管理 token 不用于 Admin 会话登录。

## 2. 存储、TLS 与探针核验

- **持久化存储**：确认 Admin（`rover.admin.storage.type`，默认 SQLite WAL `./rover-logs/rover.db`）与 Gateway（`rover.gateway.storage.type`，默认 SQLite 单文件 `config/routes.overlay.json.state.db`）在目标部署模式（嵌入式 SQLite 或外置 MySQL / PostgreSQL）下均已做升级前备份并可读写。
- **原生 TLS / SNI 与协议**：开启 `rover.gateway.tls.enabled: true` 的环境已核对默认 `certPath`/`keyPath`、多域名 `sniCerts`、ALPN `h2`/`http/1.1` 及出站 `outboundTrustCertPath`（生产严禁保留 `outboundInsecureSkipVerify: true`）。
- **探针与优雅摘流**：确认 K8s / 负载均衡器已分别对接 `/healthz`（存活）与 `/readyz`（就绪，停机摘流立即回 `503`）；若启用主动健康检查（`rover.gateway.healthCheck`），已确认 `type` / `httpPath` / 阈值与上游一致。
- **管理口与账号安全**：正式环境已设置强管理口/协议 token，开启 `ROVER_STRICT_SECURITY=true`，并已修改 Admin 默认口令（`usingDefaultPassword=false`）。

## 3. 构件和许可证

- 为源码创建与版本号一致的 Git tag。
- 发布 JAR（及可选 `roverctl` 单二进制）、SHA256 校验文件、依赖树、变更记录、`LICENSE` 和 `NOTICE`。
- 用 CycloneDX 生成对应 Tag 的 SBOM，例如：

  ```bash
  mvn org.cyclonedx:cyclonedx-maven-plugin:2.8.1:makeAggregateBom
  ```

- 检查 SBOM 中的许可证和已知漏洞，并确认前端 ECharts、Vue、Logo、图片和字体的来源说明完整
  （Admin 脚本在 `rover-admin/.../static/vendor/`，不再依赖公网 CDN）。
- 避免提前提交不对应正式 Tag 的静态 SBOM；SBOM 需要反映该版本实际依赖图。

## 4. 文档和演示

- 中英文 README、Admin 使用手册、API、配置、部署、故障排查、插件（含 [`ROUTE_PLUGINS.zh-CN.md`](./ROUTE_PLUGINS.zh-CN.md)）、[`ROVERCTL.zh-CN.md`](./ROVERCTL.zh-CN.md)、[`CODEBASE_TOUR.zh-CN.md`](./CODEBASE_TOUR.zh-CN.md) 和兼容性说明已同步。
- Admin 截图中的地址、服务名、时间、实例和请求数据已确认是演示数据或完成脱敏。
- 架构 GIF、PNG 和交互 HTML 来自同一份源图；指标诊断已核对全局 P99、路由/版本/实例、空或不足样本，以及累计与窗口口径。
- 路由变更已核对乐观锁（`revision`）、`operationId` 幂等回执回查，以及多副本 Admin HA 租约故障切换（`GET /api/cluster/lease` 与防脑裂单调递增 `fencingToken`）。
- Docker Compose 示例中的 token、端口映射、镜像 Tag 和 ACL 已替换为发布环境值；
  生产请改用 [`deploy/production/`](../deploy/production/)。
- 性能边界文档已补充目标机器、JDK、CPU、内存、压测工具和真实 P50/P95/P99 数据
  （见 [`PERFORMANCE_BENCHMARK.zh-CN.md`](./PERFORMANCE_BENCHMARK.zh-CN.md) 与 [`performance-report.zh-CN.md`](./performance-report.zh-CN.md)）。

本项目以 `mvn -o checkstyle:check` 0 违规门禁、多语言自测、真实构建与真实容器接口冒烟共同作为发布最低验收；若引入自动化 CI，应与容器验收协同执行而非相互替代。
