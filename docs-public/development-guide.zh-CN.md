# 二次开发指南

[English](./development-guide.md) · [源码导览](./CODEBASE_TOUR.zh-CN.md) · [路由级插件](./ROUTE_PLUGINS.zh-CN.md) · [文档索引](./README.md)

这份指南适合需要扩展 Rover-Suite 或维护私有分支的团队。Rover-Suite 倾向使用显式的扩展点和尽可能小的部署面，优先选择能解决问题的最小扩展方式。欢迎提交 Issue、讨论和聚焦明确的 Pull Request；大型设计变更建议先提交 Issue 对齐方案。

面向普通使用者的插件创建、打包、配置和验证流程，请看[插件开发与接入](./plugin-development.zh-CN.md)；快速定位全仓代码结构与核心数据面类，请看[源码导览（CODEBASE_TOUR）](./CODEBASE_TOUR.zh-CN.md)。

## 1. 本地开发

环境要求：

- JDK 17+
- Maven 3.6+
- 可选多语言运行时：仅在改动对应组件时需要 Rust 1.70+（`roverctl`、`ext-runners/rust-runner`）、Python 3（`clients/python`、`ext-runners/python-runner`）、Node.js 18+（`clients/node`、Admin 前端 JS 测试、`rover-gateway-test/stream-lab`）、Go 1.21+（`clients/go`）或 PHP / CMake（`examples/http-registration`）

构建、Checkstyle 门禁并运行全部 Java 测试：

```bash
# 代码可读性与规范门禁（0 违规，已绑定 validate 阶段）
mvn -o checkstyle:check

# 全量编译与单元测试
mvn clean verify
```

定向测试：

```bash
mvn -pl rover-nameserver-core -am test
mvn -pl rover-nameserver-client -am test
mvn -pl rover-gateway-core -am test
```

为另一个本地项目安装 SNAPSHOT 构件：

```bash
mvn clean install -DskipTests
```

端到端运行方式见[快速上手](./quick-start.zh-CN.md)。

## 2. 模块地图

仓库根 [`pom.xml`](../pom.xml) 包含 **10 个 Maven 子模块**（连同根父 POM 共 11 个 `pom.xml`），并配套 3 个多语言独立目录（`roverctl/`、`ext-runners/`、`clients/`）：

### 10 个 Maven 子模块

| 模块 | 职责 |
| :--- | :--- |
| [`rover-common`](../rover-common/) | 公共模型、协议原语、SQLite/MySQL/PG/H2 数据源抽象、JSON/配置工具与公开 SPI 契约（含 `RoutePluginFactory`、`Filter`、`LoadBalancer`、`ServiceDiscovery`） |
| [`rover-nameserver-core`](../rover-nameserver-core/) | 注册表、owner、健康过期、推送、TCP listener、HTTP Client API（含 `GET /v1/client/instances` ETag 304 发现）与管理适配层 |
| [`rover-nameserver-bootstrap`](../rover-nameserver-bootstrap/) | Nameserver YAML 映射与可执行进程装配 |
| [`rover-nameserver-client`](../rover-nameserver-client/) | Java TCP 客户端、重连/恢复、缓存、查询、订阅 |
| [`rover-nameserver-starter`](../rover-nameserver-starter/) | Spring Boot 自动配置与服务提供方生命周期 |
| [`rover-gateway-core`](../rover-gateway-core/) | Netty Server（原生 BoringSSL TLS/SNI/mTLS/h2/h2c）、Radix 多维路由、18 个路由级预编译插件、共享 Lettuce Redis、多节点 Redis/PG 配置同步、K8s Watch 适配器、四段式过滤器链、HTTP/HTTPS/WSS/HTTP2/gRPC 代理、主动健康检查、W3C/OTLP、发现、负载均衡与持久化路由事务库 |
| [`rover-gateway-bootstrap`](../rover-gateway-bootstrap/) | Gateway YAML 映射与可执行进程装配 |
| [`rover-gateway-adapter-nacos`](../rover-gateway-adapter-nacos/) | 可选 Nacos 服务发现适配器 |
| [`rover-admin`](../rover-admin/) | 可选轻量 UI/Server（`target/app.jar`，瘦身后 **53 MB**、`-61.3%`；默认 SQLite WAL，可切 MySQL/PG/H2），通过 HTTP 调用管理 API，并内建数据库主备 HA 租约（`com.rover.admin.cluster.JdbcDistributedLeaseManager`、`/api/cluster/lease`）；不依赖两个 core 模块 |
| [`rover-gateway-test/backend`](../rover-gateway-test/backend/) | Spring Boot Starter 接入示例与网关功能验证后端 |

### 多语言与运维配套目录

| 目录 | 职责 |
| :--- | :--- |
| [`roverctl/`](../roverctl/) | 零第三方依赖 Rust 单二进制运维与压测 CLI（`diff` / `apply` / `doctor` / `bench`），详见 [ROVERCTL.zh-CN.md](./ROVERCTL.zh-CN.md) |
| [`ext-runners/`](../ext-runners/README.md) | 零依赖跨语言外部插件 Runner（RVRP v1 二进制协议，含 `rust-runner` 与 `python-runner`，支持 UDS / TCP） |
| [`clients/`](../clients/README.md) | 零依赖多语言 Nameserver HTTP SDK（Python / Node.js / Go），支持注册、心跳、注销与 ETag 304 服务发现 |
| [`deploy/helm/`](../deploy/helm/README.md) | 生产级 Kubernetes Helm v2 Chart（内置 HPA、PDB、TLS/mTLS、ZGC 与 K8s Watch RBAC） |
| [`deploy/observability/`](../deploy/observability/README.md) | Grafana v10+ 监控大盘与 Prometheus 告警规则（对齐 `/_manage/prometheus`） |
| [`site/`](../site/index.html) | 静态产品官网与交互式架构展示页 |

运行时链路、依赖方向与核心数据面类索引见[架构说明](./architecture.zh-CN.md)与[源码导览](./CODEBASE_TOUR.zh-CN.md)。

## 3. 先选择扩展方式

| 需求 | 推荐扩展方式 |
| :--- | :--- |
| 按路由挂载鉴权、WAF、限流、缓存、压缩、gRPC 转码、CORS、改写、Mock、故障注入、流量镜像 | 内置 18 路由级插件或自定义 [`RoutePluginFactory`](../rover-common/src/main/java/com/rover/common/spi/plugin/RoutePluginFactory.java) SPI（支持 `pluginConfigs` 模板与热更新），详见 [ROUTE_PLUGINS.zh-CN.md](./ROUTE_PLUGINS.zh-CN.md) |
| 使用 Rust / Python 等非 Java 语言写网关路由前置插件 | 内置 `ext-plugin-pre-req` + [`ext-runners/`](../ext-runners/README.md)（RVRP v1 外部 Runner） |
| 非 Java 服务注册与发现 | 优先复用 [`clients/`](../clients/README.md)（Python / Node.js / Go 零依赖 SDK）；其他语言按 OpenAPI 实现 HTTP Client API，无需改服务端 |
| 全网关统一拦截、跨路由审计或配合 `ConfigurablePlugin` 动态调参 | 全局 `Filter` 插件 JAR |
| 增加上游选择算法 | `LoadBalancer` 插件 JAR |
| 接入外部发现源 | 源码级 `ServiceDiscovery` 适配与 Gateway 装配 |
| 增加服务提供方传输协议 | 调用 `RegistrationService` 的源码适配层 |
| 改变租约存储、revision 或 owner 语义 | 修改 core，并增加并发与兼容测试 |
| 增加可热更的运行时配置 | Runtime key + manager + applier + 线程安全应用 |

`RoutePluginFactory`、`Filter` 和 `LoadBalancer` 三类 SPI 均支持 `plugins/` 目录 ServiceLoader JAR；`ServiceDiscovery` 当前只提供源码契约，不会从 `plugins/` 目录加载。

## 4. 路由级 `RoutePluginFactory` 与全局 `Filter` 插件

日常业务治理优先使用**路由级插件** [`RoutePluginFactory`](../rover-common/src/main/java/com/rover/common/spi/plugin/RoutePluginFactory.java)（位于四段式过滤器链第 1.5 段 `RoutePluginFilter`）：在 `create(Map<String, Object> config)` 编译期完成参数校验与结构预编译，热路径直接执行不可变 [`RoutePlugin`](../rover-common/src/main/java/com/rover/common/spi/plugin/RoutePlugin.java)，并通过 `META-INF/services/com.rover.common.spi.plugin.RoutePluginFactory` 自动发现（也支持在嵌入式网关通过 `RoutePluginFactory.of(...)` / `stateless(...)` 注册）。完整示例见 [ROUTE_PLUGINS.zh-CN.md](./ROUTE_PLUGINS.zh-CN.md) 与 [插件开发与接入](./plugin-development.zh-CN.md)。

需要作用于全部请求的全局过滤器时，实现 [`Filter`](../rover-common/src/main/java/com/rover/common/spi/filter/Filter.java)：

```java
package example.rover;

import com.rover.common.spi.filter.Filter;
import com.rover.common.spi.filter.FilterChain;
import com.rover.common.spi.filter.RequestContext;
import java.util.concurrent.CompletableFuture;

public final class TenantContextFilter implements Filter {
    @Override
    public int getOrder() {
        return -100;
    }

    @Override
    public CompletableFuture<Void> doFilter(RequestContext context, FilterChain chain) {
        String tenant = context.requestHeader("X-Tenant-Id");
        if (tenant == null || tenant.isBlank()) {
            context.reject(400, "Missing X-Tenant-Id");
            return CompletableFuture.completedFuture(null);
        }
        context.setAttribute("tenant", tenant);
        return chain.doFilter(context);
    }
}
```

在插件 JAR 中添加服务描述文件：

```text
META-INF/services/com.rover.common.spi.filter.Filter
```

文件内容是实现类全名：

```text
example.rover.TenantContextFilter
```

将 JAR 放到 `filters.pluginDir`（默认 `plugins`），或在 `filters.classes` 中填入带 public 无参构造器的类。
`getOrder()` 越小越先执行。避免阻塞 Netty 线程，需要返回 `CompletableFuture`；插件实例要线程安全，最好无状态。

[`RequestContext`](../rover-common/src/main/java/com/rover/common/spi/filter/RequestContext.java) 已直接暴露请求与响应操作能力，包括读写属性、读取请求方法/路径/URI/IP/Query/请求头、修改上游请求头与 URI、登记响应头改写（`addResponseHeaderOp`），以及**直接短路回写响应**：`context.reject(status, body)`（纯文本响应）与 `context.writeResponse(status, contentType, headers, body)`（自定义状态码、Content-Type 与响应头）。无需强转内部 `GatewayRequestContext`，插件只需 `provided` 依赖 `rover-common` 并与宿主版本保持一致即可。

当前没有插件目录 watcher。外挂 JAR 在启动或过滤器链重建时扫描；新增或替换 JAR 后重启 Gateway 是最可预期的发布方式（而路由级插件的配置挂载与调整可通过 `/_manage/routes/plugins` 原子热更新）。实现见
[`RoutePluginRegistry`](../rover-gateway-core/src/main/java/com/rover/gateway/core/plugin/RoutePluginRegistry.java) 与
[`GatewayFilterAssembler`](../rover-gateway-core/src/main/java/com/rover/gateway/core/filter/GatewayFilterAssembler.java)。

## 5. LoadBalancer 插件

实现 [`LoadBalancer`](../rover-common/src/main/java/com/rover/common/spi/loadbalance/LoadBalancer.java)：

```java
package example.rover;

import com.rover.common.model.ServiceInstance;
import com.rover.common.spi.loadbalance.LoadBalanceContext;
import com.rover.common.spi.loadbalance.LoadBalancer;

public final class FirstAvailableLoadBalancer implements LoadBalancer {
    @Override
    public String name() {
        return "first_available";
    }

    @Override
    public ServiceInstance choose(LoadBalanceContext context) {
        return context.hasInstances() ? context.getInstances().get(0) : null;
    }
}
```

将实现类写入：

```text
META-INF/services/com.rover.common.spi.loadbalance.LoadBalancer
```

配置：

```yaml
rover:
  gateway:
    filters:
      pluginDir: plugins
    loadbalance:
      strategy: first_available
```

`strategy` 也可以使用实现类全名。`choose` 会被并发调用：避免修改候选列表，内部状态需要线程安全。只有算法需要跟踪在途请求时才实现 `onStart`/`onComplete`。插件实例没有 close 回调。

插件 JAR 在策略创建/切换时扫描，不会持续监听目录。实现见
[`LoadBalancerFactory`](../rover-gateway-core/src/main/java/com/rover/gateway/core/loadbalance/LoadBalancerFactory.java)。

## 6. 注册扩展

### 增加语言参考实现

以 [OpenAPI v1](../rover-nameserver-core/src/main/resources/openapi/rover-registration-v1.yaml) 为契约，并保留
[服务注册指南](./service-registration.zh-CN.md#33-生命周期行为)中的状态机。新参考应包含：

- 一份依赖尽可能少的小型实现。
- 业务 ready 后启动、进程退出前关闭的接入示例。
- 固定间隔重试/心跳、有界超时与单一在途请求。
- 对 `INSTANCE_NOT_FOUND`、`STALE_SESSION`、鉴权与暂态错误的精确处理。
- 验证状态转移、重试时间、序列化与关闭的本地假服务端测试。
- README 中的多 worker/运行时限制。

避免为每种语言新增一套 Nameserver endpoint。

### 增加服务提供方传输层

现有两条传输路径统一进入
[`RegistrationService`](../rover-nameserver-core/src/main/java/com/rover/nameserver/core/registration/RegistrationService.java)：

```mermaid
flowchart TB
    subgraph Adapter["传输适配"]
        direction LR
        TCP["TCP listeners"]
        HTTP["NameserverClientApi"]
    end

    RS["RegistrationService"]

    subgraph Core["统一编排"]
        direction LR
        Registry["ServiceRegistry"]
        Push["PushService"]
        Metrics["Metrics"]
    end

    TCP --> RS
    HTTP --> RS
    RS --> Registry
    RS --> Push
    RS --> Metrics

    classDef adapter fill:#F8FAFC,stroke:#64748B,color:#0F172A,stroke-width:1.5px;
    classDef domain fill:#EAF4FF,stroke:#2563EB,color:#172554,stroke-width:2px;
    classDef core fill:#F5F3FF,stroke:#7C3AED,color:#3B0764,stroke-width:1.5px;
    class TCP,HTTP adapter;
    class RS domain;
    class Registry,Push,Metrics core;
    style Adapter fill:#FFFFFF,stroke:#CBD5E1,stroke-width:1px;
    style Core fill:#FFFFFF,stroke:#CBD5E1,stroke-width:1px;
```

新 adapter 只应处理传输编解码、鉴权、DTO 校验、owner 构造与状态映射。需要调用 `RegistrationService`；直接写
[`ServiceRegistry`](../rover-nameserver-core/src/main/java/com/rover/nameserver/core/registry/ServiceRegistry.java)
会绕过统一的 push/metrics 编排，也容易错误处理 registry 返回结果。原子幂等、revision 与 owner 检查本身位于 registry 实现中。

使用 [`RegistrationOwner`](../rover-nameserver-core/src/main/java/com/rover/nameserver/core/registration/RegistrationOwner.java)
表示传输/session owner，并严格映射
[`RegistrationResult`](../rover-nameserver-core/src/main/java/com/rover/nameserver/core/registration/RegistrationResult.java)，
不能削弱条件心跳/注销。`/v1/client/**` 与 `/_manage/**` 的 HTTP 路由隔离在
[`NameserverHttpApiHandler`](../rover-nameserver-core/src/main/java/com/rover/nameserver/core/manage/NameserverHttpApiHandler.java)中实现。

需要保持以下不变量：

- 注册表更新与 owner 检查原子完成。
- 同 owner、数据未变的重复注册幂等，不重复推送快照。
- 对消费方可见的变更增加服务 revision，并且只推送一次。
- 旧 owner、断连回调和过时过期扫描不能删除新 owner。
- 除非明确通过架构变更，在线实例继续保持纯内存软状态。

这些是扩展层需要遵守的目标不变量，不表示当前所有发现边缘都已经收口。当前最后实例空快照与多 `group` 推送隔离的
已知边界见[使用指南](./user-guide.zh-CN.md#9-当前运行边界)。修改注册表快照、推送或 Gateway 缓存时，需要同时覆盖：

- 精确分组订阅只能收到该组实例，通配订阅应收到完整服务快照。
- 同一 epoch 内更高 revision 的合法空快照能够清除最后一个实例，且不能被旧空快照回滚。
- push 丢失、拒绝或首次订阅失败后，query/reconcile 能恢复到 Nameserver 当前状态。

## 7. ServiceDiscovery 适配

[`ServiceDiscovery`](../rover-common/src/main/java/com/rover/common/spi/discovery/ServiceDiscovery.java)
定义 `start`、`getInstances`、`ensureWatch`、`close`。远端 watch/对账应在后台执行，`getInstances` 在请求路径中只读取本地缓存。

当前它不是可直接放入 `plugins` 目录的插件。`static` 走空实现；其它类型由
[`ServiceDiscoveryLoader`](../rover-gateway-core/src/main/java/com/rover/gateway/core/discovery/ServiceDiscoveryLoader.java)
用 ServiceLoader 找工厂。Nameserver 工厂在 core 里；Nacos 在可选模块里。
不做 Redis 发现：Redis 没有官方 Naming 协议，上报/拉取/摘除都得自研，和 Nacos/Nameserver 不是一类东西。
真有第三个中心（且它自带发现协议）再加类型：

1. 在 [`DiscoveryType`](../rover-gateway-core/src/main/java/com/rover/gateway/core/discovery/DiscoveryType.java) 加一个值，并补配置映射。
2. 实现 `ServiceDiscoveryFactory`，写入 `META-INF/services`。
3. 生命周期、缓存、重连/watch、对账测试。
4. 使用与部署文档。

`NACOS` 由可选的 `rover-gateway-adapter-nacos` 模块提供。可以使用 `-Pnacos` 打包 Gateway，或自行添加 adapter 依赖；当前只提供服务发现，不包含 Nacos Config 和服务注册。

## 8. 运行时配置扩展

启动配置顺序是 `./config/*.yml > classpath YAML > 代码默认值`。运行时 overlay 只支持已注册的热更键。当前热更范围有意保持在受控集合（详见 [`GatewayRuntimeConfigManager`](../rover-gateway-core/src/main/java/com/rover/gateway/core/config/GatewayRuntimeConfigManager.java)）：

- Gateway：代理请求超时（`gateway.request.timeoutMillis`）、metrics（`metrics.*`）、Filter 总开关（`filter.enabled`）、全局本地限流（`rateLimit.*`）、进程内熔断（`circuitBreaker.*`）、连接失败重试（`retry.enabled`）、请求链路追踪（`trace.*`）以及实现 `ConfigurablePlugin` 的插件配置（`gateway.plugin.<namespace>.<key>`）。
- Nameserver：健康扫描周期、心跳超时、实例过期、push 开关。

`gateway.loadbalance.strategy` 属于启动/插件装配配置，不在运行时热更新范围内（直接调用更新会抛出 `UnsupportedOperationException`），需在 `rover-gateway.yml` 中修改并重启 Gateway。此外，端口、绑定地址、TLS 证书与出站客户端（`proxy.outbound` / `server.ioTransport`）、主动健康检查、存储引擎（`storage.*`）、token、发现类型、插件路径/类、Client API 开关和全局 CORS 均需要重启生效。路由表与路由级插件/模板支持通过 `/_manage/routes`、`/_manage/routes/plugins`、`/_manage/plugin-configs` 原子热更新（路由 overlay 整体替代 YAML 路由）。

增加热配置键时：

1. 将 key 加入对应组件的 `*RuntimeConfigKeys`。
2. 在 `*RuntimeConfigManager` 注册校验和归一化。
3. 在 `*RuntimeConfigApplier` 中处理。
4. 线程安全地应用到在线运行时，不泄漏线程，不破坏在途请求。
5. Server 启动时注入 YAML 初值，并增加更新/回滚/重启测试。

公共机制入口是
[`AbstractRuntimeConfigManager`](../rover-common/src/main/java/com/rover/common/config/AbstractRuntimeConfigManager.java)。

## 9. 兼容边界

项目当前是 `1.0.0-SNAPSHOT`，还不建议假设二进制兼容已稳定。

- 将 `/v1` OpenAPI、已文档化配置键和 `rover-common` SPI 视为主要公开契约。
- `rover-*-core` 中的注册、Runtime、Netty 类属于源码二开内部面，升级可能需要重新编译和迁移。
- Java TCP Client/Starter 与 Nameserver 使用匹配版本。
- 避免复用已删除的协议字段 ID，避免静默修改状态机含义。
- 用户可见行为变更时，同步更新中英文公开文档。

## 10. 验证与变更检查

Java Checkstyle 门禁与核心测试：

```bash
# 0 违规门禁（已绑定 validate 阶段）
mvn -o checkstyle:check

# 全量构建与单元测试
mvn clean verify
```

Admin 前端 JS 单元测试（Node 18+）：

```bash
node --test rover-admin/src/test/js/*.test.cjs
```

多语言 CLI、外部 Runner 与客户端 SDK 测试：

```bash
# Rust: roverctl 与 rust-runner（离线零依赖）
(cd roverctl && cargo test --offline)
(cd ext-runners/rust-runner && cargo test --offline)

# Python: clients SDK 与 python-runner
python3 -m unittest clients/python/test_rover_nameserver.py
python3 -m unittest ext-runners/python-runner/test_runner.py

# Node.js: clients SDK
node --test clients/node/rover-nameserver.test.mjs

# Go: clients SDK
(cd clients/go && go test ./...)
```

历史 HTTP Registrar 示例检查（`examples/http-registration/`）：

```bash
node --test examples/http-registration/node/rover_registrar.test.js
python3 -m unittest discover -s examples/http-registration/python -p 'test_*.py'
(cd examples/http-registration/go && go test ./...)
php -l examples/http-registration/php/RoverHttpRegistrar.php
php -l examples/http-registration/php/example.php
cmake -S examples/http-registration/cpp -B build/rover-http
cmake --build build/rover-http
```

本地 Compose 发现行为（可选）：

```bash
./deploy/scripts/demo-fault.sh
```

历史 Compose 实测（2026-08-26）：20 次 hello 为 10 / 10；`docker stop` / `kill` 其中一个都是立刻躲开；`docker pause` 约 35 秒躲开；
停 Nameserver 约 2 秒内仍转；停最后一个实例立刻 502，约 17 秒后 503。这不是当前固定延迟：新版已接受较新 revision 的空实例快照并清空缓存。
`docker kill` 走断连清理，不是心跳超时。说明见 [`deploy/docker/README.md`](../deploy/docker/README.md)。

合入维护分支前：

- 运行变更模块的定向测试；跨模块变更运行 `mvn test` 或 `mvn clean verify`。
- 新的 core/插件行为补充并发、异常与重载测试。
- 避免提交密钥、本地 `config/` 文件、生成二进制和 IDE 文件。
- 在脏工作区保留其他用户变更。
- 契约变更时同步更新 OpenAPI、示例、两份根 README 与公开指南。
- 在变更记录中说明行为变化、兼容影响、验证命令与已知运行限制。

公开反馈可提交 Issue、讨论或 Pull Request；维护私有分支时仍建议保持变更聚焦，便于小团队审阅、回滚和维护。
