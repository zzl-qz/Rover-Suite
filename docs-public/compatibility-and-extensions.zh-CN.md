# 升级、兼容性与扩展

[English](./compatibility-and-extensions.md) · [文档索引](./README.md)

## 版本策略

- 发布版本使用 SemVer；破坏协议/API 的变更进入主版本，兼容功能进入次版本，修复进入补丁版本。
- `SNAPSHOT` 只用于开发，不保证升级兼容。
- 发布时为源码创建同名 Git tag，并附 JAR、校验文件、依赖树和变更记录。
- 升级前备份配置文件、路由/运行时 overlay 以及持久化数据库（Admin 默认 SQLite `./rover-logs/rover.db`、Gateway 默认 SQLite `config/routes.overlay.json.state.db`，或外置 MySQL / PostgreSQL / H2 数据库）；升级后检查管理 API、协议 token 与 TLS 证书路径。

## 兼容边界

- **协议与注册发现面**：Nameserver TCP 注册/订阅协议与 HTTP Client API（`/v1/client/instances/{register,heartbeat,unregister}` 及 `GET /v1/client/instances` 含 `ETag`/`If-None-Match` 304 缓存）是跨版本重点兼容面；配套的零依赖多语言 SDK 位于 [`clients/`](../clients/README.md)（Python / Node.js / Go）。
- **数据面协议面**：Gateway 原生支持入站 TLS/SNI/ALPN（`h2` / `http/1.1`）与明文 `h2c` 自动探测，默认 `outbound=netty` 原生支持出站 `http://`、`https://`、`ws://`、`wss://`、HTTP/2（`h2://` / `h2c://`）与 gRPC（`grpc://` / `grpcs://`，含双向流与 Trailers 透传）。`rover.gateway.proxy.outbound`（默认 `netty`，`jdk` 为历史回滚路径）与 `rover.gateway.server.ioTransport` 在启动时选定，热更新不会切换；修改后需重启 Gateway，并可从启动日志的 `outbound=` / `ioTransport=` 核对。
- **持久化存储面**：Admin（`rover.admin.storage.type`）与 Gateway（`rover.gateway.storage.type`）均默认内置零配置 SQLite，并支持按需切换 `mysql`、`postgresql`（别名 `pg`）或历史兼容的 `h2`。跨存储引擎迁移需在停机窗口完成数据导出/导入。
- **控制面与运维工具**：Admin API（`/api/**`）与 `roverctl` 运维 CLI（[`roverctl/`](../roverctl/)，详见 [ROVERCTL.zh-CN.md](./ROVERCTL.zh-CN.md)）属于同版本控制面，调用方不建议依赖未文档化字段。
- **配置键演进**：配置键新增通常向后兼容；删除、改类型或改变默认值会记录在 `CHANGELOG.md`。

## 插件与多语言扩展

Gateway 提供 **3 类进程内 Java SPI 扩展**（共用 `rover.gateway.filters.pluginDir` 目录）与 **1 套跨语言外部插件 Runner**：

1. **路由级插件（首选：`RoutePluginFactory` SPI）**：内置 **18 个预编译插件**（`access-log`、`mock-response`、`proxy-cache`、`ip-restriction`、`request-validation`、`waf`、`cors`、`circuit-breaker`、`fault-injection`、`key-auth`、`jwt-auth`、`ext-plugin-pre-req`、`rate-limit`、`grpc-transcode`、`header-rewrite`、`response-rewrite`、`response-compress`、`traffic-mirror`），支持 `pluginConfigs` 模板复用与 `/_manage/routes/plugins` 原子热更新/回滚；自定义 Java 插件可通过 SPI JAR 或 Lambda 注册接入。详见 [ROUTE_PLUGINS.zh-CN.md](./ROUTE_PLUGINS.zh-CN.md)。
2. **跨语言外部插件 Runner（`ext-plugin-pre-req`）**：基于 RVRP v1 二进制帧协议（支持 UDS / TCP），零 Java 代码即可在独立进程中使用 Rust / Python 编写路由前置插件，支持连接池复用与 `allowDegradation` 降级保护。详见 [`ext-runners/README.md`](../ext-runners/README.md)。
3. **全局 `Filter` 与 `LoadBalancer` SPI**：面向全网关统一拦截与自定义上游选点策略，完整项目结构、SPI 声明、打包、验证与排错步骤见 [插件开发与接入](./plugin-development.zh-CN.md)。

```java
public final class ExampleLoadBalancer implements LoadBalancer {
    @Override public String name() { return "example"; }
    // 按 LoadBalancer 接口实现 choose(...)
}
```

进程内 Java 插件运行在 Gateway 进程内，需避免阻塞 Netty 事件循环、泄漏线程/连接或记录敏感请求数据；需要进程隔离或多语言开发时优先使用 `ext-runners/`。

## Nacos 适配器状态

`rover-gateway-adapter-nacos` 提供可选的 Nacos 服务发现能力。它不是独立进程：用户可以自行添加 adapter 依赖，也可以使用 Maven 的 `nacos` profile（`-Pnacos`）构建带 Nacos 的 Gateway。Nacos Config 和 Nacos 服务注册不在本适配器范围内。
