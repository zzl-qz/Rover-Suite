# Compatibility, Upgrades and Extensions

[简体中文](./compatibility-and-extensions.zh-CN.md) · [Documentation index](./README.md)

## Version policy

- Use SemVer: breaking protocol/API changes require a major version; compatible features use a minor version; fixes use a patch version.
- `SNAPSHOT` builds are development artifacts without upgrade guarantees.
- Tag every release and publish JARs, checksums, dependency trees and migration notes.
- Back up configuration files, route/runtime overlays, and persistent databases (Admin default SQLite `./rover-logs/rover.db`, Gateway default SQLite `config/routes.overlay.json.state.db`, or external MySQL / PostgreSQL / H2 databases) before upgrading, and verify management APIs, protocol tokens, and TLS certificate paths afterwards.

## Compatibility boundaries

- **Protocol & service discovery surface**: Nameserver TCP registration/subscription and the HTTP Client API (`/v1/client/instances/{register,heartbeat,unregister}` plus `GET /v1/client/instances` with `ETag`/`If-None-Match` 304 caching) are the primary cross-version contracts, accompanied by zero-dependency SDKs in [`clients/`](../clients/README.md) (Python / Node.js / Go).
- **Data-plane protocol surface**: Gateway natively supports inbound TLS/SNI/ALPN (`h2` / `http/1.1`) and cleartext `h2c` detection, while the default `outbound=netty` client natively supports `http://`, `https://`, `ws://`, `wss://`, HTTP/2 (`h2://` / `h2c://`), and gRPC (`grpc://` / `grpcs://`, including bidirectional streaming and trailers). `rover.gateway.proxy.outbound` (default `netty`; `jdk` is a legacy rollback path) and `rover.gateway.server.ioTransport` are selected at startup—hot reload does not switch them. Restart Gateway after changing them and confirm `outbound=` / `ioTransport=` in the startup log.
- **Persistent storage surface**: Both Admin (`rover.admin.storage.type`) and Gateway (`rover.gateway.storage.type`) default to zero-config embedded SQLite and support switching to `mysql`, `postgresql` (alias `pg`), or legacy `h2`. Migrating between storage engines requires export/import during a maintenance window.
- **Control plane & CLI**: Admin API (`/api/**`) and the `roverctl` Rust CLI ([`roverctl/`](../roverctl/), see [ROVERCTL.zh-CN.md](./ROVERCTL.zh-CN.md)) are same-release control-plane tools; clients should not depend on undocumented fields.
- **Configuration evolution**: Adding configuration keys is normally backward-compatible; removing keys, changing types, or changing defaults is recorded in `CHANGELOG.md`.

## Plugins and polyglot extensions

Gateway provides **3 in-process Java SPI extension points** (sharing `rover.gateway.filters.pluginDir`) plus **1 cross-language external plugin runner**:

1. **Route-level plugins (preferred: `RoutePluginFactory` SPI)**: ships with **18 built-in pre-compiled plugins** (`access-log`, `mock-response`, `proxy-cache`, `ip-restriction`, `request-validation`, `waf`, `cors`, `circuit-breaker`, `fault-injection`, `key-auth`, `jwt-auth`, `ext-plugin-pre-req`, `rate-limit`, `grpc-transcode`, `header-rewrite`, `response-rewrite`, `response-compress`, `traffic-mirror`), reusable `pluginConfigs` templates, and atomic hot reload/rollback via `/_manage/routes/plugins`. Custom Java plugins can be mounted via SPI JARs or Lambda registration. See [ROUTE_PLUGINS.zh-CN.md](./ROUTE_PLUGINS.zh-CN.md).
2. **Cross-language external plugin runners (`ext-plugin-pre-req`)**: uses the binary RVRP v1 protocol (over UDS / TCP) to run out-of-process Rust or Python pre-request plugins with connection pooling and optional `allowDegradation` fallback. See [`ext-runners/README.md`](../ext-runners/README.md).
3. **Global `Filter` and `LoadBalancer` SPIs**: for gateway-wide cross-cutting logic and custom upstream selection algorithms. For full project layout, SPI descriptors, packaging, verification, and troubleshooting, see [Plugin Development](./plugin-development.md).

```java
public final class ExampleLoadBalancer implements LoadBalancer {
    @Override public String name() { return "example"; }
    // Implement choose(...) according to the LoadBalancer interface.
}
```

In-process Java plugins run inside the Gateway JVM—never block Netty event loops, leak threads/connections, or log sensitive request data. Prefer `ext-runners/` when process isolation or polyglot authoring is needed.

## Nacos adapter status

`rover-gateway-adapter-nacos` provides optional Nacos service discovery. It is not a separate process: add the adapter dependency yourself, or build the Gateway distribution with the `nacos` Maven profile (`-Pnacos`). Nacos Config and Nacos service registration are outside this adapter's scope.
