# Plugin Development and Integration

[简体中文](./plugin-development.zh-CN.md) · [Route-Level Plugins Guide (zh-CN)](./ROUTE_PLUGINS.zh-CN.md) · [External Runners](../ext-runners/README.md) · [Documentation Index](./README.md)

Rover Gateway provides **3 in-process pluggable Java extension points** plus **1 cross-language external plugin runner**:

1. **Route-level plugins (preferred: `RoutePluginFactory` SPI)**: declarative, per-route plugins with **18 built-in pre-compiled plugins** (`access-log`, `mock-response`, `proxy-cache`, `ip-restriction`, `request-validation`, `waf`, `cors`, `circuit-breaker`, `fault-injection`, `key-auth`, `jwt-auth`, `ext-plugin-pre-req`, `rate-limit`, `grpc-transcode`, `header-rewrite`, `response-rewrite`, `response-compress`, `traffic-mirror`), reusable `pluginConfigs` templates, Admin UI orchestration, and atomic hot updates/rollbacks via `/_manage/routes/plugins`. Custom route plugins can also be mounted as `plugins/` SPI JARs or registered programmatically in Java. See [Route-Level Plugins Guide](./ROUTE_PLUGINS.zh-CN.md).
2. **Global `Filter` plugins (`Filter` SPI)**: run in the global 4-stage filter chain for cross-route interception or dynamic settings via `ConfigurablePlugin`.
3. **Load-balancing strategy plugins (`LoadBalancer` SPI)**: act as the upstream selection slot inside `UpstreamSelector` shared by `UpstreamSelectFilter` and `ProxyForwardFilter`.
4. **Cross-language external plugin runners (`ext-plugin-pre-req`, RVRP v1)**: write pre-request route plugins in **Rust** or **Python** (over UDS or TCP) with zero Java code. See [`ext-runners/README.md`](../ext-runners/README.md).

In-process Java plugins participate directly in the Gateway request path—they are not standalone services and not Admin plugins, and must match the Rover-Suite version. This guide covers creating a JAR, declaring SPI metadata, placing it in Gateway, configuring it, and verifying it; validate with the same JDK (17+) and Rover-Suite version as your target deployment before publishing.

## Extension points and loading paths at a glance

There are **3 directly mountable Java extension points** under Gateway's `plugins` directory (`rover.gateway.filters.pluginDir`), complemented by cross-language external runners:

| Extension point / mode | Scope & hot-reload behavior | SPI auto-discovery | Explicit config / alternative registration |
| --- | --- | --- | --- |
| **Route-level `RoutePluginFactory` (preferred)** | Per-route execution, reusable `pluginConfigs` templates, atomic hot reload & rollback via `/_manage/routes/plugins` | `META-INF/services/com.rover.common.spi.plugin.RoutePluginFactory`, referenced by `name()` in route YAML or management APIs | Embedded Java via `GatewayHttpServer.builder().registerPlugin(...)` or `RoutePluginFactory.of` / `stateless` |
| **Global `Filter` plugin** | Global 4-stage filter chain (all requests) | `META-INF/services/com.rover.common.spi.filter.Filter`, ordered by `getOrder()` | Put the Filter FQCN in `rover.gateway.filters.classes` |
| **Load-balancing strategy `LoadBalancer`** | `UpstreamSelector` selection slot | `META-INF/services/com.rover.common.spi.loadbalance.LoadBalancer`, selected by `name()` | Put the implementation FQCN in `rover.gateway.loadbalance.strategy` |
| **External plugin runner (`ext-plugin-pre-req`)** | Out-of-process (Rust / Python / etc.) invoked per route via RVRP v1 (UDS / TCP) | No Java JAR required; driven by built-in `ext-plugin-pre-req` route plugin | Configure `socket` (`unix://...` or `tcp://...`) and `conf` under route `plugins.ext-plugin-pre-req`; see [`ext-runners/README.md`](../ext-runners/README.md) |

All three Java extension points share the same `pluginDir` scanning mechanism (`PluginSpiLoader`). Gateway assembles a clear **4-stage filter chain** (see `GatewayFilterAssembler`):

```text
AccessLogFilter (MIN+100) → MetricsFilter (MIN+200)
  → 1.   RouteMatchFilter (MIN+250)       Match RouteConfig up front
  → 1.5  RoutePluginFilter (MIN+275)      Run pre-compiled per-route RoutePlugin[] (18 built-ins, custom SPI, ext-plugin-pre-req)
  → 2.   RateLimitFilter / External Filters (MIN+300~)  Global governance & user Filter plugins (skipped when route rate-limit is active)
  → 3.   UpstreamSelectFilter (MAX-100)   Canary version + discovery + isolation/circuit breaker + LoadBalancer selection
  → 4.   ProxyForwardFilter (MAX)         Streaming proxy + connect-fail retry + response header rewrite
```

A `LoadBalancer` is not inserted as a separate `Filter` node; it is the strategy slot inside `UpstreamSelector` shared by stages 3 and 4. `ServiceDiscovery`, registration transport adapters, and the Nacos adapter are source-level extensions today and are not mounted from `plugins`; the EventBus `ServiceLoader` is also a separate classpath mechanism, not a `plugins`-directory plugin.

### Choosing between Route-Level Plugins, External Runners, and Global Filters

- **Per-route business governance (auth, WAF, local/Redis rate limiting, proxy cache, response compression, request validation, circuit breaking, gRPC transcoding, async access log, IP restriction, CORS, header/URI/response rewrite, mock, fault injection, traffic mirror)**: prefer the **18 built-in route plugins** or write a custom `RoutePluginFactory` SPI. It executes only on routes that attach it, supports `pluginConfigs` templates, `_priority` overrides, `_disabled` kill switches, and atomic hot reload via `/_manage/routes/plugins`.
- **Polyglot teams (Rust / Python / Go / C++)**: use `ext-plugin-pre-req` with [`ext-runners/`](../ext-runners/README.md) (RVRP v1 binary protocol) to author pre-request route plugins without Java, including optional `allowDegradation: true` fail-open protection.
- **Gateway-wide cross-cutting behavior (global request context, custom audit, or dynamic settings via `ConfigurablePlugin`)**: implement the global `Filter` SPI.

### Choosing a global Filter mounting method

| Method | Operator experience | Best fit |
| --- | --- | --- |
| **SPI auto-discovery** | Declare implementations in the JAR's SPI file. Gateway loads every declared Filter, with no per-class YAML entry. | A drop-in capability whose declared Filters should all run in the environment. |
| **Explicit FQCN** | No SPI file is required. Put the JAR in `pluginDir` and list the exact class in `filters.classes`. | A JAR with optional Filters, or an environment where operations must decide exactly which classes run. |

SPI is simpler, but every registered Filter is enabled. Explicit loading is more flexible, but adding, removing, or
renaming a Filter also requires a configuration change and a Gateway restart.

## 1. Choose an extension point

| Extension point | Use | Integration |
| --- | --- | --- |
| `com.rover.common.spi.plugin.RoutePluginFactory` (preferred) | Pre-compiled per-route governance plugins with template reuse and hot reload/rollback | Auto-discovered through SPI (`plugins/` JAR), or `registerPlugin(...)` in embedded Gateway |
| `com.rover.common.spi.filter.Filter` | Global auth, traffic labels, audit, custom distributed rate limiting, and request policy | Auto-discovered through SPI, or listed by FQCN in `filters.classes` |
| `com.rover.common.spi.loadbalance.LoadBalancer` | Upstream selection strategy inside `UpstreamSelector` | Select by SPI `name()`, or configure the implementation FQCN |
| `ext-plugin-pre-req` (RVRP v1 external runner) | Write per-route pre-request plugins in Rust / Python without Java | Run a runner from `ext-runners/` and configure `socket` + `conf` under route `plugins.ext-plugin-pre-req` |

Both `RoutePlugin` and `Filter` must call `chain.doFilter(context)` to continue. Use `context.requestHeader(name)` to read headers, `setRequestHeader` / `addRequestHeader` / `removeRequestHeader` / `setRequestUri` to mutate outbound request metadata, `addResponseHeaderOp(...)` to modify response headers, and `context.reject(status, body)` or `context.writeResponse(status, contentType, headers, body)` to short-circuit a request and return `CompletableFuture.completedFuture(null)`. Lower `Filter.getOrder()` values run earlier, while route plugins run in ascending `defaultPriority()` (or per-route `_priority`) order. Gateway's built-in global local limiter is controlled by `rover.gateway.rateLimit` (and is automatically bypassed on routes that enable the route-level `rate-limit` plugin). The process-local circuit breaker (`rover.gateway.circuitBreaker`) and connect-fail retry (`rover.gateway.retry.enabled`) are wired into `UpstreamSelectFilter` / `ProxyForwardFilter`, not separate Filters.

## 2. Create a minimal Maven plugin project

The plugin only needs a compile-time dependency on `rover-common`. Gateway provides it at runtime, so do not package `rover-common` or the whole Gateway into the plugin JAR, and do not use a shade plugin to duplicate Rover classes.

```xml
<dependency>
  <groupId>com.rover</groupId>
  <artifactId>rover-common</artifactId>
  <version>1.0.0-SNAPSHOT</version>
  <scope>provided</scope>
</dependency>
```

If this snapshot is not available from a Maven repository, run `mvn -DskipTests install` in the Rover-Suite root first, or publish `rover-common` to an internal repository. Compile for a JDK supported by Gateway (JDK 17+ for the current project).

## 3. Implement the plugin

### Route-level `RoutePluginFactory` example (preferred)

`RoutePluginFactory` pre-compiles per-route configuration into an immutable `RoutePlugin` instance at startup or route hot reload so the hot path performs zero config parsing. For the 18 built-in plugins, reusable `pluginConfigs` templates, and hot-reload API examples, see [Route-Level Plugins Guide](./ROUTE_PLUGINS.zh-CN.md).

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

### Cross-language external plugin runner (`ext-plugin-pre-req`, RVRP v1)

To write pre-request route plugins in **Rust** or **Python** with zero Java code, run a runner from [`ext-runners/`](../ext-runners/README.md) (UDS or TCP) and attach the built-in `ext-plugin-pre-req` plugin on a route:

```yaml
plugins:
  ext-plugin-pre-req:
    socket: unix:///tmp/rover-rust.sock   # or tcp://127.0.0.1:19900
    timeoutMillis: 300
    poolSize: 8
    allowDegradation: false
    conf:
      - name: rust-guard
        value:
          header: X-Api-Token
          token: secret-token
```

### Global Filter example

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

### LoadBalancer example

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

Implementations must be public, instantiable, and have a no-argument constructor. A LoadBalancer receives candidates that the caller has already filtered for health. Return `null` when there are no candidates; do not query Nameserver from the plugin.

### Optional: expose plugin settings in Admin

Implementing `ConfigurablePlugin` is optional for either a `Filter` or a
`LoadBalancer`. Gateway turns each declared property into
`gateway.plugin.<namespace>.<key>`, shows it in Admin under **Plugin
configuration**, validates it, applies it immediately, and persists it in the
Gateway runtime overlay.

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
                new PluginConfigProperty("enabled", "true", "Whether to add the tag",
                        List.of("true", "false"), false),
                new PluginConfigProperty("tag", "request-tag", "Attribute value to add"));
    }

    @Override
    public void validateConfig(String key, String value) {
        if ("enabled".equals(key) && !"true".equalsIgnoreCase(value)
                && !"false".equalsIgnoreCase(value)) {
            throw new IllegalArgumentException("enabled must be true or false");
        }
        if ("tag".equals(key) && (value == null || value.isBlank())) {
            throw new IllegalArgumentException("tag must not be blank");
        }
    }

    @Override
    public void applyConfig(String key, String value) {
        switch (key) {
            case "enabled" -> enabled = Boolean.parseBoolean(value);
            case "tag" -> tag = value;
            default -> throw new IllegalArgumentException("unknown plugin setting: " + key);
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

The screenshot below shows the same minimal shape in a real plugin project. The
`System.out.println` is only useful for a first integration check; production
plugins should use the application's standard logger and avoid high-volume
per-request logging.

![Minimal Filter plugin example](./images/plugin/filter-plugin-filter-code.png)

Keep runtime fields initialized to the same defaults declared in
`configProperties()`. `configNamespace()` and property keys may contain only
letters, digits, `.`, `_`, and `-`; the full key must be unique across active
plugins. The callback runs on Gateway's management request, so it must only
replace local state; never do blocking I/O, remote calls, or irreversible work.
Only loaded plugins are shown. Adding, replacing, or removing a plugin JAR
still requires a Gateway restart.

## 4. Declare SPI metadata

Create one or more of these files in the plugin project as needed:

```text
src/main/resources/META-INF/services/com.rover.common.spi.plugin.RoutePluginFactory
src/main/resources/META-INF/services/com.rover.common.spi.filter.Filter
src/main/resources/META-INF/services/com.rover.common.spi.loadbalance.LoadBalancer
```

Each file contains one implementation FQCN per line, without `.class` or a JAR path:

```text
com.example.rover.TenantGuardPluginFactory
```

```text
com.example.rover.RequestTagFilter
```

```text
com.example.rover.FirstHealthyLoadBalancer
```

File names, packages, and case must match exactly. Once a `RoutePluginFactory` is discovered, reference it by `name()` in `routes[].plugins`, `pluginConfigs`, or `/_manage/routes/plugins`, and inspect registered plugins via `GET /_manage/plugins`. SPI is optional for global filters (list the FQCN in `filters.classes`) and for LoadBalancers (set `gateway.loadbalance.strategy` to the SPI `name()` or an implementation FQCN).

For explicit Filter loading, do not include the Filter SPI file and configure the FQCN instead:

```yaml
rover:
  gateway:
    filters:
      enabled: true
      pluginDir: plugins
      classes:
        - org.example.rover.DemoBlockFilter
```

Gateway still scans JARs in `plugins/`; it uses the configured class name to instantiate the Filter instead of reading
an SPI descriptor.

## 5. Package and install it in Gateway

```bash
mvn -DskipTests package
mkdir -p <gateway-working-dir>/plugins
cp target/my-rover-plugin-1.0.0.jar <gateway-working-dir>/plugins/
```

In IntelliJ, run the Maven `package` lifecycle goal. The generated JAR is in
the plugin project's `target/` directory. Copy that JAR into Gateway's
`pluginDir`; the default `plugins` means `plugins/` below the **Gateway process
working directory**, not a Java source package or an Admin directory.

![Declare SPI metadata and package a Filter plugin](./images/plugin/filter-plugin-package-spi.png)

The default plugin directory is `plugins` under the Gateway process working directory. Use an absolute or custom relative path if needed:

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

`pluginDir` is a filesystem directory, not a classpath directory. Relative paths are resolved from the Gateway process working directory. Every `*.jar` in the directory is scanned; use unique filenames and remove old versions to avoid duplicate classes.

## 6. Verify the integration

1. Start Gateway and check for `Loaded ... route plugin jar(s)`, `Discovered route plugin: name=...`, `Loaded ... plugin jar(s)`, `Discovered plugin filter via SPI`, or `Gateway filter chain ready` in the logs. For route-level plugins, call `GET /_manage/plugins` to confirm the registered metadata and `source` (`BUILTIN` / `SPI`).
2. Configure `gateway.loadbalance.strategy` in `rover-gateway.yml` with a built-in strategy, a LoadBalancer SPI `name()`, or an implementation FQCN. This is a startup/plugin-mounting setting and is not edited from Admin; the Admin dashboard only shows the running state. Multiple strategies may coexist, but only one global strategy is active at a time; duplicate SPI names, including a built-in name, fail Gateway startup. A plugin implementing `ConfigurablePlugin` appears with the Gateway settings.
3. Send a request through a matching route and confirm the filter in tracing or application logs; for a LoadBalancer, observe that requests follow the custom selection policy.
4. Restart Gateway after changing a plugin JAR, SPI file, or class path. Whether a configuration-only change is hot-applied depends on that configuration item; do not rely on hot reload for adding or replacing JARs.

### Verified Filter SPI walkthrough

The local `demo-block` walkthrough verifies both required stages: Gateway finds
one JAR in `E:\\roverSuite\\plugins`, discovers
`org.example.rover.DemoBlockFilter` from SPI, and assembles it into the filter
chain at order `100`; a subsequent real request prints `执行自定义 Filter`, proving
that the plugin executed rather than merely being scanned.

![Gateway discovers and assembles demo-block](./images/plugin/filter-plugin-gateway-loaded.png)

![A request executes the custom Filter](./images/plugin/filter-plugin-request-executed.png)

For this header-blocking example, test the rejection branch with:

```powershell
curl.exe -i -H "X-Demo-Plugin: block" http://127.0.0.1:80/any-matched-route
```

It should return `418` and `blocked by demo plugin`. Without that header, the
plugin calls `chain.doFilter(context)` and the request continues to routing and proxying.

### Verified explicit-class example (without SPI)

After removing the SPI file, run Maven `clean` before `package` so stale resources under `target/` are not packaged.
Place the resulting JAR back in `plugins/`, set `filters.classes` to
`org.example.rover.DemoBlockFilter`, and restart Gateway. The screenshot shows
both the configured FQCN and the `执行自定义 Filter` log from a real request.

![Explicit class loading without SPI](./images/plugin/filter-plugin-class-config-executed.png)

### Verified custom rate-limit Filter example

Rover's built-in limiter is `RateLimitFilter` with the built-in
`token_bucket` and `sliding_window` algorithms. For IP, user, tenant, canary,
or Redis-backed distributed limiting, do not extend the internal `RateLimiter`;
write a normal `Filter` plugin instead.

The local `DemoRateLimitFilter` walkthrough uses explicit class loading:

```yaml
rover:
  gateway:
    filters:
      enabled: true
      pluginDir: plugins
      classes:
        - org.example.rover.DemoRateLimitFilter
```

Gateway logs show `demo-rate-limit` assembled into the filter chain, and burst
requests to the same path return `429`. This proves that custom rate limiting
uses the same extension path as any other user Filter.

![Custom rate-limit Filter assembled](./images/plugin/filter-plugin-rate-limit-loaded.png)

![Custom rate-limit Filter returns 429](./images/plugin/filter-plugin-rate-limit-rejected.png)

### Verified LoadBalancer FQCN example

A LoadBalancer can also skip SPI and use an implementation FQCN directly in
`gateway.loadbalance.strategy`. The verified example below uses
`org.example.rover.DemoHighestPortLoadBalancer`: Gateway loads the JAR from
`plugins/`, instantiates the custom LoadBalancer by class name, and real
requests follow that strategy.

![LoadBalancer loaded by FQCN and used by requests](./images/plugin/loadbalancer-class-config-executed.png)

`gateway.loadbalance.strategy` is a startup/plugin-mounting setting and is not
edited from Admin. To switch a custom LoadBalancer, update `rover-gateway.yml`
and restart Gateway. This avoids Admin overwriting a YAML-defined custom
strategy with a built-in value.

For a configurable `request-tag` plugin, changing a value directly through the
Gateway management API is equivalent to saving it in Admin:

```bash
curl -X POST http://127.0.0.1:8080/_manage/configs \
  -H 'Content-Type: application/json' \
  -d '{"key":"gateway.plugin.request-tag.enabled","value":"false"}'
```

The next request uses the new value. `GET /_manage/configs` lists the exact
keys that the currently loaded plugins declared.

## 7. Troubleshooting

- **Plugin is not discovered:** check that the directory exists, the file ends in `.jar`, the path is resolved from Gateway's working directory, and the JAR contains the expected `META-INF/services/...` file.
- **Invalid SPI file:** the file name must be the interface FQCN and each line must be an implementation FQCN; do not add Markdown, commas, or suffixes.
- **Explicit class cannot be loaded:** the class must be public, have a no-argument constructor, implement the expected interface, and be configured with its FQCN.
- **Unsupported `strategy`:** with SPI, use the implementation's `name()` and make the configured value match it (matching is case-insensitive); an FQCN containing `.` is also accepted.
- **`NoSuchMethod` or `ClassCastException`:** the plugin was compiled against a different `rover-common` version, or bundled a duplicate copy of `rover-common`.
- **Will plugins slow down Gateway?** Lightweight plugins such as header checks, request tagging, in-memory counters, or upstream selection usually add very small overhead. The real risk is plugin code doing blocking I/O, remote calls without timeouts, unbounded retries, or large-body logging in the request path. If a plugin must call an external system, set timeouts, limits, and fallbacks.

## 8. Security and compatibility boundaries

A plugin has Gateway process privileges. Review JARs as trusted code; there is currently no sandbox, signature verification, or tenant isolation. Never put tokens, cookies, Authorization headers, or complete request bodies in logs, attributes, or exceptions.

Pin the plugin to the same Rover-Suite version as Gateway and rebuild and verify it during upgrades. SPI interfaces, documented configuration keys, and the `ServiceInstance`/`RequestContext` contracts are extension boundaries; undocumented internal classes are not compatibility promises. Publish source, version, dependency inventory, and a compatibility matrix with the plugin.
