<div align="center">

![Rover-Suite](img/rover-logo.svg)

<br/>

[English](README.md) · [简体中文](README.zh-CN.md) · [公开文档](docs-public/README.md) · [架构](docs-public/architecture.zh-CN.md) · [变更日志](CHANGELOG.md)

<br/>

![GitHub stars](https://img.shields.io/github/stars/zzl-qz/Rover-Suite?style=flat-square)
![GitHub forks](https://img.shields.io/github/forks/zzl-qz/Rover-Suite?style=flat-square)
![GitHub issues](https://img.shields.io/github/issues/zzl-qz/Rover-Suite?style=flat-square)
![GitHub release](https://img.shields.io/github/v/release/zzl-qz/Rover-Suite?include_prereleases&style=flat-square)
![GitHub license](https://img.shields.io/github/license/zzl-qz/Rover-Suite?style=flat-square)

<br/>

![Java](https://img.shields.io/badge/Java-17+-orange?style=flat-square)
![Netty](https://img.shields.io/badge/Netty-4.1-blue?style=flat-square)
![Spring Boot](https://img.shields.io/badge/Spring%20Boot-3.2%20%7C%204.1-green?style=flat-square)
![Maven](https://img.shields.io/badge/build-Maven-brightgreen?style=flat-square)
![Rust](https://img.shields.io/badge/CLI%20%26%20Runners-Rust%20%7C%20Python%20%7C%20Go%20%7C%20Node-0f172a?style=flat-square)
![Status](https://img.shields.io/badge/status-preview-0ea5e9?style=flat-square)

<br/>

[快速开始](#快速开始) · [核心亮点](#核心亮点) · [性能亮点](#性能亮点) · [截图](#截图) · [接入方式](#接入方式) · [路线图](#路线图)

</div>

> 轻量、高吞吐的微服务基础设施：集 Netty API 网关、服务注册发现、可视化控制台、零依赖 Rust 运维 CLI 与人工审批驱动的运维 Agent 于一体，告别在每个 Nginx 或前端配置里手动维护后端地址。

## 快速开始

最快的本地演示使用 Docker Compose，一次拉起 Nameserver、Gateway、Admin 和 demo 后端：

```bash
git clone https://github.com/zzl-qz/Rover-Suite.git roverSuite
cd roverSuite/deploy/docker
docker compose up --build
```

验证请求链路：

```bash
curl -i http://127.0.0.1:8080/api/hello
```

Admin 地址：<http://127.0.0.1:9090>。停止、验收脚本和生产安全提醒见 [Docker Compose 本地一键启动](deploy/docker/README.md)。

## 核心亮点

- **全协议 Netty 数据面 + 原生 BoringSSL 与双向 mTLS：** 内置 `netty-tcnative-boringssl-static`（TLS 1.3 新建握手 **+87.1%**），原生支持入站 TLS 1.3/1.2（SNI 热重载 + ALPN `h2`/`http/1.1`）、入站/出站 **mTLS** 及防伪造验真证书头透传（`X-Client-Cert-CN` / SHA-256 指纹）、`SO_REUSEPORT` / `TCP_FASTOPEN`、明文 `h2c` 自动识别、SSE、WebSocket（`ws://`/`wss://`），以及出站多路复用 `http://`、`https://`、`h2://`、`h2c://`、`grpc://`、`grpcs://`。
- **压缩 Radix Tree 路由与 18 大内置路由插件：** $O(L)$ 多维路由匹配（`hosts`、`methods`、`priority`、`conditions`、`:param`、`*wildcard`），内置 **18 个编译态企业级插件**——`access-log`（无锁异步 JSONL/OTLP）、`mock-response`、`proxy-cache`（内存 / Redis）、`ip-restriction`、`request-validation`（JSON Schema）、Aho-Corasick 防 ReDoS `waf`（`inspectBody` + `customRules`）、`cors`、`circuit-breaker`、`fault-injection`、`key-auth`、`jwt-auth`（HS/RS256/ES256 + JWKS/OIDC 自动轮转）、`ext-plugin-pre-req`、`rate-limit`（本地 GCRA + Redis 集群 Lua 与故障自动降级）、`grpc-transcode`、`header-rewrite`、`response-rewrite`、`response-compress`（仅支持 `gzip`/`deflate` 流式压缩）、`traffic-mirror`——及可复用 `pluginConfigs` 模板。
- **共享 Lettuce Redis、多节点实时同步与 Admin HA 租约：** 分布式 `rate-limit`、`proxy-cache` 与同步总线统一采用共享连接池 `io.lettuce:lettuce-core:6.3.2.RELEASE`（支持单机、TLS `rediss://`、Sentinel、Cluster）；多节点 Gateway 路由变更支持百毫秒内热同步（真 Docker 实测 Redis Pub/Sub **57.8 ms**、PG `LISTEN/NOTIFY` **88.3 ms**）；多副本 Admin 支持数据库主备租约（`rover.cluster.lease.*`、`GET /api/cluster/lease`）与防脑裂 `fencingToken`。
- **Netty 原生 UDS 多语言插件 Runner 与零依赖 SDK：** `ext-plugin-pre-req` 已升级 Netty EventLoop 非阻塞 TCP 与原生 UDS（`EpollDomainSocketChannel` / `KQueueDomainSocketChannel`）连接池，对接 [`ext-runners/`](ext-runners/README.md) 中的 Rust / Python Runner；服务注册与发现支持 Java Starter 及 [`clients/`](clients/README.md) 零依赖 Python / Node.js / Go SDK。
- **云原生 K8s、Helm Chart 与 Grafana/Prometheus 套件：** 内置零三方 SDK 依赖的 K8s `Ingress` / Gateway API `HTTPRoute` Watch 适配器（`K8sGatewaySyncAdapter`）、生产级 Helm Chart（[`deploy/helm/rover-suite/`](deploy/helm/README.md)）、Grafana v10+ 大盘与 Prometheus 告警规则（[`deploy/observability/`](deploy/observability/README.md)）、`/healthz` `/readyz` 探针以及 W3C + OTLP 链路追踪。
- **零依赖 Rust 运维 CLI（`roverctl`）：** 纯 Rust 标准库离线编译单二进制，提供声明式路由 `diff`、乐观锁 `apply`、集群体检 `doctor`（直接核验 `SSL Provider: OPENSSL (BoringSSL)`、`IO Transport`、`gcCollectors` 与 `18 registered` 插件）及 Keep-Alive `bench`（详见 [`ROVERCTL.zh-CN.md`](docs-public/ROVERCTL.zh-CN.md)）。
- **统一多数据库存储与现代 Admin 控制台：** 默认嵌入式 SQLite 并可一键切换 MySQL / PostgreSQL / H2；Framed-sheet 控制台内置 Radix 路由编辑、18 插件编排中心、安全加固与 Ops Agent Workbench（详见 [Rover Ops Agent](docs-public/ops-agent.zh-CN.md)）。

## 性能亮点

在独占零噪音 **Docker 4C/4G & 2C/2G Linux 原生 Epoll** 容器中实测（`maven:3.9-eclipse-temurin-25`，Phase 3 `5471275` & Wave 2 `f7bfebc`，**Wave 2 全部 54 档 + Phase 3 全部 30 组场景 0 错误**，3 轮中位数；完整报告、Pass-3 JFR 天花板铁证、Stage 3A 6 大全真多容器 E2E 与原始轮次见 [`PERFORMANCE_BENCHMARK.zh-CN.md`](docs-public/PERFORMANCE_BENCHMARK.zh-CN.md) 与 [性能报告](docs-public/performance-report.zh-CN.md)）：

| 测试场景（除明确标注外均为 **Docker 4C/4G Linux Epoll**） | 并发 | 中位吞吐 / QPS | 延迟、资源效率与诚实口径 |
| :--- | :---: | :---: | :--- |
| **原生 BoringSSL** 新建 TLS 1.3 全握手（0% 复用） | `c=16` | **4,247.5 hs/s**（较 JDK `2.27k` **+87.1%**） | P99 **8.34 ms**（`-63.6%`），CPU **-23.9%**（`sslProvider=OPENSSL`） |
| **原生 BoringSSL** TLS 1.3 Keep-Alive（`EL=true`, 15s） | `c=32` | **43,128 – 45,961 QPS** | P50 `0.59–0.61 ms` · P99 `2.06–2.31 ms` |
| 0 插件直通转发（Wave 2 15s 稳态，`EL=true`） | `c=64` | **59,557 QPS**（直连的 **98.6%**） | GW CPU `157.6%` · Rover 代码仅占 `6.1%` CPU |
| 7+1 插件全安全链（`waf` + `jwt-auth` + W3C，15s） | `c=32` | **50,867 – 54,430 QPS** | GW CPU `163.7%` · 8 插件合计 `<1.6%` CPU |
| 端到端 `h2c://` 与 `grpc://` 多路复用（15s 稳态） | `c=32` | `h2c`: **55,392** / `grpc`: **49,822 QPS** | P99 **1.57–1.85 ms** · Pipeline 锁 `13,838→0` |
| 企业插件（15s 稳态）：Redis 限流 / 缓存 / Gzip / 异步日志 | `c=32` | Lua **33.8k** · 缓存 **44.5k** 内存 / **39.5k** Redis · Gzip **30.4k**（`9.42×`） · 日志 **40.1k**（`0` 丢） | `response-compress` 仅支持 `gzip`/`deflate`；Redis 底层为 Lettuce `6.3.2.RELEASE` |
| `jwt-auth` RS256 诚实双口径（15s 稳态） | `c=32` | 热缓存（100% 命中）：**43,132 QPS**<br>冷请求（0% 命中，2 万令牌纯 RSA-2048）：**36,405 QPS** | 纯 RSA-2048 验签上限 `36.4k/s`（`0` 错误，P99 `2.86 ms`） |
| Generational ZGC vs G1GC（`20ms` 慢上游，`-Xlog:gc*`） | `c=256` | ZGC **10,762** vs G1 **10,827 QPS** | ZGC 最大 STW **`0.040 ms`（40 µs）** vs G1 `6.788 ms`（**170× 缩短**，总 STW `-97.4%`） |
| `ext-plugin-pre-req` *（严格分栏，绝不混标）* | `c=32` | **Docker 4C/4G Python TCP**：**27,955 QPS**<br>**macOS 宿主机原生 Rust UDS**：**54,889 QPS** | Docker Python 较旧版 `+19.9%`；宿主机原生 `KQueueDomainSocketChannel` UDS 较 Rust TCP（`32.0k`）**+71.3%**，**非 Docker 数据** |
| **2C/2G** 0 插件（`c=50`，对标旧版 ~6.8k QPS） | `c=50` | 最高 **49,523 QPS**（**7.3×**；`hey` 15s 35.6k @ 105% CPU） | P50 `0.61–0.80 ms` · GC **-45.7%**（70→38） |

### 同机 Docker 4C/4G 1v1 公平横评：Rover Gateway vs Nginx (`nginx/1.31.11`)

同为 `--cpus=4 --memory=4g`、同网桥/上游/TLS 证书/压测客户端（Nginx 配 4 Epoll Workers、`keepalive 128`、`access_log off`、`proxy_buffering off`）：

| 压测维度（Docker 4C/4G Epoll） | Rover Gateway (Netty Epoll + BoringSSL) | Nginx 1.31.11 (4 Workers + OpenSSL) | 诚实胜负判定 |
| :--- | :--- | :--- | :--- |
| **HTTP/1.1 透传 (`c=64`, 15s)** | **50,788 QPS** · P99 **`2.82 ms`** · CPU `224.1%` · RSS `1,176 MiB` | 46,822 QPS · P99 `3.36 ms` · CPU **`136.5%`** · RSS **`15.6 MiB`** | **Rover 胜 QPS（`+8.5%`）与 P99（`-16.1%`）**；**Nginx 胜 CPU 与内存 RSS（小 `75×`）** |
| **HTTPS/TLS 1.3 代理 (`c=32`, 15s)** | 45,961 QPS · P99 **`2.06 ms`** · CPU `216.2%` · RSS `1,183 MiB` | **47,360 QPS** · P99 `2.11 ms` · CPU **`145.3%`** · RSS **`14.2 MiB`** | **Nginx 胜 QPS（`+3.1%`）、CPU 与 RSS（小 `83×`）**；**Rover 达 Nginx TLS 的 `97.0%`** |
| **1MB 流式 GET (`c=20`, 12s)** | **6,660 QPS (6.50 GiB/s)** · P99 **`6.70 ms`** · CPU **`228.3%`** · RSS `1,197 MiB` | 3,501 QPS (3.42 GiB/s) · P99 `14.60 ms` · CPU `340.4%` · RSS **`13.2 MiB`** | **Rover 胜带宽（`+90.3%`）、P99（`-54.1%`）与 CPU（`-32.9%`）**；**Nginx 胜 RSS（小 `90×`）** |

## 解决什么问题

Rover-Suite 面向多单体、旁路服务和混合语言服务逐渐变多的小团队。服务地址变化时，业务服务注册到 Nameserver，Gateway 在数据面完成全协议代理与七层治理，运维团队通过 Admin 或 `roverctl` 安全变更路由，不再到处修改 Nginx 或前端硬编码配置。

- Gateway 路由变更已支持路由快照与操作回执同事务提交（默认 SQLite；可切 MySQL / PostgreSQL / H2）、重启回查及同 `operationId` 异参拒绝。期限与恢复边界见[持久操作回执](docs-public/gateway-operation-receipts.zh-CN.md)。
- 单 Admin 的资源 UID、实时角色授权、机器告警令牌、持久 Job/预算恢复（默认 SQLite WAL；可切 MySQL / PostgreSQL / H2）、审计与 SSE 重放、停写和备份见[运行基础与验收入口](docs-public/agent-single-admin-foundation.zh-CN.md)；Ops Agent 整体仍是单机预览版。

## 截图

<p align="center">
  <img src="docs-public/assets/rover-suite-architecture.gif" alt="Rover-Suite 动态系统架构图" width="100%">
</p>

<p align="center">
  <img src="docs-public/images/admin/01-dashboard-overview.jpg" alt="Rover-Admin 仪表盘概览" width="100%">
</p>

截图来自真实运行的本地演示进程，指标由实际 HTTP 模拟请求产生。

<p align="center">
  <img src="docs-public/images/admin/11-metrics-global.jpg" alt="Rover-Admin 完整指标诊断" width="100%">
</p>

<div align="center">

[查看静态架构图](./docs-public/assets/rover-suite-architecture.png) · [打开可交互架构图](./docs-public/rover-suite-architecture-editorial.html) · [阅读架构与权衡](./docs-public/architecture.zh-CN.md)

</div>

## 当前运行边界

- 当前版本：`1.0.0-SNAPSHOT` 预览版。
- Nameserver 当前是纯内存软状态注册表，重启后的实例由存活客户端重新注册，发现链路通过快照推送 + 周期查询对账恢复；多节点 Nameserver 集群高可用尚未实现。
- 已支持按组发现和 `targets` 加权版本路由；`group` 是路由过滤维度，不是租户安全边界。
- Gateway 已原生支持 BoringSSL TLS/SNI/ALPN（`h2` / `http/1.1`）、入站/出站 mTLS、明文 `h2c`、SSE、WebSocket（`ws://` / `wss://`）与出站多路复用 `http` / `https` / `h2` / `h2c` / `grpc` / `grpcs`。Nameserver 自定义 TCP（`8888`）与 HTTP 管理/注册端口（`8889`）跨信任边界时仍需配置 token、收紧监听地址或置于内网/VPN/外层 TLS 之后。
- 已支持基于共享 Lettuce Redis 的集群分布式限流（`rate-limit` `policy: redis`）、跨节点缓存（`proxy-cache` `store: redis`）、多节点 Gateway 实时配置同步（`rover.gateway.sync.*`）及数据库主备 Admin HA 租约（`rover.cluster.lease.*`）；全局 `rover.gateway.circuitBreaker` 仍为单节点进程内状态，`response-compress` 仅支持 `gzip` / `deflate`（不含 `brotli`/`zstd`）。
- SDK 与可执行产物（`rover-gateway-bootstrap/target/app.jar`、`rover-nameserver-bootstrap/target/app.jar`、`rover-admin/target/app.jar`）暂未发布到 Maven Central，首个公开版本发布前请从源码构建。

## 接入方式

| 场景 | 入口 |
| :--- | :--- |
| Java Spring Boot 服务 | [服务注册指南](docs-public/service-registration.zh-CN.md) · `rover-nameserver-starter` |
| Python / Node.js / Go 服务（注册 + ETag 服务发现） | [零依赖多语言 SDK](clients/README.md) · [HTTP+JSON Registrar 示例](examples/http-registration/README.md) |
| Radix 多维路由与 18 大内置路由插件 | [路由级插件手册](docs-public/ROUTE_PLUGINS.zh-CN.md) · [使用指南](docs-public/user-guide.zh-CN.md) |
| 使用 Rust / Python 编写外部路由插件（TCP / 原生 UDS） | [外部插件 Runner 指南](ext-runners/README.md) |
| 命令行路由编排与压测（`diff` / `apply` / `doctor` / `bench`） | [`roverctl` 使用指南](docs-public/ROVERCTL.zh-CN.md) |
| Kubernetes Helm Chart 与 Grafana/Prometheus 套件 | [Helm Chart](deploy/helm/README.md) · [可观测性套件](deploy/observability/README.md) |
| 查看或更新运行时配置、指标与 Ops Agent | [Admin 使用手册](docs-public/admin-guide.zh-CN.md) · [Admin API](docs-public/admin-api.zh-CN.md) |
| Java SPI 扩展（`RoutePluginFactory` / `Filter` / `LoadBalancer`） | [插件开发与接入](docs-public/plugin-development.zh-CN.md) |

## 文档地图

| 目标 | 推荐阅读 |
| :--- | :--- |
| 第一次跑通请求 | [快速上手](docs-public/quick-start.zh-CN.md) |
| 理解运行方式和配置边界 | [使用指南](docs-public/user-guide.zh-CN.md) · [配置项参考](docs-public/configuration-reference.zh-CN.md) |
| 配置 Radix 路由、18 插件与模板复用 | [路由级插件手册](docs-public/ROUTE_PLUGINS.zh-CN.md) · [外部插件 Runner](ext-runners/README.md) |
| 使用 Rust CLI 运维与压测 | [`roverctl` 使用指南](docs-public/ROVERCTL.zh-CN.md) |
| 理解系统设计与快速上手源码 | [架构与权衡](docs-public/architecture.zh-CN.md) · [5~10 分钟源码导读](docs-public/CODEBASE_TOUR.zh-CN.md) |
| 部署、加固、K8s 与可观测上线 | [生产部署](docs-public/production-deployment.zh-CN.md) · [Helm Chart](deploy/helm/README.md) · [可观测性套件](deploy/observability/README.md) · [小团队上线 10 条](docs-public/small-team-go-live.zh-CN.md) · [生产配置模板](deploy/production/README.md) |
| 排查问题和验证性能 | [故障排查](docs-public/troubleshooting.zh-CN.md) · [性能测试指南](docs-public/benchmark-guide.zh-CN.md) · [性能报告](docs-public/performance-report.zh-CN.md) · [数据面压测与调优报告](docs-public/PERFORMANCE_BENCHMARK.zh-CN.md) |
| 修改源码或维护公开文档 | [二次开发指南](docs-public/development-guide.zh-CN.md) · [发布前检查清单](docs-public/release-checklist.zh-CN.md) |
| 了解运维 Agent 的定位与边界 | [Rover Ops Agent](docs-public/ops-agent.zh-CN.md) |

完整的中英文索引见 [docs-public/README.md](docs-public/README.md)。

## 项目结构

仓库包含 **12 个 Maven 子模块**（连同根父 POM 共 13 个 `pom.xml`）及独立的多语言工具链目录：

| 目录 | 职责 |
| :--- | :--- |
| `rover-common` | 协议帧、SPI 扩展接口（`RoutePluginFactory` / `Filter` / `LoadBalancer`）、统一多库层（`com.rover.common.db`）、落盘记录库与轻量断言 `Checks` |
| `rover-nameserver-*`（4 个模块） | `core`、`bootstrap`（`target/app.jar`）、`client`、`starter` —— 纯内存注册表、TCP + HTTP 注册发现、租约扫描与快照推送 |
| `rover-gateway-*`（3 个模块） | `core`、`bootstrap`（`target/app.jar`）与可选 `adapter-nacos` —— Netty BoringSSL/mTLS/HTTP2/gRPC/SSE/WS 数据面、Radix 路由、18 内置插件、Lettuce Redis、K8s `Ingress`/`HTTPRoute` Watch 适配器、Redis/PG 同步总线与 W3C/OTLP 追踪 |
| `rover-admin` | 可选运行时管理控制台（`target/app.jar`）、framed-sheet UI、RBAC 与安全加固、HA 主备租约（`/api/cluster/lease`）、遥测采集、大模型网关 |
| `rover-agent-core` | Ops Agent 零框架纯领域与端口层（不依赖 Spring / Jackson） |
| `rover-agent-runtime` | Ops Agent 运行层：Spring AI 工具循环、调查任务生命周期、受控权重/配置动作状态机、多库 JDBC 持久化与 `JdbcDistributedLeaseManager` |
| `rover-gateway-test/backend` | Demo 后端（`rover-demo`）与验证前端 / `stream-lab` |
| `roverctl/` | 零三方依赖 Rust 运维与压测 CLI（`diff` / `apply` / `doctor` / `bench`） |
| `ext-runners/` | 零三方依赖 Rust & Python 外部路由插件 Runner（对接 `ext-plugin-pre-req`） |
| `clients/` | 零三方依赖 Python / Node.js / Go 注册与 ETag 服务发现 HTTP SDK |
| `deploy/helm/` | 生产级 Kubernetes Helm v2 Chart（[`deploy/helm/rover-suite/`](deploy/helm/README.md)），内置 HPA/PDB/TLS-mTLS/ZGC 与 K8s Watch RBAC |
| `deploy/observability/` | Grafana v10+ 监控大盘与 Prometheus 告警规则（[`deploy/observability/`](deploy/observability/README.md)），100% 对齐 `/_manage/prometheus` |
| `deploy/` | Docker Compose、systemd、运维脚本与生产配置模板 |
| `docs-public/` | 随源码发布的中英文公开文档 |

## 路线图

- Nameserver 集群高可用，继续保持租约软状态模型。
- 发布 Maven Central 公共 SDK 与 `roverctl` / `ext-runners` 预编译二进制产物。
- 扩展 Ops Agent 受控变更剧本，支持多步核验与更丰富的自动补偿保护。

## 反馈与许可证

- Issue 与 Pull Request：[在 GitHub 提交缺陷反馈、功能建议或贡献代码](https://github.com/zzl-qz/Rover-Suite/issues)
- 贡献前请阅读[贡献指南](CONTRIBUTING.md)和[安全策略](SECURITY.md)。
- Rover-Suite 使用 [Apache License 2.0](LICENSE)，第三方依赖遵循各自许可证，汇总见 [NOTICE](NOTICE)。
