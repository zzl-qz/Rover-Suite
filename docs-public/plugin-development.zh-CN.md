# 插件开发与接入

[English](./plugin-development.md) · [路由级插件使用指南](./ROUTE_PLUGINS.zh-CN.md) · [跨语言外部 Runner](../ext-runners/README.md) · [文档索引](./README.md)

Rover Gateway 提供 **3 类进程内可插拔 Java 扩展点** 与 **1 套跨语言外部插件 Runner**：

1. **路由级插件（首选：`RoutePluginFactory` SPI）**：按路由声明式挂载，内置 **18 个预编译插件**（`access-log`、`mock-response`、`proxy-cache`、`ip-restriction`、`request-validation`、`waf`、`cors`、`circuit-breaker`、`fault-injection`、`key-auth`、`jwt-auth`、`ext-plugin-pre-req`、`rate-limit`、`grpc-transcode`、`header-rewrite`、`response-rewrite`、`response-compress`、`traffic-mirror`），支持 `pluginConfigs` 模板复用、Admin 可视化编排以及 `/_manage/routes/plugins` 原子热更新与回滚；业务自定义插件同样可以通过 `plugins/` 外挂 JAR SPI 或 Java 编程注册接入。详见 [路由级插件使用指南](./ROUTE_PLUGINS.zh-CN.md)。
2. **全局 `Filter` 插件（`Filter` SPI）**：作用于全局四段式过滤器链，适合跨路由的底层统一拦截或与 `ConfigurablePlugin` 配合动态调参。
3. **负载均衡策略插件（`LoadBalancer` SPI）**：作为 `UpstreamSelectFilter` / `ProxyForwardFilter` 共享 `UpstreamSelector` 的策略插槽，从候选健康实例中选择上游。
4. **跨语言外部插件 Runner（`ext-plugin-pre-req`，RVRP v1）**：无需编写 Java 代码，通过二进制帧协议（支持 Rust 与 Python 的 UDS / TCP）将路由请求上下文交由独立外部进程处理，源码与快速上手见 [`ext-runners/README.md`](../ext-runners/README.md)。

进程内 Java 插件直接参与 Gateway 请求链路，不属于独立服务或 Admin 插件，建议始终与当前 Rover-Suite 版本保持一致。这篇指南帮助你从零创建、声明 SPI、打包、配置并验证可加载的 Gateway 插件；发布前建议在与目标环境一致的 JDK（17+）和 Rover-Suite 版本上验证。

## 扩展点与加载路径总览

当前可以直接把 JAR 放入 Gateway `plugins` 目录（`rover.gateway.filters.pluginDir`）的 Java 插件扩展点有 **3 类**，并可搭配跨语言外部 Runner 使用：

| 扩展点 / 形态 | 作用域与热更新能力 | SPI 自动发现 | 显式配置 / 其他接入方式 |
| --- | --- | --- | --- |
| **路由级插件 `RoutePluginFactory`（首选）** | 按路由编排、支持 `pluginConfigs` 模板复用与 `/_manage/routes/plugins` 原子热更新/回滚 | `META-INF/services/com.rover.common.spi.plugin.RoutePluginFactory`，加载后按 `name()` 在路由 YAML 或管理 API 中引用 | 嵌入式 Java 可通过 `GatewayHttpServer.builder().registerPlugin(...)` 或 `RoutePluginFactory.of` / `stateless` 注册 |
| **全局 `Filter` 插件** | 全局四段式过滤器链（所有请求） | `META-INF/services/com.rover.common.spi.filter.Filter`，加载后按 `getOrder()` 组装过滤器链 | `rover.gateway.filters.classes` 填 Filter 全限定类名 |
| **负载均衡策略 `LoadBalancer`** | `UpstreamSelector` 上游选点插槽 | `META-INF/services/com.rover.common.spi.loadbalance.LoadBalancer`，通过 `name()` 配置选择 | `rover.gateway.loadbalance.strategy` 直接填写实现类全限定名 |
| **外部插件 Runner（`ext-plugin-pre-req`）** | 独立进程（Rust / Python 等），按路由经 RVRP v1（UDS / TCP）调用 | 无需 Java JAR；由内置 `ext-plugin-pre-req` 路由插件驱动 | 在路由 `plugins.ext-plugin-pre-req` 中配置 `socket`（`unix://...` 或 `tcp://...`）与 `conf`，详见 [`ext-runners/README.md`](../ext-runners/README.md) |

三类 Java 进程内插件共用同一个 `pluginDir` 目录扫描机制（`PluginSpiLoader`）。Gateway 使用清晰的**四段式过滤器链**（见 `GatewayFilterAssembler`）：

```text
AccessLogFilter (MIN+100) → MetricsFilter (MIN+200)
  → 1.   RouteMatchFilter (MIN+250)       路由匹配前置，挂上 RouteConfig
  → 1.5  RoutePluginFilter (MIN+275)      按路由执行预编译 RoutePlugin 链（含内置 18 插件与自定义 SPI / ext-plugin-pre-req）
  → 2.   RateLimitFilter / 外部 Filter (MIN+300~)  全局治理与用户 Filter 插件（命中路由级 rate-limit 时跳过全局限流）
  → 3.   UpstreamSelectFilter (MAX-100)   灰度版本 + 服务发现 + 隔离/熔断 + LoadBalancer 选点
  → 4.   ProxyForwardFilter (MAX)         流式转发 + 失败换台重试 + 响应头改写
```

负载均衡策略不是独立 `Filter` 节点，而是第 3、4 段共享的 `UpstreamSelector` 中的策略插槽。`ServiceDiscovery`、注册传输适配器和 Nacos 适配器当前属于源码级扩展，不会通过 `plugins` 目录直接挂载。EventBus 的 `ServiceLoader` 也不是本目录插件机制。

### 路由级插件 vs 全局 Filter 如何选择

- **日常业务治理（鉴权、WAF、本地/Redis 限流、代理缓存、流式压缩、入参校验、路由熔断、gRPC 转码、异步访问日志、IP 限制、CORS、请求/响应改写、Mock、故障注入、流量镜像）**：优先直接使用内置 **18 个路由级插件**，或编写 `RoutePluginFactory` SPI 插件。它只在配置了该插件的路由上执行，支持 `pluginConfigs` 模板复用、`_priority` 调整、`_disabled` 一键止血以及 `/_manage/routes/plugins` 原子热更新。
- **跨语言团队（Rust / Python / Go / C++）**：直接使用 `ext-plugin-pre-req` + [`ext-runners/`](../ext-runners/README.md)（RVRP v1 二进制协议），零 Java 代码即可编写路由前置插件，且支持 `allowDegradation: true` 故障降级。
- **全局横切能力（对全网关生效的统一上下文、自定义审计或配合 `ConfigurablePlugin` 热调参）**：实现全局 `Filter` SPI。

### 全局 Filter 的两种装配方式如何选择

| 方式 | 使用体验 | 适用场景 |
| --- | --- | --- |
| **SPI 自动发现** | 在 JAR 的 SPI 文件登记实现类即可；Gateway 会加载全部已登记的 Filter，YAML 不必逐个维护类名 | 希望“放入即启用”的独立能力，或该 JAR 内所有 Filter 都随环境一并加载 |
| **显式类名** | 不需要 SPI 文件；JAR 放入 `pluginDir` 后，再用 `filters.classes` 列出要启用的完整类名 | 一个 JAR 中有多个可选 Filter，或希望由部署配置精确决定哪些类生效 |

SPI 更省事，但登记的 Filter 都会被加载。显式类名更灵活，但新增、删除或改类名后，需要同步维护配置并重启 Gateway。

## 1. 选择扩展点

| 扩展点 | 用途 | 接入方式 |
| --- | --- | --- |
| `com.rover.common.spi.plugin.RoutePluginFactory`（首选） | 按路由预编译执行的业务治理插件，支持模板复用与热更新/回滚 | SPI 自动发现（`plugins/` JAR），或在嵌入式网关中调用 `registerPlugin(...)` |
| `com.rover.common.spi.filter.Filter` | 全局请求链路中做统一鉴权、灰度标记、审计、自定义分布式限流等 | SPI 自动发现，或在 `filters.classes` 中填写全限定类名 |
| `com.rover.common.spi.loadbalance.LoadBalancer` | `UpstreamSelector` 上游选点策略，从健康候选实例中选择目标 | SPI `name()` 选择，或直接填写实现类全限定名 |
| `ext-plugin-pre-req`（RVRP v1 外部 Runner） | 使用 Rust / Python 等非 Java 语言编写路由前置插件 | 启动 `ext-runners/` 进程，并在路由 `plugins.ext-plugin-pre-req` 配置 `socket` 与 `conf` |

无论 `RoutePlugin` 还是 `Filter`，放行后续链路都需要调用 `chain.doFilter(context)`。读取请求头可使用 `context.requestHeader(name)`，改写请求头/URI 可使用 `setRequestHeader` / `addRequestHeader` / `removeRequestHeader` / `setRequestUri`，改写响应头可调用 `addResponseHeaderOp(...)`，拒绝或短路请求可直接调用 `context.reject(status, body)` 或 `context.writeResponse(status, contentType, headers, body)` 并返回 `CompletableFuture.completedFuture(null)`。Filter 的 `getOrder()` 越小越早执行；路由级插件则按 `defaultPriority()`（或路由配置中的 `_priority`）升序执行。Gateway 全局本地限流通过 `rover.gateway.rateLimit` 控制（当路由已启用路由级 `rate-limit` 插件时自动跳过全局限流）；进程内熔断走 `rover.gateway.circuitBreaker`，失败换台重试走 `rover.gateway.retry.enabled`，二者均集成在 `UpstreamSelectFilter` / `ProxyForwardFilter` 中，不是独立 Filter。

## 2. 创建最小 Maven 插件项目

插件项目只需要在编译期依赖 `rover-common`。运行时 Gateway 已经提供这份依赖，所以不建议把 `rover-common` 或整套 Gateway 重新打进插件 JAR。也建议避免使用 shade 把 Rover 类复制一份。

```xml
<dependency>
  <groupId>com.rover</groupId>
  <artifactId>rover-common</artifactId>
  <version>1.0.0-SNAPSHOT</version>
  <scope>provided</scope>
</dependency>
```

如果当前版本尚未发布到 Maven 仓库，先在 Rover-Suite 根目录执行 `mvn -DskipTests install`，或把 `rover-common` 发布到团队内部仓库。插件的 Java 版本应与 Gateway 的 JDK 兼容（当前项目要求 JDK 17+）。

## 3. 实现插件类

### 路由级插件 `RoutePluginFactory` 示例（首选）

`RoutePluginFactory` 在启动或路由热更新时把路由配置预编译为不可变的 `RoutePlugin` 实例，避免热路径重复解析配置。完整 18 个内置插件、YAML `pluginConfigs` 模板与管理口热更新示例见 [路由级插件使用指南](./ROUTE_PLUGINS.zh-CN.md)。

```java
package com.example.rover;

import com.rover.common.spi.plugin.PluginConfigReader;
import com.rover.common.spi.plugin.RoutePlugin;
import com.rover.common.spi.plugin.RoutePluginFactory;
import java.util.Map;
import java.util.concurrent.CompletableFuture;

public final class TenantGuardPluginFactory implements RoutePluginFactory {
    @Override
    public String name() {
        return "tenant-guard";
    }

    @Override
    public int defaultPriority() {
        return 220;
    }

    @Override
    public RoutePlugin create(Map<String, Object> config) {
        String expected = PluginConfigReader.requiredString(config, "tenant");
        return (ctx, chain) -> {
            if (!expected.equals(ctx.requestHeader("X-Tenant-Id"))) {
                ctx.reject(403, "Tenant mismatch");
                return CompletableFuture.completedFuture(null);
            }
            return chain.doFilter(ctx);
        };
    }
}
```

### 跨语言外部插件 Runner（`ext-plugin-pre-req`，RVRP v1）

若希望使用 **Rust** 或 **Python** 编写路由前置插件，无需编译 Java JAR：直接运行 [`ext-runners/`](../ext-runners/README.md) 中的 Rust（UDS/TCP）或 Python（UDS/TCP）Runner，并在路由中挂载内置 `ext-plugin-pre-req` 插件：

```yaml
plugins:
  ext-plugin-pre-req:
    socket: unix:///tmp/rover-rust.sock   # 或 tcp://127.0.0.1:19900
    timeoutMillis: 300
    poolSize: 8
    allowDegradation: false
    conf:
      - name: rust-guard
        value:
          header: X-Api-Token
          token: secret-token
```

### 全局 Filter 示例

```java
package com.example.rover;

import com.rover.common.spi.filter.Filter;
import com.rover.common.spi.filter.FilterChain;
import com.rover.common.spi.filter.RequestContext;
import java.util.concurrent.CompletableFuture;

public final class RequestTagFilter implements Filter {
    @Override
    public String getName() {
        return "request-tag";
    }

    @Override
    public int getOrder() {
        return 100;
    }

    @Override
    public CompletableFuture<Void> doFilter(RequestContext context, FilterChain chain)
            throws Exception {
        context.setAttribute("plugin", "request-tag");
        return chain.doFilter(context);
    }
}
```

### LoadBalancer 示例

```java
package com.example.rover;

import com.rover.common.model.ServiceInstance;
import com.rover.common.spi.loadbalance.LoadBalanceContext;
import com.rover.common.spi.loadbalance.LoadBalancer;

public final class FirstHealthyLoadBalancer implements LoadBalancer {
    @Override
    public String name() {
        return "first_healthy";
    }

    @Override
    public ServiceInstance choose(LoadBalanceContext context) {
        return context.getInstances().isEmpty()
                ? null
                : context.getInstances().get(0);
    }
}
```

实现类需要是 `public`、可实例化，并提供无参构造函数。LoadBalancer 只会收到调用方已经筛选出的候选实例。没有实例时建议返回 `null`。通常不建议在插件中自行查询 Nameserver。

### 可选：让 Admin 动态配置插件

`Filter` 和 `LoadBalancer` 都可以选择实现 `ConfigurablePlugin`。Gateway 会把每个声明字段注册为
`gateway.plugin.<namespace>.<key>`，在 Admin 的“插件配置”分组中展示；保存时会先校验、立即调用插件回调，并写入
Gateway runtime overlay。

```java
import com.rover.common.spi.plugin.ConfigurablePlugin;
import com.rover.common.spi.plugin.PluginConfigProperty;
import com.rover.common.spi.filter.Filter;
import com.rover.common.spi.filter.FilterChain;
import com.rover.common.spi.filter.RequestContext;
import java.util.List;
import java.util.concurrent.CompletableFuture;

public final class RequestTagFilter implements Filter, ConfigurablePlugin {
    private volatile boolean enabled = true;
    private volatile String tag = "request-tag";

    @Override public String configNamespace() { return "request-tag"; }

    @Override
    public List<PluginConfigProperty> configProperties() {
        return List.of(
                new PluginConfigProperty("enabled", "true", "是否写入请求标签",
                        List.of("true", "false"), false),
                new PluginConfigProperty("tag", "request-tag", "写入的标签值"));
    }

    @Override
    public void validateConfig(String key, String value) {
        if ("enabled".equals(key) && !"true".equalsIgnoreCase(value)
                && !"false".equalsIgnoreCase(value)) {
            throw new IllegalArgumentException("enabled 仅支持 true/false");
        }
        if ("tag".equals(key) && (value == null || value.isBlank())) {
            throw new IllegalArgumentException("tag 不能为空");
        }
    }

    @Override
    public void applyConfig(String key, String value) {
        switch (key) {
            case "enabled" -> enabled = Boolean.parseBoolean(value);
            case "tag" -> tag = value;
            default -> throw new IllegalArgumentException("未知插件配置：" + key);
        }
    }

    @Override
    public CompletableFuture<Void> doFilter(RequestContext context, FilterChain chain) {
        if (enabled) {
            context.setAttribute("plugin", tag);
        }
        return chain.doFilter(context);
    }
}
```

下面是一个真实的最小 Filter 插件：`DemoBlockFilter` 实现 `Filter`，以 `getOrder()` 决定顺序；示例中的
`System.out.println` 仅用于首次接入验证，正式插件应使用项目统一日志，并避免逐请求输出大量日志。

![最小 Filter 插件示例](./images/plugin/filter-plugin-filter-code.png)

插件字段的初始值建议与 `configProperties()` 中的默认值保持一致。`configNamespace()` 和字段 key 仅支持字母、数字、
点、下划线和连字符。完整键在当前已装配插件中需要保持唯一。回调运行在 Gateway 管理请求中，建议只替换本地状态。避免在回调里做阻塞 I/O、
远程调用或不可逆操作。只有当前已装配插件才会显示。新增、替换或删除插件 JAR 后，仍需要重启 Gateway。

## 4. 声明 SPI

在插件项目中创建以下文件之一（或按需同时创建）：

```text
src/main/resources/META-INF/services/com.rover.common.spi.plugin.RoutePluginFactory
src/main/resources/META-INF/services/com.rover.common.spi.filter.Filter
src/main/resources/META-INF/services/com.rover.common.spi.loadbalance.LoadBalancer
```

每个文件每行写一个实现类的全限定名。这里填写类名，不填写 `.class` 或 JAR 路径。例如：

```text
com.example.rover.TenantGuardPluginFactory
```

```text
com.example.rover.RequestTagFilter
```

```text
com.example.rover.FirstHealthyLoadBalancer
```

文件名、包名和大小写需要完全匹配。路由级 `RoutePluginFactory` 发现后，可在 `rover-gateway.yml` 的 `routes[].plugins`、`pluginConfigs` 或 `/_manage/routes/plugins` 中按 `name()` 挂载，并通过 `GET /_manage/plugins` 查看元数据。全局 `Filter` 也可以不使用 SPI，而在 `filters.classes` 中显式配置全限定类名；`LoadBalancer` 可以把 `gateway.loadbalance.strategy` 直接设为实现类全限定名。

若选择显式类名方式，可以不提供 SPI 文件。配置示例如下：

```yaml
rover:
  gateway:
    filters:
      enabled: true
      pluginDir: plugins
      classes:
        - org.example.rover.DemoBlockFilter
```

这个配置仍会扫描 `plugins/` 中的 JAR，只是不再通过 SPI 清单选类，而是按配置反射创建指定类。

## 5. 打包并放入 Gateway

```bash
mvn -DskipTests package
mkdir -p <gateway-working-dir>/plugins
cp target/my-rover-plugin-1.0.0.jar <gateway-working-dir>/plugins/
```

在 IntelliJ 的 Maven 面板执行 `package` 后，JAR 位于插件项目的 `target/` 下。将该 JAR 复制到 Gateway
的 `pluginDir`；默认值 `plugins` 表示 **Gateway 进程工作目录** 下的 `plugins/`，不是 Java 源码包，也不是
Admin 的目录。下图展示了已声明 SPI、执行 `package` 并生成 JAR 的完整对应关系。

![声明 SPI 并打包 Filter 插件](./images/plugin/filter-plugin-package-spi.png)

`pluginDir` 控制 Gateway 从哪里扫描插件 JAR。不配置时，默认使用 Gateway 进程工作目录下的 `plugins`。你也可以使用绝对路径或自定义相对路径：

```yaml
rover:
  gateway:
    filters:
      enabled: true
      pluginDir: plugins
      classes:
        - com.example.rover.RequestTagFilter
    loadbalance:
      strategy: first_healthy
```

`pluginDir` 是文件系统目录，不是 classpath 目录。相对路径按 Gateway 进程的当前工作目录解析。一个目录下的所有 `*.jar` 都会被扫描。建议一个插件版本使用唯一文件名，并清理旧版本，避免加载到重复类。

## 6. 验证是否接入成功

1. 启动 Gateway，检查日志中的 `Loaded ... route plugin jar(s)`、`Discovered route plugin: name=...`、`Loaded ... plugin jar(s)`、`Discovered plugin filter via SPI` 或 `Gateway filter chain ready`；对路由级插件可直接调用 `GET /_manage/plugins` 确认已注册元数据及 `source`（`BUILTIN` / `SPI`）。
2. `gateway.loadbalance.strategy` 控制 Gateway 当前使用哪一个负载均衡策略。它可以填写内置策略、LoadBalancer SPI `name()` 或实现类全限定名。该项属于启动/插件装配配置，不在 Admin 中修改。Admin 仪表盘只展示当前运行状态。
3. 多个策略可以共存，但一次只能选中一个全局策略。SPI 名称重复时，Gateway 会启动失败。这里的重复也包括和内置策略同名。
4. 对匹配路由发起一次请求，在请求追踪或业务日志中确认 Filter 已执行。对 LoadBalancer，可以观察请求是否按自定义策略选择实例。
5. 修改插件 JAR、SPI 文件或类路径后重启 Gateway。仅修改可热更新配置时，是否立即生效取决于对应配置项。新增或替换 JAR 不建议依赖热更新。

### 已验证的 Filter SPI 示例

以下本地演示完整验证了 Filter SPI 的两层结果：

1. Gateway 从 `E:\\roverSuite\\plugins` 发现一个 JAR，读取 SPI 声明，识别到
   `org.example.rover.DemoBlockFilter`，并将 `demo-block` 加入过滤器链，顺序为 `100`。
2. 真实请求到达后，日志输出“执行自定义 Filter”，说明它不仅被扫描到，而且确实参与了请求处理。

![Gateway 发现 JAR 并装配 Filter 链](./images/plugin/filter-plugin-gateway-loaded.png)

![真实请求执行自定义 Filter](./images/plugin/filter-plugin-request-executed.png)

对于 `DemoBlockFilter` 这种按请求头拒绝请求的插件，可进一步执行：

```powershell
curl.exe -i -H "X-Demo-Plugin: block" http://127.0.0.1:80/any-matched-route
```

预期返回 `418` 和 `blocked by demo plugin`。未携带该请求头时，插件会调用 `chain.doFilter(context)`。请求会继续交给后续路由与代理处理。

### 已验证的显式类名示例（无 SPI）

在移除 SPI 文件、先执行 Maven `clean` 再 `package` 以清除 `target/` 中的旧资源后，将无 SPI JAR 放回 `plugins/`。
配置 `filters.classes` 为 `org.example.rover.DemoBlockFilter` 并重启 Gateway，真实请求同样进入自定义 Filter。下图同时展示了
配置的完整类名和运行日志中的“执行自定义 Filter”。

![无 SPI 时由 filters.classes 显式加载 Filter](./images/plugin/filter-plugin-class-config-executed.png)

### 已验证的用户自定义限流 Filter 示例

Rover 的内置限流由 `RateLimitFilter` 提供，支持 `token_bucket` 和 `sliding_window` 两个内置算法。如果你要做 IP、用户、
租户、灰度分组或 Redis 分布式限流，通常不需要扩展内部 `RateLimiter`。直接写一个普通 `Filter` 插件会更清晰。

本地演示中的 `DemoRateLimitFilter` 使用显式类名方式装配：

```yaml
rover:
  gateway:
    filters:
      enabled: true
      pluginDir: plugins
      classes:
        - org.example.rover.DemoRateLimitFilter
```

启动日志中可以看到 `demo-rate-limit` 被装进过滤器链，真实连续请求超过阈值后返回 `429`。这证明用户自定义限流和普通
Filter 插件是同一条扩展路径。

![用户自定义限流 Filter 装配成功](./images/plugin/filter-plugin-rate-limit-loaded.png)

![用户自定义限流 Filter 返回 429](./images/plugin/filter-plugin-rate-limit-rejected.png)

### 已验证的 LoadBalancer 全限定类名示例

LoadBalancer 也可以不依赖 SPI 文件，直接把 `gateway.loadbalance.strategy` 写成实现类全限定名。下图使用
`org.example.rover.DemoHighestPortLoadBalancer` 验证：Gateway 从 `plugins/` 中加载 JAR，按类名创建自定义负载均衡器，并在真实请求中执行该策略。

![LoadBalancer 按全限定类名加载并参与请求](./images/plugin/loadbalancer-class-config-executed.png)

注意：`gateway.loadbalance.strategy` 属于启动/插件装配配置，不在 Admin 中修改；如需切换自定义 LoadBalancer，请改
`rover-gateway.yml` 并重启 Gateway。Admin 侧不管理这类配置，可以避免出现“YAML 写了自定义策略，但运行时被管理台改回内置策略”的误判。

对于上例的 `request-tag` 可配置插件，直接调用 Gateway 管理接口修改字段，效果与在 Admin 中保存一致：

```bash
curl -X POST http://127.0.0.1:8080/_manage/configs \
  -H 'Content-Type: application/json' \
  -d '{"key":"gateway.plugin.request-tag.enabled","value":"false"}'
```

下一次请求即可使用新值。`GET /_manage/configs` 会列出当前已装配插件实际声明的全部配置键。

## 7. 常见问题

- **没有发现插件**：确认目录存在、文件扩展名是 `.jar`，且目录按 Gateway 工作目录解析；检查 JAR 内确实包含 `META-INF/services/...`。
- **SPI 文件无效**：文件名需要是接口全限定名，内容需要是实现类全限定名；每行一个类名，不填写 Markdown、逗号或额外后缀。
- **显式类名加载失败**：确认类是 `public`、有无参构造函数，并且实现了对应接口；这里需要填写完整类名，不填写简单类名。
- **`strategy` 不支持**：SPI 模式下使用实现类的 `name()`，并确保配置值大小写与名称一致（匹配本身不区分大小写）；也可以直接填写包含 `.` 的全限定类名。
- **`NoSuchMethod` 或 `ClassCastException`**：插件编译时使用的 `rover-common` 与 Gateway 版本不一致，或把 `rover-common` 重复打进了插件 JAR。
- **插件是否会拖慢 Gateway**：简单判断请求头、写请求属性、内存计数或选择上游这类插件通常开销很小；真正的风险来自插件代码在请求链路里做阻塞 I/O、无超时远程调用、无限重试或大对象日志。如果确实要访问外部系统，请设置超时、限流和故障降级。

## 8. 安全与兼容性边界

插件拥有 Gateway 进程权限，加载前建议把 JAR 当作受信任代码审查。当前没有独立沙箱、签名校验或租户隔离。日志、属性或异常中建议避免写入 token、Cookie、Authorization 和完整请求体。

插件建议锁定与 Gateway 相同的 Rover-Suite 版本，并在升级时重新编译和验证。SPI 接口、配置键和 `ServiceInstance`/`RequestContext` 契约属于扩展边界。未文档化的内部类不保证兼容。发布插件时建议同时提供源码、版本号、依赖清单和兼容矩阵。
