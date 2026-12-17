# Performance Tuning and Troubleshooting Guide

> **Quick Navigation**:
> - Functional & runtime issues (404 / 502 / 503 / discovery / TLS / plugin config): [Troubleshooting](./troubleshooting.md)
> - Latest 4C/4G & 2C/2G benchmark overview: [Performance Report](./performance-report.md) · [Full 54-Tier Data & 7 Code Diffs (ZH)](./PERFORMANCE_BENCHMARK.zh-CN.md)
> - Reproducible benchmark steps: [Benchmark Guide](./benchmark-guide.md) · [中文版](./troubleshooting-performance.zh-CN.md)

---

## 1. Core Data-Plane Tuning Reference

| Area | Config Key / Mechanism | Default / Current Behavior | Tuning & Troubleshooting Guidance |
| --- | --- | --- | --- |
| **Worker Threads** | `rover.gateway.server.workerThreads`<br>(`-Drover.gateway.workerThreads`) | `0` (auto-clamped to `[2, 16]`) | Replaces the legacy `2 × CPU` rule. Automatically resolves to `4` in a 4C container and caps at `16` on high-core hosts to avoid excessive context switching; set `1~256` explicitly if needed |
| **EventLoop Execution** | `rover.gateway.server.dispatchOnEventLoop`<br>(`-Drover.gateway.dispatchOnEventLoop`) | `false` (isolated business thread pool) | See [§2](#2-choosing-and-troubleshooting-dispatchoneventloop-eltrue-vs-elfalse): `true` accelerates 2C constrained CPUs, TLS, 1,000-route Radix tables, and native high-core hosts with pure non-blocking plugins; keep `false` whenever any blocking plugin exists |
| **Default Log Level** | Bundled `logback.xml` inside `app.jar` | `INFO` (`io.netty` & `com.zaxxer.hikari` at `WARN`) | Never leave `-Drover.log.level=DEBUG` enabled in load tests or production; accidental fallback `DEBUG` cuts QPS in half (**+2.3–2.5×** once fixed) |
| **Outbound Pool** | `EventLoopChannelPool`<br>`maxConnectionsPerEventLoop` / `maxPendingAcquires` | `64` / `256` (lock-free per-EventLoop `ArrayDeque`) | Increase to `128–256` / `512` for high concurrency against few upstreams and raise OS `ulimit -n`; default `outbound: netty` natively supports HTTP/HTTPS/WSS/h2/h2c/grpc/grpcs |
| **Timeouts & Stall Guards** | `UpstreamTimeoutWheel` + `InboundRequestStall` | Shared O(1) hashed wheel + per-connection deadline slot | Eliminated per-request EventLoop `ScheduledFuture` churn; tune `requestTimeoutMillis` and `streamIdleTimeoutSeconds` if legitimate slow requests time out |
| **Metrics & Access Log** | Lock-free `FinalResponseWindow` + `InflightCounter` (`LongAdder`) | `metrics.enabled: true`, `accessLog: true`, `trace.sampleRate: 0.0` | Keeping `metrics.enabled: true` is virtually free; disable `accessLog` at 10k+ QPS (or offload to edge/Prometheus) and never set `trace.sampleRate: 1.0` under heavy load |
| **Container Epoll** | `rover.gateway.server.ioTransport` | `auto` (Linux `epoll`, macOS `kqueue`) | Always verify `ioTransport=epoll` in startup logs (see [§3](#3-verifying-iotransportepoll-in-containers)); fallback to `nio` indicates missing glibc or explicit override |
| **Large-Body Streaming** | End-to-end streaming pipe + pooled direct buffers | `-Dio.netty.allocator.type=pooled` | Explicitly set `-XX:MaxDirectMemorySize` and `-XX:+AlwaysPreTouch` (see [§4](#4-large-body-streaming-and-direct-memory-tuning)) to prevent container OOMKills |

---

## 2. Choosing and Troubleshooting `dispatchOnEventLoop` (`EL=true` vs `EL=false`)

`rover.gateway.server.dispatchOnEventLoop` controls whether filters and route plugins execute directly on Netty's I/O EventLoop (`EL=true`) or on the separate `rover-biz-*` executor (`EL=false`).

- **When `dispatchOnEventLoop: true` (`EL=true`) wins**:
  - The entire filter/plugin chain is strictly non-blocking (built-in plugins such as `ip-restriction`, `waf`, `key-auth`, `jwt-auth`, `rate-limit`, `header-rewrite`, `response-rewrite`, `mock-response` — **no blocking JDBC, synchronous HTTP, or `Thread.sleep`**);
  - **2C/2G tight-CPU containers** (`41,940` vs `37,879 QPS`, P99 `3.30` vs `5.20 ms`), **inbound HTTPS/TLS** (`38,295` vs `32,318 QPS` on 4C/4G; `62,390` vs `42,577 QPS` native), **1,000 Radix routes** (`53,865` vs `45,584 QPS` on 4C/4G; `73,029` vs `65,797 QPS` native), and high-core native hosts.
- **When to keep default `dispatchOnEventLoop: false` (`EL=false`)**:
  - Any custom Java `Filter` or `RoutePlugin` performs blocking I/O or heavy synchronous CPU work;
  - Multi-core 4C/4G containerized HTTP/1.1 or gRPC workloads where pipelining business workers across 4 vCPUs outperformed `EL=true` in real benchmarks (e.g., `T1-F64` `55,786` vs `48,531`, `T2-F32` `56,733` vs `28,977`, `T5-gRPC` `33,903` vs `28,460`).
- **Warning sign**: If enabling `EL=true` causes sudden P99 spikes or heartbeat stalls across all routes, something is blocking the EventLoop — switch back to `dispatchOnEventLoop: false` and capture `jstack` to locate the blocking frame.

---

## 3. Verifying `ioTransport=epoll` in Containers

After starting `rover-gateway-bootstrap/target/app.jar` inside a Linux container, confirm `ioTransport=epoll` in startup logs:

```bash
docker logs <gateway-container> | grep "Rover Gateway"
# Expected (4C container):
# Rover Gateway HTTP server listening on 0.0.0.0:8080, ioTransport=epoll, workerThreads=4, ...
```

If logs report a fallback to `nio`:
1. Ensure the base image uses **glibc** Linux (e.g., `maven:3.9-eclipse-temurin-25` or Debian/Ubuntu-based `eclipse-temurin`); Alpine/musl images lack glibc libraries needed by Netty's native Epoll JNI.
2. Confirm no JVM flag or YAML entry forces `-Drover.gateway.ioTransport=nio`.
3. Verify the shaded `app.jar` includes the matching `netty-transport-native-epoll` native classifier for your container architecture (`linux/arm64` or `linux/amd64`).

---

## 4. Large-Body Streaming and Direct Memory Tuning

Both inbound and outbound paths stream chunks without full-body `HttpObjectAggregator` or `byte[]` buffering. On a 4C/4G Linux Epoll container, 1 MB streaming GET sustains **6.87 GB/s** (**88.1%** of direct) and 4 MB streaming POST sustains **3.44 GB/s** with **< 90 MiB** RSS delta over idle.

1. **Size heap vs direct memory cleanly** (example for a 4C/4G container):
   ```bash
   java -Xms1g -Xmx1g \
     -XX:+UseG1GC -XX:MaxGCPauseMillis=20 -XX:+AlwaysPreTouch \
     -XX:MaxDirectMemorySize=1g \
     -Dio.netty.allocator.type=pooled \
     -Dio.netty.leakDetection.level=disabled \
     -jar rover-gateway-bootstrap/target/app.jar
   ```
   Leave 30%–40% container memory headroom above `Xmx + MaxDirectMemorySize` for metaspace, thread stacks, and OS buffers.
2. **Keep custom plugins streaming-safe**: Do not aggregate unbounded request bodies in custom plugins, and run builds including commit `d639d57` (`FullHttpRequest` explicit release) to prevent direct-memory leaks.
3. **Long-stream idle timeouts**: Tune `rover.gateway.proxy.streamIdleTimeoutSeconds` (or per-route `streamIdleTimeoutSeconds`) for slow downloads or long-lived SSE streams.

---

## 5. Quick Performance Diagnosis Table

| Symptom | Likely Root Cause | Action |
| --- | --- | --- |
| QPS capped around 24k–27k with heavy stdout output | Overridden `logback.xml` or `-Drover.log.level=DEBUG` | Restore default `INFO` level (`io.netty` / `com.zaxxer.hikari` at `WARN`) and disable `accessLog` during load tests |
| Elevated `503` rate under load (`inflightLimit` rises) | `maxInflight` below `peak QPS × upstream RT` | Inspect `rejects.inflightLimit` on `/_manage/metrics` and size `maxInflight` to `peak QPS × RT(s) × 1.5–2` |
| Intermittent outbound pool acquire timeouts | `maxConnectionsPerEventLoop` / `maxPendingAcquires` too small or low `ulimit -n` | Raise `maxConnectionsPerEventLoop` (128–256), `maxPendingAcquires` (512), and OS file descriptor limits |
| Concern about large route tables (1,000+ routes) | Checking path matching complexity | `RadixRouteMatcher` performs $O(L)$ lookups (53.9k–73.0k QPS at 1,000 dynamic `:id` routes) |
| Tiny 404 rate (~0.015%) under high-concurrency external TCP runner (`ext-plugin-pre-req`) | Non-`volatile` `GatewayRequestContext.route` cross-thread visibility edge on ARM64 (`routeUnmatched` increments) | Documented transparently in [PERFORMANCE_BENCHMARK.zh-CN.md §3.3](./PERFORMANCE_BENCHMARK.zh-CN.md#33-实测异常排查与诚实备注零掩盖); use built-in Java `RoutePlugin` for ultra-high-throughput hot paths |
| `docker stats` reports `0.2%` CPU on short bursts | 40k Epoll requests finish in ~0.7s before the 1s stats tick | Use sustained `hey -z 15s` runs alongside `/_manage/metrics` (`process_cpu_pct`, GC counts) |
