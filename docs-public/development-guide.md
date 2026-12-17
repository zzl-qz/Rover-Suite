# Development Guide

[简体中文](./development-guide.zh-CN.md) · [Codebase Tour (zh-CN)](./CODEBASE_TOUR.zh-CN.md) · [Route Plugins (zh-CN)](./ROUTE_PLUGINS.zh-CN.md) · [Documentation index](./README.md)

This guide is for project maintainers and teams maintaining a private fork. Rover-Suite favors explicit extension points and a small deployment surface; choose the narrowest extension that solves the problem. The public repository welcomes Issues, discussions, and focused pull requests; large design changes should start with an Issue.

For an end-user, step-by-step plugin workflow, see [Plugin Development and Integration](./plugin-development.md); for a repository-wide code map and data-plane class index, see [Codebase Tour](./CODEBASE_TOUR.zh-CN.md).

## 1. Local development

Requirements:

- JDK 17+
- Maven 3.6+
- Optional language runtimes only when changing the corresponding components: Rust 1.70+ (`roverctl`, `ext-runners/rust-runner`), Python 3 (`clients/python`, `ext-runners/python-runner`), Node.js 18+ (`clients/node`, Admin frontend JS tests, `rover-gateway-test/stream-lab`), Go 1.21+ (`clients/go`), or PHP / CMake (`examples/http-registration`)

Run the Checkstyle gate and all Java tests:

```bash
# Code style & readability gate (0 violations; bound to the validate phase)
mvn -o checkstyle:check

# Full build and unit tests
mvn clean verify
```

Focused test commands:

```bash
mvn -pl rover-nameserver-core -am test
mvn -pl rover-nameserver-client -am test
mvn -pl rover-gateway-core -am test
```

Install snapshot artifacts for another local project:

```bash
mvn clean install -DskipTests
```

See [Quick Start](./quick-start.md) for the runnable end-to-end path.

## 2. Module map

The root [`pom.xml`](../pom.xml) declares **10 Maven submodules** (11 `pom.xml` files including the root parent), accompanied by 3 standalone polyglot directories (`roverctl/`, `ext-runners/`, `clients/`):

### 10 Maven submodules

| Module | Responsibility |
| :--- | :--- |
| [`rover-common`](../rover-common/) | Shared models, protocol primitives, SQLite/MySQL/PG/H2 datasource abstractions, JSON/config utilities, and public SPI contracts (`RoutePluginFactory`, `Filter`, `LoadBalancer`, `ServiceDiscovery`) |
| [`rover-nameserver-core`](../rover-nameserver-core/) | Registry, ownership, health expiry, push, TCP listeners, HTTP Client API (including `GET /v1/client/instances` with ETag 304 discovery), and management adapters |
| [`rover-nameserver-bootstrap`](../rover-nameserver-bootstrap/) | Nameserver YAML mapping and executable assembly |
| [`rover-nameserver-client`](../rover-nameserver-client/) | Java TCP client, reconnect/recovery, cache, query, subscription |
| [`rover-nameserver-starter`](../rover-nameserver-starter/) | Spring Boot auto-configuration and provider lifecycle |
| [`rover-gateway-core`](../rover-gateway-core/) | Netty server (native BoringSSL TLS/SNI/mTLS/h2/h2c), Radix multi-dimensional router, 18 pre-compiled route plugins, shared Lettuce Redis, multi-node Redis/PG config sync, K8s watch adapter, 4-stage filter chain, HTTP/HTTPS/WSS/HTTP2/gRPC proxy, active health check, W3C/OTLP, discovery, load balancing, and persistent route state store |
| [`rover-gateway-bootstrap`](../rover-gateway-bootstrap/) | Gateway YAML mapping and executable assembly |
| [`rover-gateway-adapter-nacos`](../rover-gateway-adapter-nacos/) | Optional Nacos service-discovery adapter |
| [`rover-admin`](../rover-admin/) | Optional lightweight UI/server (`target/app.jar`, **53 MB**, `-61.3%` slimmed; SQLite WAL by default, switchable to MySQL/PG/H2) calling management APIs over HTTP, plus DB-backed HA leader lease (`com.rover.admin.cluster.JdbcDistributedLeaseManager`, `/api/cluster/lease`); does not depend on either core module |
| [`rover-gateway-test/backend`](../rover-gateway-test/backend/) | Spring Boot Starter integration example and Gateway test backend |

### Polyglot & ops companion directories

| Directory | Responsibility |
| :--- | :--- |
| [`roverctl/`](../roverctl/) | Zero-dependency Rust single-binary ops & benchmark CLI (`diff` / `apply` / `doctor` / `bench`); see [ROVERCTL.zh-CN.md](./ROVERCTL.zh-CN.md) |
| [`ext-runners/`](../ext-runners/README.md) | Zero-dependency external plugin runners (RVRP v1 binary protocol: `rust-runner` and `python-runner`, UDS / TCP) |
| [`clients/`](../clients/README.md) | Zero-dependency polyglot Nameserver HTTP SDKs (Python / Node.js / Go) with register, heartbeat, unregister, and ETag 304 discovery |
| [`deploy/helm/`](../deploy/helm/README.md) | Production Kubernetes Helm v2 Chart with HPA, PDB, TLS/mTLS, ZGC, and K8s Watch RBAC |
| [`deploy/observability/`](../deploy/observability/README.md) | Grafana v10+ dashboard and Prometheus alert rules aligned with `/_manage/prometheus` |
| [`site/`](../site/index.html) | Static project landing page and interactive architecture showcase |

See [Architecture](./architecture.md) and [Codebase Tour](./CODEBASE_TOUR.zh-CN.md) for runtime flows, dependency direction, and key data-plane classes.

## 3. Choose an extension route

| Need | Preferred extension |
| :--- | :--- |
| Per-route auth, WAF, rate limit, caching, compression, gRPC transcode, CORS, rewrite, mock, fault injection, or traffic mirror | 18 built-in route plugins or custom [`RoutePluginFactory`](../rover-common/src/main/java/com/rover/common/spi/plugin/RoutePluginFactory.java) SPI (supports `pluginConfigs` templates & hot reload); see [ROUTE_PLUGINS.zh-CN.md](./ROUTE_PLUGINS.zh-CN.md) |
| Write per-route pre-request plugins in Rust / Python without Java | Built-in `ext-plugin-pre-req` + [`ext-runners/`](../ext-runners/README.md) (RVRP v1 external runner) |
| Non-Java service registration & discovery | Reuse [`clients/`](../clients/README.md) (zero-dependency Python / Node.js / Go SDKs), or implement the HTTP Client API from OpenAPI for other languages with no server change |
| Gateway-wide cross-cutting interception, global audit, or dynamic settings via `ConfigurablePlugin` | Global `Filter` plugin JAR |
| Add an upstream selection algorithm | `LoadBalancer` plugin JAR |
| Integrate another service registry | Source-level `ServiceDiscovery` adapter and Gateway wiring |
| Add another provider transport | Source adapter that calls `RegistrationService` |
| Change lease storage, revision, or ownership semantics | Core fork with concurrency and compatibility tests |
| Add a runtime-updatable setting | Runtime key + manager + applier + thread-safe runtime change |

`RoutePluginFactory`, `Filter`, and `LoadBalancer` all support `plugins/` ServiceLoader JARs; `ServiceDiscovery` exposes a source contract only and is not loaded from `plugins/`.

## 4. Route-level `RoutePluginFactory` and global `Filter` plugins

Prefer **route-level plugins** via [`RoutePluginFactory`](../rover-common/src/main/java/com/rover/common/spi/plugin/RoutePluginFactory.java) (stage 1.5 `RoutePluginFilter` in the 4-stage filter chain): validate and pre-compile configuration once inside `create(Map<String, Object> config)`, return an immutable [`RoutePlugin`](../rover-common/src/main/java/com/rover/common/spi/plugin/RoutePlugin.java) for the hot path, and register via `META-INF/services/com.rover.common.spi.plugin.RoutePluginFactory` (or programmatically via `RoutePluginFactory.of(...)` / `stateless(...)` in embedded mode). See [ROUTE_PLUGINS.zh-CN.md](./ROUTE_PLUGINS.zh-CN.md) and [Plugin Development](./plugin-development.md).

When you need a global filter across every request, implement [`Filter`](../rover-common/src/main/java/com/rover/common/spi/filter/Filter.java):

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

Add this service descriptor to the plugin JAR:

```text
META-INF/services/com.rover.common.spi.filter.Filter
```

Its content is the implementation class name:

```text
example.rover.TenantContextFilter
```

Put the JAR in the configured `filters.pluginDir` (default `plugins`) or list a public no-argument class in
`filters.classes`. Lower `getOrder()` values run earlier. Return the `CompletableFuture`; do not block a Netty
thread. Keep plugin instances thread-safe and preferably stateless.

[`RequestContext`](../rover-common/src/main/java/com/rover/common/spi/filter/RequestContext.java) directly provides request/response operations—shared attributes, request method/path/URI/IP/query/header accessors, outbound header & URI mutation, response header rewrite registration (`addResponseHeaderOp`), and **direct short-circuit responses** via `context.reject(status, body)` (plain text) or `context.writeResponse(status, contentType, headers, body)` (custom status, content type, and headers). You do **not** need to cast to internal `GatewayRequestContext`; depend only on `rover-common` with `provided` scope matching the host version.

There is no plugin-directory watcher. External JARs are scanned at startup or when the filter chain is assembled/reassembled, so restarting Gateway is the predictable deployment path after replacing a JAR (while route-level plugin attachment and config changes hot-reload atomically via `/_manage/routes/plugins`). Relevant loaders:
[`RoutePluginRegistry`](../rover-gateway-core/src/main/java/com/rover/gateway/core/plugin/RoutePluginRegistry.java) and
[`GatewayFilterAssembler`](../rover-gateway-core/src/main/java/com/rover/gateway/core/filter/GatewayFilterAssembler.java).

## 5. LoadBalancer plugin

Implement [`LoadBalancer`](../rover-common/src/main/java/com/rover/common/spi/loadbalance/LoadBalancer.java):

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

Register it in:

```text
META-INF/services/com.rover.common.spi.loadbalance.LoadBalancer
```

Set:

```yaml
rover:
  gateway:
    filters:
      pluginDir: plugins
    loadbalance:
      strategy: first_available
```

The strategy may also be a fully qualified implementation class. `choose` is called concurrently: do not mutate
the candidate list and make internal state thread-safe. Implement `onStart`/`onComplete` only when the algorithm
tracks active requests. There is no close callback for plugin instances.

Plugin JARs are scanned when a strategy is created/switched, not continuously watched. See
[`LoadBalancerFactory`](../rover-gateway-core/src/main/java/com/rover/gateway/core/loadbalance/LoadBalancerFactory.java).

## 6. Registration extensions

### Add a language reference

Use the [OpenAPI v1 contract](../rover-nameserver-core/src/main/resources/openapi/rover-registration-v1.yaml)
and preserve the lifecycle documented in [Service Registration](./service-registration.md#33-lifecycle-behavior).
A new reference should include:

- A single small implementation with minimal ecosystem dependencies.
- Register-after-ready and close-before-exit integration examples.
- Fixed-delay retry/heartbeat, a bounded request timeout, and one in-flight request.
- Exact handling for `INSTANCE_NOT_FOUND`, `STALE_SESSION`, authentication, and transient errors.
- Local fake-server tests for state transitions, retry timing, request serialization, and shutdown.
- Multi-worker/runtime limitations in its README.

Do not add a new Nameserver endpoint for each language.

### Add a provider transport

Both current transports converge on
[`RegistrationService`](../rover-nameserver-core/src/main/java/com/rover/nameserver/core/registration/RegistrationService.java):

```mermaid
flowchart TB
    subgraph Adapter["Transport adapters"]
        direction LR
        TCP["TCP listeners"]
        HTTP["NameserverClientApi"]
    end

    RS["RegistrationService"]

    subgraph Core["Shared orchestration"]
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

A new adapter should only handle wire decoding, authentication, DTO validation, owner construction, and status
mapping. It must call `RegistrationService`; writing directly to
[`ServiceRegistry`](../rover-nameserver-core/src/main/java/com/rover/nameserver/core/registry/ServiceRegistry.java)
would bypass the shared push/metrics orchestration and make it easy for an adapter to apply registry results
incorrectly. Atomic idempotency, revision, and ownership checks themselves live in the registry implementation.

Use [`RegistrationOwner`](../rover-nameserver-core/src/main/java/com/rover/nameserver/core/registration/RegistrationOwner.java)
for transport/session ownership and map
[`RegistrationResult`](../rover-nameserver-core/src/main/java/com/rover/nameserver/core/registration/RegistrationResult.java)
without weakening conditional heartbeat/deregistration. The HTTP route separation between `/v1/client/**` and
`/_manage/**` is implemented in
[`NameserverHttpApiHandler`](../rover-nameserver-core/src/main/java/com/rover/nameserver/core/manage/NameserverHttpApiHandler.java).

Preserve these invariants:

- Registry updates and owner checks are atomic.
- Same-owner unchanged registration is idempotent and does not emit a duplicate snapshot.
- Consumer-visible changes increment the service revision and publish once.
- Old owners, disconnect callbacks, and stale expiry scans cannot delete a newer owner.
- Online instances remain in-memory soft state unless an explicit architecture change is accepted.

These are target invariants for an extension; they do not imply that every discovery edge case is already closed.
See the [User Guide](./user-guide.md#9-current-runtime-boundaries) for the current last-instance empty-snapshot and
multi-`group` push boundaries. Changes to registry snapshots, push, or the Gateway cache must cover all of these:

- An exact-group subscription receives only that group's instances, while a wildcard subscription receives the full service snapshot.
- Within one epoch, a legitimate higher-revision empty snapshot can remove the final instance and cannot be rolled back by an older empty snapshot.
- Query/reconciliation restores current Nameserver state after a push is lost or rejected, or an initial subscription fails.

## 7. ServiceDiscovery adapter

[`ServiceDiscovery`](../rover-common/src/main/java/com/rover/common/spi/discovery/ServiceDiscovery.java) defines
`start`, `getInstances`, `ensureWatch`, and `close`. Keep remote watches/reconciliation in the background and make
`getInstances` a fast local-cache read because it participates in the request path.

This interface is not a `plugins/` drop-in. `static` uses a no-op client; every other type is resolved by
[`ServiceDiscoveryLoader`](../rover-gateway-core/src/main/java/com/rover/gateway/core/discovery/ServiceDiscoveryLoader.java)
through ServiceLoader. The Nameserver factory lives in core; Nacos ships in the optional adapter.
Do not add Redis discovery: Redis has no official naming protocol, so register/pull/evict would be homegrown.
Add a new type only when a real registry already has a discovery protocol:

1. Add a [`DiscoveryType`](../rover-gateway-core/src/main/java/com/rover/gateway/core/discovery/DiscoveryType.java) value and map its config.
2. Implement `ServiceDiscoveryFactory` and register it in `META-INF/services`.
3. Cover lifecycle, cache, reconnect/watch, and reconciliation.
4. Update user and deployment docs.

`NACOS` is provided by the optional `rover-gateway-adapter-nacos` module. Build the Gateway with `-Pnacos` or add
the adapter dependency yourself. It provides service discovery only; Nacos Config and service registration are out
of scope.

## 8. Runtime configuration extension

Startup configuration follows `./config/*.yml > classpath YAML > code defaults`. Runtime overlays support only
registered hot keys. Current hot-update areas are intentionally bounded (see [`GatewayRuntimeConfigManager`](../rover-gateway-core/src/main/java/com/rover/gateway/core/config/GatewayRuntimeConfigManager.java)):

- Gateway: proxy request timeout (`gateway.request.timeoutMillis`), metrics (`metrics.*`), filter enablement (`filter.enabled`), global local rate limiting (`rateLimit.*`), process-local circuit breaker (`circuitBreaker.*`), connect-fail retry (`retry.enabled`), request tracing (`trace.*`), and `ConfigurablePlugin` settings (`gateway.plugin.<namespace>.<key>`).
- Nameserver: health scan interval, heartbeat timeout, instance expiry, and push enablement.

`gateway.loadbalance.strategy` is a startup/plugin-mounting setting and is **not** hot-updatable (attempting to update it at runtime throws `UnsupportedOperationException`); change it in `rover-gateway.yml` and restart Gateway. Ports, bind hosts, TLS certificates and outbound/transport selection (`proxy.outbound` / `server.ioTransport`), active health checks, storage backends (`storage.*`), tokens, discovery type, plugin paths/classes, Client API enablement, and global CORS also require a restart. Route tables, per-route plugins, and `pluginConfigs` templates hot-reload atomically via `/_manage/routes`, `/_manage/routes/plugins`, and `/_manage/plugin-configs` (route overlays replace the full YAML route list).

To add a hot key:

1. Add the key to the component's `*RuntimeConfigKeys`.
2. Register validation/normalization in its `*RuntimeConfigManager`.
3. Handle it in the `*RuntimeConfigApplier`.
4. Apply it safely to live runtime state without leaking threads or breaking in-flight requests.
5. Seed the initial YAML value at server startup and add update/rollback/restart tests.

Shared machinery starts at
[`AbstractRuntimeConfigManager`](../rover-common/src/main/java/com/rover/common/config/AbstractRuntimeConfigManager.java).

## 9. Compatibility boundaries

The project is currently `1.0.0-SNAPSHOT`; do not assume stable binary compatibility yet.

- Treat `/v1` OpenAPI, documented configuration keys, and `rover-common` SPI as the primary public contracts.
- `rover-*-core` registration/runtime/Netty classes are internal source-extension surfaces and may require a
  recompile and migration across versions.
- Use matching versions of the Java TCP client/Starter and Nameserver.
- Never reuse removed protocol field IDs or silently change status-machine meanings.
- Update both language variants of public docs whenever user-visible behavior changes.

## 10. Validation and change checklist

Java Checkstyle gate and core tests:

```bash
# 0-violation Checkstyle gate (bound to the validate phase)
mvn -o checkstyle:check

# Full build and unit tests
mvn clean verify
```

Admin frontend JS unit tests (Node 18+):

```bash
node --test rover-admin/src/test/js/*.test.cjs
```

Polyglot CLI, external runners, and client SDK tests:

```bash
# Rust: roverctl and rust-runner (offline, zero external crates)
(cd roverctl && cargo test --offline)
(cd ext-runners/rust-runner && cargo test --offline)

# Python: clients SDK and python-runner
python3 -m unittest clients/python/test_rover_nameserver.py
python3 -m unittest ext-runners/python-runner/test_runner.py

# Node.js: clients SDK
node --test clients/node/rover-nameserver.test.mjs

# Go: clients SDK
(cd clients/go && go test ./...)
```

Legacy HTTP Registrar example checks (`examples/http-registration/`):

```bash
node --test examples/http-registration/node/rover_registrar.test.js
python3 -m unittest discover -s examples/http-registration/python -p 'test_*.py'
(cd examples/http-registration/go && go test ./...)
php -l examples/http-registration/php/RoverHttpRegistrar.php
php -l examples/http-registration/php/example.php
cmake -S examples/http-registration/cpp -B build/rover-http
cmake --build build/rover-http
```

Optional local Compose discovery check:

```bash
./deploy/scripts/demo-fault.sh
```

Historical Compose sample (2026-08-26): 20 hellos split 10 / 10; `docker stop` / `kill` of one instance both avoided it
immediately; `docker pause` avoided it after about 35 seconds; after Nameserver was stopped, forwarding
continued within about 2 seconds; after the last instance stopped, requests were 502 immediately and 503 after
about 17 seconds. This is not a fixed delay in the current version: a newer empty revision now clears cached instances.
`docker kill` is disconnect cleanup, not the heartbeat-timeout path.
See [`deploy/docker/README.md`](../deploy/docker/README.md).

Before merging into a maintained branch:

- Run the focused tests for changed modules and `mvn test` or `mvn clean verify` for cross-module changes.
- Add concurrency/error/reload tests for new core or plugin behavior.
- Keep secrets, local `config/` files, generated binaries, and IDE files out of the commit.
- Preserve unrelated user changes in a dirty worktree.
- Update OpenAPI, examples, both root READMEs, and public guides when their contract changes.
- Record behavior changes, compatibility impact, verification commands, and known runtime limitations.

Public feedback can be submitted via Issues, discussions, or focused pull requests. Private-fork changes should also remain focused so a small team can review, revert, and maintain them.
