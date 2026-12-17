# 性能测试指南

这份文档说明如何为 Rover-Suite 做可复现的性能测试，覆盖 **JUnit 进程内数据面基准（`GatewayDataPlaneBenchmarkTest`）**、**零依赖 Rust CLI（`roverctl bench`）**、**`hey` 持续压测** 以及 **Docker 4C/4G Linux 原生 Epoll 隔离压测**。

> **关联文档**：[完整实测基准与代码对比](./PERFORMANCE_BENCHMARK.zh-CN.md) · [性能报告与压测总览](./performance-report.zh-CN.md) · [性能调优与排障](./troubleshooting-performance.zh-CN.md) · [roverctl 使用手册](./ROVERCTL.zh-CN.md) · [快速上手](./quick-start.zh-CN.md)

---

## 1. 测试目标与分层顺序

压测不只看峰值 QPS，更重要的是弄清楚开销花在哪里。建议每次只改变一个变量，按如下分层推进：

```text
Direct Upstream（裸上游基线）
  ↓
Gateway 0 插件透传（EL=false vs EL=true）
  ↓
Gateway + Nameserver 动态发现（对比静态快照）
  ↓
Gateway + 5 插件生产链 / 7 插件安全可观测链（WAF + JWT + W3C）
  ↓
1,000 Radix 路由 / 入站 HTTPS(TLS) / 端到端 h2c & gRPC / ReDoS 对抗 / mock-response 短路
  ↓
大包流式 GET & POST（256KB / 1MB / 4MB）与外部 Runner（ext-plugin-pre-req）
  ↓
可选：同机 Nginx 反向代理基线对照
```

---

## 2. 测试环境记录清单

不同机器、JDK、容器运行时和配置的结果不能直接混用。每份报告至少记录：

| 字段 | 建议记录内容 |
| --- | --- |
| Git commit 与构建产物 | 源码提交 SHA 与目标包路径（当前默认 shaded jar 为 `rover-gateway-bootstrap/target/app.jar`） |
| 硬件与操作系统 | CPU 型号/核数、内存、OS（如 Ubuntu 24.04 `linux/arm64` / macOS） |
| JDK 与基础镜像 | 发行版与版本（如 Eclipse Temurin 17 / 25、`maven:3.9-eclipse-temurin-25`） |
| 容器限额与网络 | `--cpus`、`--memory`、独立隔离 Docker 网桥 |
| 网关启动核验项 | 启动日志中的 `ioTransport`（Linux 须为 `epoll`）、`workerThreads`、`dispatchOnEventLoop`、`outbound` |
| JVM 与日志参数 | `-Xms`/`-Xmx`、GC、`-XX:+AlwaysPreTouch`、`-XX:MaxDirectMemorySize`、`logback.xml` 级别（须为 `INFO`） |
| 压测工具与轮次 | `roverctl bench` / `hey` 版本、预热请求数、正式轮次（建议 >= 3 轮取中位数并留存原始值） |
| 控制面状态 | Admin 是否运行、`accessLog` / `metrics` / `trace` 开关状态 |

---

## 3. 四种标准压测方式

### 3.1 进程内 Netty 数据面回归基准（`GatewayDataPlaneBenchmarkTest`）

适合研发期快速做无外部依赖的 8–12 秒回归验证（含 0 插件透传、5 插件生产链、`mock-response` 短路与 `RoutePluginFilter` 纳秒微基准）：

```bash
# 首次运行若本地仓尚未安装公共模块，先离线安装依赖
mvn -o install -DskipTests -pl rover-common,rover-nameserver-client -am

# 执行 Checkstyle 门禁 + 真实 Netty 数据面基准套件
mvn -o checkstyle:check test -pl rover-gateway-core \
  -Dtest=GatewayDataPlaneBenchmarkTest \
  -Dsurefire.failIfNoSpecifiedTests=false
```

### 3.2 使用 `roverctl bench` 做跨进程高并发压测

`roverctl` 是仓库内置的零依赖 Rust 运维与压测 CLI，内置多线程 HTTP/1.1 Keep-Alive 引擎：

```bash
# 1. 编译 release 二进制
(cd roverctl && cargo build --release)

# 2. 预热 C2 JIT 与连接池（建议先打 25,000 次）
./roverctl/target/release/roverctl bench \
  --url http://127.0.0.1:8080/api/hello -c 32 -n 25000

# 3. 正式采样（例如 32 并发、40,000 请求，支持自定义请求头/方法/载荷）
./roverctl/target/release/roverctl bench \
  --url http://127.0.0.1:8080/api/hello \
  -c 32 -n 40000 \
  -H "X-Api-Key: bench-key"
```

常用参数：`--url/-u`、`-c/--concurrency`（默认 `16`）、`-n/--requests`（默认 `2000`）、`-m/--method`（默认 `GET`）、`-H/--header`（可重复）、`-b/--body`、`--timeout-ms`（默认 `5000`）、`--close`（关闭 Keep-Alive）。

### 3.3 使用 `hey` 做持续时长与大包流式压测

适合 12s–30s 持续稳态压测（也便于 `docker stats` 准确采样满载 CPU%）以及大包流式 GET / POST：

```bash
# 稳态小包持续 15 秒（2C/2G 公平对照口径）
hey -z 15s -c 50 http://127.0.0.1:8080/api/hello

# 大包流式 GET（1 MB 响应，20 并发持续 12 秒）
hey -z 12s -c 20 "http://127.0.0.1:8080/api/payload?size=1048576"

# 大包流式 POST（1 MB 请求体，20 并发持续 12 秒）
dd if=/dev/zero bs=1048576 count=1 of=/tmp/payload-1m.bin
hey -z 12s -c 20 -m POST -D /tmp/payload-1m.bin http://127.0.0.1:8080/api/ingest
```

仓库同时保留了一组 Compose Phase A 脚本（均位于 `deploy/scripts/`）：

| 脚本 | 用途 |
| --- | --- |
| `deploy/scripts/bench-phase-a.sh` | Direct / Gateway 静态 / Gateway+NS，`GET /api/hello` |
| `deploy/scripts/bench-phase-a-payload-remasure.sh` | 当前代码大包 GET + POST `/api/ingest` 复测 |
| `deploy/scripts/bench-phase-a-static-ab.sh` | 同场 A/B：静态上游快照对比 |
| `deploy/scripts/bench-phase-a-outbound-ab.sh` | 同场 A/B：`proxy.outbound`（`jdk` vs `netty`） |
| `deploy/scripts/bench-phase-a-io-ab.sh` | 同场 A/B：`server.ioTransport`（`nio` vs `auto`/Epoll） |

### 3.4 Docker 4C/4G Linux 原生 Epoll 隔离压测（推荐生产容量评估口径）

该方法与 [PERFORMANCE_BENCHMARK.zh-CN.md §3](./PERFORMANCE_BENCHMARK.zh-CN.md#3-docker-4c4g-linux-原生-epoll-全档位压测tier-09--2c2g-公平对照) 的 54 档实测完全同源。

**步骤 1：离线打包最新 shaded jar（注意产物路径为 `target/app.jar`）**

`rover-gateway-bootstrap/pom.xml` 配置了 `<finalName>app</finalName>`，打包后的可执行 fat jar 固定输出到 `rover-gateway-bootstrap/target/app.jar`（已内置默认 `INFO` 级别 `logback.xml`）：

```bash
mvn -o package -DskipTests -pl rover-gateway-bootstrap -am
ls -lh rover-gateway-bootstrap/target/app.jar
```

**步骤 2：创建独立隔离网桥并启动受限容器**

```bash
docker network create rover-bench-net

# 示例：启动 4C/4G Gateway 容器（挂载配置目录与 target/app.jar）
docker run -d --name rover-bench-gateway \
  --network rover-bench-net \
  --cpus=4 --memory=4g \
  -p 18080:8080 \
  -v "$(pwd)/rover-gateway-bootstrap/target/app.jar:/app/app.jar:ro" \
  -v "$(pwd)/config:/app/config" \
  maven:3.9-eclipse-temurin-25 \
  java \
    -Xms1g -Xmx1g \
    -XX:+UseG1GC -XX:MaxGCPauseMillis=20 -XX:+AlwaysPreTouch \
    -XX:MaxDirectMemorySize=1g \
    -Dio.netty.allocator.type=pooled \
    -Dio.netty.leakDetection.level=disabled \
    -Drover.gateway.ioTransport=auto \
    -Drover.gateway.workerThreads=0 \
    -Drover.gateway.dispatchOnEventLoop=false \
    -jar /app/app.jar --config=/app/config/rover-gateway.yml
```

> 若做 **2C/2G 公平对照**，将资源限额改为 `--cpus=2 --memory=2g`，JVM 调整为 `-Xms512m -Xmx512m -XX:MaxDirectMemorySize=512m`，其余参数保持一致。

**步骤 3：强制核验启动日志与功能探针（零作弊门禁）**

```bash
# 1. 确认 Linux 容器内激活原生 Epoll 且 workerThreads 自动收敛到容器核数
docker logs rover-bench-gateway | grep -E "ioTransport=|workerThreads=|dispatchOnEventLoop="
# 预期输出包含：ioTransport=epoll, workerThreads=4, ...

# 2. 执行端到端功能探针（验证 200 OK、WAF 403 拦截、插件改写头、/_manage/metrics 可达）
curl -sfI http://127.0.0.1:18080/api/hello
curl -sf http://127.0.0.1:18080/_manage/metrics | head -c 300
```

**步骤 4：串行 3 轮压测 + 同步采集指标 + 清理**

- 每档先做预热，再串行执行 **3 轮** 正式压测，取 **中位数** 并留存 3 轮原始 QPS。
- 压测期间对持续 >1s 的档位并行执行 `docker stats --no-stream rover-bench-gateway` 记录真实 CPU% 与容器 RSS，每档结束后拉取 `/_manage/metrics` 记录 JVM Heap、GC 次数与 `gateway_errors`。
- 完成后务必清理：`docker rm -f rover-bench-gateway && docker network rm rover-bench-net`。

---

## 4. 分层测试与功能开销拆解

### 4.1 基准分层公式

```text
Gateway 基础代理开销 = Gateway 0 插件透传延迟 - Direct Upstream 延迟
Nameserver 发现开销  = Gateway Nameserver 延迟 - Gateway 静态路由延迟
单插件 / 插件链开销  = 开启目标插件链延迟 - Gateway 0 插件透传延迟
```

### 4.2 建议覆盖的变量维度

| 变量 | 建议档位 | 重点观察指标 |
| --- | --- | --- |
| 并发数 `c` | `16`、`32`、`64`、`128` | 吞吐拐点与 P99 拐点 |
| `dispatchOnEventLoop` | `false` vs `true` | 不同核数/TLS/大路由表下的线程切换收益与尾延迟权衡 |
| 插件组合 | 0 插件 / 5 插件生产链 / 7 插件（含 WAF+JWT+W3C）/ `mock-response` | 编译态插件链净开销与短路入口上限 |
| 路由规模 | `1`、`100`、`1,000`（动态 `:id`） | 验证 Radix Tree $O(L)$ 查找是否无线性退化 |
| 协议栈 | HTTP/1.1、HTTPS/TLS、端到端 `h2c://`、`grpc://` | TLS 握手/加解密与 HTTP/2 多路复用吞吐 |
| 安全对抗 | 开启 WAF + 1,910B 近似回溯 ReDoS 载荷 | 验证 Aho-Corasick 自动机线性复杂度与 0 阻塞 |
| 大包流式 | GET & POST：`256KB`、`1MB`、`4MB` | 流式带宽（GB/s）、直连保留率与容器 RSS 增量 |
| 外部扩展 | 内置 Java 插件 vs `ext-plugin-pre-req`（Python/Node/Go Runner） | 跨进程 TCP RPC 开销与 Runner 内存占用 |

---

## 5. 结果字段与插件测试记录

### 5.1 统一结果字段

每组测试建议记录：测试编号、URL 与方法、并发与持续时间/请求数、3 轮中位 QPS + 3 轮原始 QPS、Avg / P50 / P90 / P95 / P99 / Max、吞吐 MB/s、2xx / 4xx / 5xx / 连接错误数、Gateway CPU% / RSS / Heap / GC#、上游资源使用、配置快照与原始输出文件。判断稳态吞吐时，**先看错误率，再看 P99，最后看 QPS**。

### 5.2 自定义插件专项记录

无论是路由级 `RoutePluginFactory` / `RoutePlugin`、全局 `Filter`、`LoadBalancer` 还是外部 Runner（`ext-plugin-pre-req`），压测时均需注明：插件类型与名称、加载方式（SPI / 显式配置 / 外部 Runner 地址）、是否执行配置期预编译、是否包含远程调用或阻塞 I/O、是否打印请求级日志，以及功能生效验证结果。

---

## 6. 常见瓶颈快速定位

| 现象 | 常见原因 | 排查方向 |
| --- | --- | --- |
| Direct Upstream 自身很慢 | 上游桩或压测机成为瓶颈 | 先换高速 Netty/Nginx 上游或独立压测机 |
| 吞吐被腰斩至 2 万左右 | 日志级别意外退化为 `DEBUG` 或开启了 `accessLog: true` | 核验 `logback.xml`（默认 `INFO`）并关闭压测期 `accessLog` |
| 容器内性能偏低 | Netty 回退到 NIO 而非 Linux Epoll | 检查启动日志确认 `ioTransport=epoll` |
| 大包压测内存飙升 / OOM | 未配置 `-XX:MaxDirectMemorySize` 或自定义插件整包缓冲 | 显式设置直接内存上限并检查插件是否聚合 body |
| CPU 不高但 P99 很高 | `maxInflight` / 连接池排队或上游慢响应 | 检查 `/_manage/metrics` 的 `inflight_requests` 与连接池配置 |
| 高并发短时压测 `docker stats` 显示 CPU 0.2% | 压测耗时 <1s，采样落在空闲窗口 | 改用 `hey -z 15s` 持续压测获取真实满载 CPU% |

更多专项调优项与排障清单请见 [性能调优与排障](./troubleshooting-performance.zh-CN.md)。
