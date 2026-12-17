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

- **全协议 Netty 网关数据面：** 原生支持入站 HTTPS/TLS 终止（SNI 多证书热重载 + ALPN `h2` / `http/1.1`）、明文 `h2c` 自动识别、SSE 流式代理、WebSocket（`ws://` / `wss://`），以及出站多路复用 `http://`、`https://`、`h2://`、`h2c://`、`grpc://`、`grpcs://`（完整 Trailers 与双向流透传）。
- **压缩 Radix Tree 路由与 12 大路由级插件：** $O(L)$ 多维路由匹配（`hosts`、`methods`、`priority`、`conditions`、`:param`、`*wildcard`），内置 12 个编译态路由级插件（`mock-response`、`ip-restriction`、Aho-Corasick 抗 ReDoS `waf`、`cors`、`fault-injection`、`key-auth`、`jwt-auth`、`ext-plugin-pre-req`、`rate-limit`、`header-rewrite`、`response-rewrite`、`traffic-mirror`）及可复用 `pluginConfigs` 模板。
- **多语言外部插件 Runner 与零依赖 SDK：** 支持通过 [`ext-runners/`](ext-runners/README.md) 使用 Rust / Python 编写外部路由插件（二进制 RPC 对接 `ext-plugin-pre-req`）；Java 服务可用 `rover-nameserver-starter`，Python / Node.js / Go 服务可直接使用 [`clients/`](clients/README.md) 零依赖 HTTP SDK（含 `GET /v1/client/instances` 与 ETag 304 缓存）。
- **生产级韧性与可观测性：** 主动上游健康检查与 Kubernetes `/healthz` `/readyz` 优雅摘流探针、W3C `traceparent`/`tracestate` 传播与异步 OTLP/HTTP 链路导出、无锁 `FinalResponseWindow` + `LongAdder` 指标体系，以及乐观锁路由热更新与持久操作回执。
- **零依赖 Rust 运维 CLI（`roverctl`）：** 纯 Rust 标准库离线编译单二进制，开箱提供声明式路由 `diff`、乐观锁原子 `apply`、集群体检 `doctor` 与 HTTP/1.1 Keep-Alive `bench` 压测（详见 [`ROVERCTL.zh-CN.md`](docs-public/ROVERCTL.zh-CN.md)）。
- **统一多数据库存储：** 默认零依赖嵌入式 SQLite（Admin 默认 WAL `./rover-logs/rover.db`；Gateway 路由事务库默认 `config/routes.overlay.json.state.db`），可按需一键切换至 MySQL、PostgreSQL 或 H2。
- **现代 Admin 控制台与安全加固：** Framed-sheet 控制面板、可视化 Radix 路由与 12 插件编排中心、SRE 安全姿态横幅、安全响应头、登录防爆破与自助改密、标签化 Ops Workbench（会话搜索/重命名/删除与人工审批灰度权重变更，详见 [Rover Ops Agent](docs-public/ops-agent.zh-CN.md)）。

## 性能亮点

在隔离的 **Docker 4C/4G & 2C/2G Linux 原生 Epoll** 容器中实测（`maven:3.9-eclipse-temurin-25`，Wave 2 `f7bfebc`，**全部 54/54 档 × 3 轮 = 100.000% 2xx / 0 错误** + 15s 稳态 JFR 极限审计；Rover 业务代码仅占总 CPU **1.2%–8.0%**；完整三代对比、Pass-3 JFR 归因与代码对照见 [`PERFORMANCE_BENCHMARK.zh-CN.md`](docs-public/PERFORMANCE_BENCHMARK.zh-CN.md) 与 [性能报告](docs-public/performance-report.zh-CN.md)）：

| 测试场景（除标注外均为 4C/4G Linux Epoll） | 并发 | Wave 2 吞吐 / QPS | 延迟与资源效率 |
| :--- | :---: | :---: | :---: |
| 0 插件直通转发（15s 稳态，`EL=true`） | `c=64` | **59,557 QPS**（直连上游的 **98.6%**） | GW CPU 157.6% · 7 锁(0.55 ms) |
| 5 插件生产链（`EL=false` / `EL=true`） | `c=32` | **51,121 / 50,862 QPS**（`EL=true` **+75.5%**） | P50 0.54–0.55 ms · P99 1.83–1.89 ms |
| 7+1 插件全安全链（`waf` + `jwt-auth` + W3C，15s 稳态） | `c=32` | **50,867 ~ 54,430 QPS** | GW CPU 163.7% · 8 插件合计 `<1.6%` CPU |
| 1,000 条 Radix 路由（命中第 #1000 条 `:id` 参数路由，`EL=true`） | `c=32` | **50,840 QPS** | P50 0.50 ms · P99 1.81 ms |
| 端到端 `h2c://` 多路复用（15s 稳态，`EL=true` / `false`） | `c=32` | **55,392 / 54,030 QPS** | P99 **1.57–1.59 ms** · Pipeline 锁 13,838→0 |
| 端到端 `grpc://`（透传 `grpc-status:0` Trailers，15s 稳态） | `c=32` | **49,822 / 48,388 QPS** | P99 **1.70–1.85 ms** · Pipeline 锁 9,137→0 |
| `mock-response` 短路极限（`EL=false`） | `c=64` | **65,461 QPS** | P50 0.49 ms · P99 1.71 ms |
| 1 MiB / 4 MiB 大包流式 GET（`EL=false`） | `c=20` | **6.98 / 6.41 GB/s**（4 MiB CPU **-47.2%**） | 1 MiB P50 2.30 ms · 4 MiB CPU 179% |
| 4 MiB 大包流式 POST（15s 稳态，`EL=false` / `EL=true`） | `c=20` | **4.52 ~ 4.98 GB/s**（直连 **92.7%–98.8%**） | 分配 **-78×** · 锁 **-1,365×** · **0 GC** |
| **2C/2G** 0 插件（`c=50`，对标旧版 ~6.8k QPS） | `c=50` | 最高 **49,523 QPS**（**7.3×**；`hey` 15s 35.6k @ 105% CPU） | P50 0.61–0.80 ms · GC **-45.7%**（70→38） |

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

- 当前版本：`1.0.0-SNAPSHOT` 单机预览版。
- Nameserver 当前是纯内存软状态注册表，重启后的实例由存活客户端重新注册，发现链路通过快照推送 + 周期查询对账恢复；多节点 Nameserver 集群高可用尚未实现。
- 已支持按组发现和 `targets` 加权版本路由；`group` 是路由过滤维度，不是租户安全边界。
- Gateway 已原生支持入站 TLS/SNI/ALPN（`h2` / `http/1.1`）、明文 `h2c`、SSE、WebSocket（`ws://` / `wss://`）与出站多路复用 `http` / `https` / `h2` / `h2c` / `grpc` / `grpcs`。Nameserver 自定义 TCP（`8888`）与 HTTP 管理/注册端口（`8889`）跨信任边界时仍需配置 token、收紧监听地址或置于内网/VPN/外层 TLS 之后。
- Gateway 限流与熔断均为单实例进程内状态，暂不包含跨节点分布式共享计数。
- SDK 与可执行产物（`rover-gateway-bootstrap/target/app.jar`、`rover-nameserver-bootstrap/target/app.jar`、`rover-admin/target/app.jar`）暂未发布到 Maven Central，首个公开版本发布前请从源码构建。

## 接入方式

| 场景 | 入口 |
| :--- | :--- |
| Java Spring Boot 服务 | [服务注册指南](docs-public/service-registration.zh-CN.md) · `rover-nameserver-starter` |
| Python / Node.js / Go 服务（注册 + ETag 服务发现） | [零依赖多语言 SDK](clients/README.md) · [HTTP+JSON Registrar 示例](examples/http-registration/README.md) |
| Radix 多维路由与 12 大内置路由插件 | [路由级插件手册](docs-public/ROUTE_PLUGINS.zh-CN.md) · [使用指南](docs-public/user-guide.zh-CN.md) |
| 使用 Rust / Python 编写外部路由插件 | [外部插件 Runner 指南](ext-runners/README.md) |
| 命令行路由编排与压测（`diff` / `apply` / `doctor` / `bench`） | [`roverctl` 使用指南](docs-public/ROVERCTL.zh-CN.md) |
| 查看或更新运行时配置、指标与 Ops Agent | [Admin 使用手册](docs-public/admin-guide.zh-CN.md) · [Admin API](docs-public/admin-api.zh-CN.md) |
| Java SPI 扩展（`RoutePluginFactory` / `Filter` / `LoadBalancer`） | [插件开发与接入](docs-public/plugin-development.zh-CN.md) |

## 文档地图

| 目标 | 推荐阅读 |
| :--- | :--- |
| 第一次跑通请求 | [快速上手](docs-public/quick-start.zh-CN.md) |
| 理解运行方式和配置边界 | [使用指南](docs-public/user-guide.zh-CN.md) · [配置项参考](docs-public/configuration-reference.zh-CN.md) |
| 配置 Radix 路由、12 插件与模板复用 | [路由级插件手册](docs-public/ROUTE_PLUGINS.zh-CN.md) · [外部插件 Runner](ext-runners/README.md) |
| 使用 Rust CLI 运维与压测 | [`roverctl` 使用指南](docs-public/ROVERCTL.zh-CN.md) |
| 理解系统设计与快速上手源码 | [架构与权衡](docs-public/architecture.zh-CN.md) · [5~10 分钟源码导读](docs-public/CODEBASE_TOUR.zh-CN.md) |
| 部署、加固和上线 | [生产部署](docs-public/production-deployment.zh-CN.md) · [小团队上线 10 条](docs-public/small-team-go-live.zh-CN.md) · [Docker Compose](deploy/docker/README.md) · [生产配置模板](deploy/production/README.md) |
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
| `rover-gateway-*`（3 个模块） | `core`、`bootstrap`（`target/app.jar`）与可选 `adapter-nacos` —— Netty HTTP/HTTPS/HTTP2/gRPC/SSE/WS 数据面、Radix 路由、12 插件、主动健康检查与 W3C/OTLP 追踪 |
| `rover-admin` | 可选运行时管理控制台（`target/app.jar`）、framed-sheet UI、RBAC 与安全加固、遥测采集、大模型网关 |
| `rover-agent-core` | Ops Agent 零框架纯领域与端口层（不依赖 Spring / Jackson） |
| `rover-agent-runtime` | Ops Agent 运行层：Spring AI 工具循环、调查任务生命周期、受控权重/配置动作状态机、多库 JDBC 持久化 |
| `rover-gateway-test/backend` | Demo 后端（`rover-demo`）与验证前端 / `stream-lab` |
| `roverctl/` | 零三方依赖 Rust 运维与压测 CLI（`diff` / `apply` / `doctor` / `bench`） |
| `ext-runners/` | 零三方依赖 Rust & Python 外部路由插件 Runner（对接 `ext-plugin-pre-req`） |
| `clients/` | 零三方依赖 Python / Node.js / Go 注册与 ETag 服务发现 HTTP SDK |
| `deploy/` | Docker Compose、systemd 与生产配置模板 |
| `docs-public/` | 随源码发布的中英文公开文档 |

## 路线图

- Nameserver 集群高可用，继续保持租约软状态模型。
- 跨节点分布式限流与共享配额协同（可选 Redis / 共享存储后端）。
- 发布 Maven Central 公共 SDK 与 `roverctl` / `ext-runners` 预编译二进制产物。
- 扩展 Ops Agent 受控变更剧本，支持多步核验与更丰富的自动补偿保护。

## 反馈与许可证

- Issue 与 Pull Request：[在 GitHub 提交缺陷反馈、功能建议或贡献代码](https://github.com/zzl-qz/Rover-Suite/issues)
- 贡献前请阅读[贡献指南](CONTRIBUTING.md)和[安全策略](SECURITY.md)。
- Rover-Suite 使用 [Apache License 2.0](LICENSE)，第三方依赖遵循各自许可证，汇总见 [NOTICE](NOTICE)。
