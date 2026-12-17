# Rover-Suite Documentation / Rover-Suite 公开文档

This is the public documentation shipped with the source repository.

本目录是随源码一起发布的公开文档。若你是第一次打开项目，建议先看“最快路线”，再按具体任务查阅参考文档。

<p align="center">
  <img src="../img/rover-logo.svg" alt="Rover-Suite" width="220">
</p>

<p align="center"><strong>Netty Full-Protocol Gateway · Service Discovery · Lightweight Runtime Admin · Rust CLI</strong><br/>A focused, source-backed documentation set for Rover-Suite.</p>

<p align="center">
  <a href="./quick-start.md">Quick Start</a> ·
  <a href="./architecture.md">Architecture</a> ·
  <a href="./CODEBASE_TOUR.zh-CN.md">Codebase Tour</a> ·
  <a href="../README.md">Project README</a>
</p>

## Fast path / 最快路线

| Step | English | 简体中文 | Goal / 目标 |
| :--- | :--- | :--- | :--- |
| 1 | [Quick Start](./quick-start.md) | [快速上手](./quick-start.zh-CN.md) | Build, start Nameserver/Gateway/Admin, and send one real request |
| 2 | [User Guide](./user-guide.md) | [使用指南](./user-guide.zh-CN.md) | Understand Radix routes, 18 plugins, TLS/HTTP2/gRPC, discovery, Admin, and boundaries |
| 3 | [Troubleshooting](./troubleshooting.md) | [故障排查](./troubleshooting.zh-CN.md) | Fix common 404/502/TLS/plugin/registration/config issues |

## Visual overview / 视觉总览

The system is easiest to understand as three cooperating surfaces: the Gateway full-protocol data plane, the Nameserver discovery plane, and the optional Admin / `roverctl` control surface.

系统可以先按三个协作面理解：Gateway 全协议数据面、Nameserver 注册发现面，以及可选的 Admin / `roverctl` 轻量控制管理面。

<p align="center">
  <img src="./assets/rover-suite-architecture.gif" alt="Rover-Suite animated system architecture preview" width="100%">
</p>

> Animated signals cover provider registration, discovery reconciliation, request processing, and Admin control paths. If GIF playback is unavailable, use the static preview or interactive diagram below.
> 动态信号覆盖服务注册、发现对账、请求处理和 Admin 管理链路。如果当前阅读器不播放 GIF，请使用下方的静态预览或可交互架构图。

<div align="center">

[Static preview / 静态预览](./assets/rover-suite-architecture.png) · [Open the interactive architecture diagram / 打开可交互架构图](./rover-suite-architecture-editorial.html)

</div>

> **Current status / 当前状态:** `1.0.0-SNAPSHOT` preview. Native BoringSSL TLS/SNI/ALPN (`h2` / `http/1.1`), inbound/outbound mTLS, cleartext `h2c`, multiplexed outbound HTTPS/WSS/HTTP2/gRPC, Radix Tree multi-dimensional routing, 18 built-in route plugins (+ Rust/Python external runners), shared Lettuce Redis distributed rate-limiting/caching, multi-node Gateway config sync (Redis Pub/Sub & PostgreSQL `LISTEN/NOTIFY`), DB-backed Admin HA leader leases (`/api/cluster/lease`), active health checks with `/healthz`/`/readyz`, W3C `traceparent` + async OTLP export, unified SQLite/MySQL/PostgreSQL/H2 storage, zero-dependency Python/Node/Go SDKs, `roverctl` CLI, K8s `Ingress`/`HTTPRoute` watch adapter + Helm Chart + Grafana/Prometheus pack, and full Admin diagnostics are implemented. Nameserver cluster HA remains on the roadmap.
> 当前已实现原生 BoringSSL TLS/SNI/ALPN（`h2`/`http/1.1`）、双向 mTLS、明文 `h2c`、出站多路复用 HTTPS/WSS/HTTP2/gRPC、Radix Tree 多维路由、18 大内置路由插件（含 Rust/Python 外部 Runner）、共享 Lettuce Redis 分布式限流与缓存、多节点 Gateway 实时配置同步（Redis Pub/Sub / PG `LISTEN/NOTIFY`）、数据库主备 Admin HA 租约（`/api/cluster/lease`）、主动健康检查与 `/healthz`/`/readyz`、W3C `traceparent` + 异步 OTLP 导出、统一 SQLite/MySQL/PostgreSQL/H2 存储、Python/Node/Go 零依赖 SDK、`roverctl` 命令行工具、K8s Watch 适配器 + Helm Chart + Grafana/Prometheus 套件及 Admin 完整指标诊断；Nameserver 集群高可用仍在后续路线图中。

## Choose by task / 按任务找文档

| I want to... / 我想做什么 | English | 简体中文 |
| :--- | :--- | :--- |
| Run the first end-to-end request / 本地跑通一次完整链路 | [Quick Start](./quick-start.md) | [快速上手](./quick-start.zh-CN.md) |
| Use Gateway routes, TLS/HTTP2/gRPC & runtime config / 使用路由、全协议代理与运行时配置 | [User Guide](./user-guide.md) | [使用指南](./user-guide.zh-CN.md) |
| Configure 18 built-in route plugins & `pluginConfigs` / 配置 18 大路由级插件与复用模板 | [Route Plugins Guide (ZH)](./ROUTE_PLUGINS.zh-CN.md) | [路由级插件指南](./ROUTE_PLUGINS.zh-CN.md) |
| Run Rust CLI (`diff` / `apply` / `doctor` / `bench`) / 使用 `roverctl` 运维与压测 | [`roverctl` Guide (ZH)](./ROVERCTL.zh-CN.md) | [`roverctl` 使用指南](./ROVERCTL.zh-CN.md) |
| Write external route plugins in Rust or Python / 用 Rust / Python 编写外部路由插件 | [External Plugin Runners](../ext-runners/README.md) | [外部插件 Runner 指南](../ext-runners/README.md) |
| Configure a versioned gray release / 配置版本化灰度发布 | [Gateway Gray Release](./gateway-gray-release.md) | [Gateway 灰度发布](./gateway-gray-release.zh-CN.md) |
| Register & discover services (Java / Python / Node / Go / C++ / PHP) / 接入多语言注册与发现 | [Service Registration](./service-registration.md) · [Zero-dep SDKs](../clients/README.md) | [服务注册指南](./service-registration.zh-CN.md) · [零依赖多语言 SDK](../clients/README.md) |
| Open and operate Admin console / 使用 Admin 控制台 | [Admin User Guide](./admin-guide.md) | [Admin 使用手册](./admin-guide.zh-CN.md) |
| Call Admin APIs directly / 直接调用 Admin API | [Admin API](./admin-api.md) | [Admin API](./admin-api.zh-CN.md) |
| Check every YAML / storage / TLS / Admin key / 查询全部配置项 | [Configuration Reference](./configuration-reference.md) | [配置项参考](./configuration-reference.zh-CN.md) |
| Troubleshoot runtime & performance issues / 排查运行与性能问题 | [Troubleshooting](./troubleshooting.md) · [Performance Troubleshooting](./troubleshooting-performance.md) | [故障排查](./troubleshooting.zh-CN.md) · [性能排查手册](./troubleshooting-performance.zh-CN.md) |
| Design a reproducible benchmark / 设计可复现压测 | [Benchmark Guide](./benchmark-guide.md) | [性能测试指南](./benchmark-guide.zh-CN.md) |
| Review Docker 4C/4G & 2C/2G Epoll benchmark results / 查看压测数据与调优报告 | [Performance Report](./performance-report.md) · [Data-Plane Benchmark (ZH)](./PERFORMANCE_BENCHMARK.zh-CN.md) | [性能报告](./performance-report.zh-CN.md) · [数据面压测与调优报告](./PERFORMANCE_BENCHMARK.zh-CN.md) |
| Deploy outside local development / 生产或类生产部署 | [Production Deployment](./production-deployment.md) · [Helm Chart](../deploy/helm/README.md) · [Observability Pack](../deploy/observability/README.md) · [Small-team go-live](./small-team-go-live.md) · [Production templates](../deploy/production/README.md) · [Docker Compose](../deploy/docker/README.md) · [systemd](../deploy/systemd/README.md) | [生产部署](./production-deployment.zh-CN.md) · [Helm Chart](../deploy/helm/README.md) · [可观测性套件](../deploy/observability/README.md) · [小团队上线 10 条](./small-team-go-live.zh-CN.md) · [生产样例](../deploy/production/README.md) · [Docker Compose](../deploy/docker/README.md) · [systemd](../deploy/systemd/README.md) |
| Understand architecture and trade-offs / 理解架构与取舍 | [Architecture](./architecture.md) | [架构与权衡](./architecture.zh-CN.md) |
| Tour the codebase in 5–10 minutes / 5~10 分钟速通源码 | [Codebase Tour (ZH)](./CODEBASE_TOUR.zh-CN.md) | [源码导读地图](./CODEBASE_TOUR.zh-CN.md) |
| Modify source code / 修改源码二开 | [Development Guide](./development-guide.md) | [二次开发指南](./development-guide.zh-CN.md) |
| Write and mount Java SPI plugins / 开发并挂载 Java SPI 插件 | [Plugin Development](./plugin-development.md) | [插件开发与接入](./plugin-development.zh-CN.md) · [插件挂载操作手册](./plugin-mounting-guide.zh-CN.md) |
| Confirm compatibility before upgrade / 升级前确认兼容性 | [Compatibility and Extensions](./compatibility-and-extensions.md) | [升级与扩展](./compatibility-and-extensions.zh-CN.md) |
| Prepare an open-source release / 开源发布前检查 | [Release Checklist](./release-checklist.md) | [发布前检查清单](./release-checklist.zh-CN.md) |
| Reconcile durable Gateway writes / 对账 Gateway 持久写入 | [Operation receipts (ZH)](./gateway-operation-receipts.zh-CN.md) | [持久回执与恢复边界](./gateway-operation-receipts.zh-CN.md) |

## Extension boundaries / 扩展边界速查

| Extension need / 扩展需求 | Supported path / 当前方式 |
| :--- | :--- |
| Route-scoped auth, WAF, CORS, rate limiting, caching, compression, gRPC transcoding, header/response rewrite, fault injection, mirroring, mock / 路由级鉴权、WAF、限流、缓存、压缩、gRPC 转码、改写、故障注入、流量镜像、Mock | 18 built-in plugins + reusable `pluginConfigs` templates, or custom Java `RoutePluginFactory` SPI / 18 大内置路由插件与模板，或自定义 `RoutePluginFactory` SPI |
| Polyglot custom route logic (Rust / Python) / 多语言外部路由插件 | `ext-plugin-pre-req` binary RPC + [`ext-runners/`](../ext-runners/README.md) |
| Global request pipeline customization / 全局请求流水线定制 | User `Filter` plugin JAR / 用户全局 `Filter` 插件 |
| Custom upstream selection / 自定义负载均衡 | `LoadBalancer` strategy plugin JAR; invoked in `UpstreamSelectFilter` / 负载均衡策略插件，在选点阶段调用 |
| Plugin runtime settings visible in Admin / 插件动态配置 | Implement `ConfigurablePlugin` |
| Nacos or other registry integration / Nacos 或其他发现源 | Optional source-level adapter (`rover-gateway-adapter-nacos`, Maven `nacos` profile) |
| Built-in local rate limiting / 内置本地限流 | Route-level `rate-limit` plugin (overrides global on matched route) or global `rover.gateway.rateLimit.*`, local per Gateway node |
| Built-in circuit breaker & active health check / 熔断与主动健康检查 | `rover.gateway.circuitBreaker.*` + `rover.gateway.healthCheck.*` (`ActiveHealthChecker`) |
| Connect-fail retry / 连不上换台 | `rover.gateway.retry.enabled`, same-version failover retry if the request was not yet sent |

## References / 参考入口

| Topic | Link |
| :--- | :--- |
| Static Project Landing Site / 静态官网与交互展示页 | [`site/index.html`](../site/index.html) |
| Kubernetes Helm v2 Chart / K8s Helm 部署包 | [`deploy/helm/README.md`](../deploy/helm/README.md) |
| Grafana & Prometheus Observability Pack / 可观测性监控大盘与告警 | [`deploy/observability/README.md`](../deploy/observability/README.md) |
| Zero-dependency Python / Node.js / Go SDKs / 零依赖多语言 SDK | [`clients/README.md`](../clients/README.md) |
| Cross-language Registrar examples / 多语言注册示例 | [Node.js / Python / Go / PHP / C++](../examples/http-registration/README.md) |
| External plugin runners (Rust / Python) / 外部路由插件 Runner | [`ext-runners/README.md`](../ext-runners/README.md) |
| HTTP Registration & Discovery API contract / HTTP 注册发现 API 契约 | [OpenAPI v1](../rover-nameserver-core/src/main/resources/openapi/rover-registration-v1.yaml) |
| Gateway demo, frontend & stream-lab / Gateway 测试套件 | [`rover-gateway-test`](../rover-gateway-test/README.md) |
| Project Changelog / 变更日志 | [`CHANGELOG.md`](../CHANGELOG.md) |

## Project entry points / 项目入口

- [English README](../README.md)
- [中文 README](../README.zh-CN.md)
- [Changelog / 变更日志](../CHANGELOG.md)
- [Gateway demo and test suite](../rover-gateway-test/README.md)
- [Issue feedback policy](../CONTRIBUTING.md)
- [Open an Issue / 提交 Issue](https://github.com/zzl-qz/Rover-Suite/issues)
- [Apache 2.0 License](../LICENSE)
- [Third-party notices](../NOTICE)
- [Security policy](../SECURITY.md)
- [Docker Compose demo](../deploy/docker/README.md)

Current source status: JDK 17+, Maven build (10 sub-modules + root parent), Rust 1.70+ for optional `roverctl` / `rust-runner`, version `1.0.0-SNAPSHOT`. Snapshot artifacts (`rover-gateway-bootstrap/target/app.jar`, `rover-nameserver-bootstrap/target/app.jar`, `rover-admin/target/app.jar`) are built from source and are not published to Maven Central yet.

当前源码状态：JDK 17+、Maven 构建（10 个子模块 + 根父 POM），可选 `roverctl` / `rust-runner` 需 Rust 1.70+，版本 `1.0.0-SNAPSHOT`。SNAPSHOT 构件需从源码构建，尚不能按已发布到公共 Maven 仓库使用。

This is currently a preview release with full-protocol Gateway proxying (HTTP/1.1, native BoringSSL HTTPS/TLS with SNI hot-reload & mTLS, ALPN `h2` & cleartext `h2c`, gRPC, SSE, WS/WSS), compressed Radix Tree routing, 18 built-in route plugins, shared Lettuce Redis distributed rate-limiting/caching, multi-node Gateway config sync, DB-backed Admin HA leader leases (`/api/cluster/lease`), active health checks with `/healthz`/`/readyz`, W3C/OTLP tracing, unified SQLite/MySQL/PostgreSQL/H2 storage, and full metrics diagnostics. Detailed runtime boundaries are maintained in [User Guide: Current runtime boundaries](./user-guide.md#9-current-runtime-boundaries).

当前定位是预览版，已支持全协议代理（HTTP/1.1、原生 BoringSSL HTTPS/TLS 与 SNI 热重载及双向 mTLS、ALPN `h2` 与明文 `h2c`、gRPC、SSE、WS/WSS）、Radix 多维路由、18 大内置路由插件、共享 Lettuce Redis 分布式限流与缓存、多节点 Gateway 实时配置同步、数据库主备 Admin HA 租约（`/api/cluster/lease`）、主动健康检查与 `/healthz`/`/readyz`、W3C/OTLP 追踪、统一 SQLite/MySQL/PostgreSQL/H2 存储与完整指标诊断。具体运行边界统一维护在[使用指南：当前运行边界](./user-guide.zh-CN.md#9-当前运行边界)，避免文档与真实代码能力不一致。

Documentation should describe released code, not planned behavior. When a public contract, configuration key, or extension boundary changes, update the corresponding guide and both root READMEs in the same change.

公开文档只描述当前代码已实现的行为。修改公开契约、配置项或扩展边界时，请在同一次变更中同步更新对应指南与中英文 README。
