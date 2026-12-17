# 性能调优与排障指南

> **导航入口**：
> - 业务链路错误（404 / 502 / 503 / 注册发现 / TLS / 插件配置）请看：[故障排查](./troubleshooting.zh-CN.md)
> - 最新 4C/4G & 2C/2G 实测报告请看：[性能报告与压测总览](./performance-report.zh-CN.md) · [完整基准与 7 项核心代码对比](./PERFORMANCE_BENCHMARK.zh-CN.md)
> - 复现压测步骤请看：[性能测试指南](./benchmark-guide.zh-CN.md) · [English Version](./troubleshooting-performance.md)

---

## 1. 核心数据面调优项速查

| 维度 | 配置项 / 核心机制 | 默认值 / 现状 | 调优与排障建议 |
| --- | --- | --- | --- |
| **Worker 线程数** | `rover.gateway.server.workerThreads`<br>（`-Drover.gateway.workerThreads`） | `0`（自动收敛至 `[2, 16]`） | 不再采用旧版 `2 × CPU`。4C 容器自动收敛为 `4`，高核宿主机封顶 `16`，避免 EventLoop 线程过多导致上下文切换与锁争抢；如需精细绑定可显式设为 `1~256` |
| **EventLoop 直跑模式** | `rover.gateway.server.dispatchOnEventLoop`<br>（`-Drover.gateway.dispatchOnEventLoop`） | `false`（独立业务线程池隔离） | 见 [§2](#2-eventloop-直跑模式eltrue-vs-elfalse选型与排障)：纯非阻塞内置插件链路在 2C 紧算力、TLS、大路由表与原生高核宿主机上开 `true` 收益显著；含任何阻塞型自定义插件必须保持 `false` |
| **默认日志级别** | `logback.xml`（内置在 `app.jar`） | `INFO`（`io.netty` / `com.zaxxer.hikari` 为 `WARN`） | 切勿在压测或生产长期开启 `-Drover.log.level=DEBUG`；历史上缺省退化为 `DEBUG` 会让吞吐直接腰斩（修复后 **+2.3~2.5×**） |
| **出站连接池** | `EventLoopChannelPool`<br>`maxConnectionsPerEventLoop` / `maxPendingAcquires` | `64` / `256`（单 EventLoop 无锁 `ArrayDeque`） | 高并发少上游可调至 `128~256` / `512`，同步调大 OS `ulimit -n`；默认 `outbound: netty` 已原生支持 HTTP/HTTPS/WSS/h2/h2c/grpc/grpcs |
| **出站与入站超时** | `UpstreamTimeoutWheel` + `InboundRequestStall` | O(1) 共享时间轮 + 连接级截止槽位 | 已彻底移除每请求 EventLoop `ScheduledFuture` 分配；若出现大面积上游超时，重点检查 `requestTimeoutMillis` 与 `streamIdleTimeoutSeconds` |
| **指标与访问日志** | 无锁 `FinalResponseWindow` + `InflightCounter`（`LongAdder`） | `metrics.enabled: true`、`accessLog: true`、`trace.sampleRate: 0.0` | 热路径指标已完全去锁，保留 `metrics.enabled: true` 几乎零开销；万级 QPS 下务必关闭 `accessLog` 或交由外围采集器，切勿设 `trace.sampleRate: 1.0` |
| **容器原生 Epoll** | `rover.gateway.server.ioTransport` | `auto`（Linux 自动 `epoll`，macOS 自动 `kqueue`） | 启动后必须核验日志包含 `ioTransport=epoll`（见 [§3](#3-容器-iotransportepoll-核验)）；若回退 `nio`，检查基础镜像 glibc 兼容性 |
| **大包流式代理** | 零整包缓冲入站/出站流式管道 + 池化直接内存 | `-Dio.netty.allocator.type=pooled` | 显式设置 `-XX:MaxDirectMemorySize` 与 `-XX:+AlwaysPreTouch`（见 [§4](#4-大包流式与堆外内存调优)），避免容器 OOMKilled |

---

## 2. EventLoop 直跑模式（`EL=true` vs `EL=false`）选型与排障

`rover.gateway.server.dispatchOnEventLoop` 控制请求过滤器与插件链是在 Netty I/O EventLoop 线程上直接执行（`EL=true`），还是切到独立业务线程池 `rover-biz-*` 执行（`EL=false`）。

- **何时开启 `dispatchOnEventLoop: true`（`EL=true`）**：
  - 确认全链路仅使用内置非阻塞路由插件（`ip-restriction`、`waf`、`key-auth`、`jwt-auth`、`rate-limit`、`header-rewrite`、`response-rewrite`、`mock-response` 等），**零同步 JDBC / 零阻塞 HTTP / 零 `Thread.sleep`**；
  - **2C/2G 紧算力容器**（实测 `41,940` vs `37,879 QPS`，P99 `3.30` vs `5.20 ms`）、**入站 HTTPS/TLS**（4C/4G `38,295` vs `32,318 QPS`；原生 `62,390` vs `42,577 QPS`）、**1,000 条 Radix 路由**（4C/4G `53,865` vs `45,584 QPS`；原生 `73,029` vs `65,797 QPS`）以及原生高核宿主机场景。
- **何时保持默认 `dispatchOnEventLoop: false`（`EL=false`）**：
  - 加载了任何可能阻塞的自定义 Java `Filter` / `RoutePlugin`；
  - 4C/4G 容器下多核混合 HTTP/1.1 转发或 gRPC 场景实测 `EL=false` 吞吐更稳更高（例如 4C/4G `T1-F64` `55,786` vs `48,531`、`T2-F32` `56,733` vs `28,977`、`T5-gRPC` `33,903` vs `28,460`），因业务线程与 4 条 Epoll I/O 线程流水线化并行。
- **排障信号**：开启 `EL=true` 后若发现所有路由 P99 突然暴涨或连接心跳超时，说明有插件或下游回调阻塞了 EventLoop，立即切回 `dispatchOnEventLoop: false` 并抓取 `jstack` 定位阻塞栈。

---

## 3. 容器 `ioTransport=epoll` 核验

在 Linux 容器中部署 `rover-gateway-bootstrap/target/app.jar` 后，启动日志**必须**出现 `ioTransport=epoll`：

```bash
docker logs <gateway-container> | grep "Rover Gateway"
# 正确示例（4C 容器）：
# Rover Gateway HTTP server listening on 0.0.0.0:8080, ioTransport=epoll, workerThreads=4, ...
```

若日志出现 `ioTransport=auto 当前不可用，退回 nio` 或 `ioTransport=nio`：
1. 核对基础镜像是否为 **glibc** Linux（如 `maven:3.9-eclipse-temurin-25` / `eclipse-temurin:17-jre` 基于 Ubuntu/Debian），Alpine/musl 镜像缺少 glibc 动态库会导致 Netty Epoll JNI 加载失败；
2. 核对 JVM 启动参数未被意外覆盖为 `-Drover.gateway.ioTransport=nio`；
3. 若宿主机架构为 `linux/arm64` 或 `linux/amd64`，确认构建产物包含对应平台 `netty-transport-native-epoll` classifier（官方 shaded `app.jar` 已默认打包）。

---

## 4. 大包流式与堆外内存调优

Rover Gateway 入站与出站均采用 Netty 流式管道（无整包 `HttpObjectAggregator` / `byte[]` 缓冲），4C/4G 容器实测 1MB 流式 GET 可达 **6.87 GB/s**（直连保留率 **88.1%**）、4MB 流式 POST 可达 **3.44 GB/s**，满载相对空闲 RSS 增量 **< 90 MiB**。上线大包或流式（SSE/文件传输）业务时遵循以下调优规范：

1. **JVM 堆与直接内存配比**（以 4C/4G 容器为例）：
   ```bash
   java -Xms1g -Xmx1g \
     -XX:+UseG1GC -XX:MaxGCPauseMillis=20 -XX:+AlwaysPreTouch \
     -XX:MaxDirectMemorySize=1g \
     -Dio.netty.allocator.type=pooled \
     -Dio.netty.leakDetection.level=disabled \
     -jar rover-gateway-bootstrap/target/app.jar
   ```
   容器内存上限应至少为 `Xmx + MaxDirectMemorySize + Metaspace/OS 余量`（留足 30%–40% 余量防 OOMKilled）。
2. **禁止在自定义插件中聚合大请求体**：路由插件不要把未知大小的正文完整读入内存；确认已基于含 `d639d57` 修复的版本运行，避免 `FullHttpRequest` 重复引用导致直接内存泄漏。
3. **长流超时参数**：大文件传输或慢速 SSE 流按需调大 `rover.gateway.proxy.streamIdleTimeoutSeconds` 与路由级 `streamIdleTimeoutSeconds`，防止正常传输被空闲时间轮误断。

---

## 5. 常见性能异常与已知边界排查表

| 异常现象 | 高概率根因 | 定位与处置动作 |
| --- | --- | --- |
| 压测 QPS 只有 2.4万–2.7万，控制台刷屏 | 覆盖了 `logback.xml` 或误传 `-Drover.log.level=DEBUG` | 恢复默认 `INFO` 级别，确保 `io.netty` 与 `com.zaxxer.hikari` 为 `WARN`，压测期关闭 `accessLog` |
| 高并发下大量 `503`（`inflightLimit` 增加） | `maxInflight` 低于「峰值 QPS × 上游 RT」 | 查看 `/_manage/metrics` 中 `rejects.inflightLimit`，按目标 QPS × 上游 RT(s) × 1.5~2 调大 `maxInflight` |
| 高并发下偶发连接池等待超时 | `maxConnectionsPerEventLoop` 或 `maxPendingAcquires` 偏小 / `ulimit -n` 不足 | 调高 `maxConnectionsPerEventLoop`（128–256）与 `maxPendingAcquires`（512），同步放开文件句柄上限 |
| 路由扩展到千条后仍担心性能退化 | 检查是否误用了大量高复杂度动态条件 | 路径前缀/参数路由已由 `RadixRouteMatcher` 实现 $O(L)$ 查找（1,000 路由实测 53.9k–73.0k QPS） |
| 外部 Runner（`ext-plugin-pre-req`）高并发下出现极少量 404（~0.015%） | ARM64 弱内存模型下 `GatewayRequestContext.route` 跨线程可见性边界（`routeUnmatched` 增加） | 该边界已在 4C/4G Tier 9 Python Runner 实测中定位并记录（见 [PERFORMANCE_BENCHMARK.zh-CN.md §3.3](./PERFORMANCE_BENCHMARK.zh-CN.md#33-实测异常排查与诚实备注零掩盖)）；高吞吐核心链路优先使用内置 Java `RoutePlugin` |
| 短时压测 `docker stats` 显示 CPU 仅 `0.2%` | 40k 请求在 Epoll 下 ~0.7s 即跑完，采样落在空闲期 | 使用 `hey -z 15s` 持续压测，结合 `/_manage/metrics` 的 `process_cpu_pct` 与 GC 指标综合判断 |
