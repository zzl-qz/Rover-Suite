# `roverctl` 运维命令行工具使用指南

`roverctl` 是面向 Rover-Suite 的**单二进制、零第三方依赖（纯 Rust `std`）**轻量级运维与压测 CLI，主打极速冷启动、零供应链风险与完全离线构建，开箱覆盖路由变更预览、乐观锁原子发布、集群一键体检以及 HTTP/1.1 Keep-Alive 高并发压测。

---

## 1. 离线构建与安装

要求本机已安装 Rust 工具链（`rustc` / `cargo` 1.70+），构建过程不访问外网：

```bash
cd roverctl

# 离线运行全部单元测试与本地 Mock Server 集成测试
cargo test --offline

# 离线构建 Release 单二进制（约 475 KB）
cargo build --release --offline

# 可选：安装到 PATH
cp target/release/roverctl /usr/local/bin/roverctl
roverctl --version
```

---

## 2. 全局参数与环境变量

所有全局参数既可放在子命令前，也可放在子命令后（CLI 参数优先级高于环境变量）：

| 参数 | 环境变量 | 默认值 | 说明 |
| :--- | :--- | :--- | :--- |
| `--gateway <url>` | `ROVER_GATEWAY_URL` | `http://127.0.0.1:80` | Gateway 管理口基地址 |
| `--nameserver <url>` | `ROVER_NAMESERVER_URL` | `http://127.0.0.1:8889` | Nameserver 管理口基地址 |
| `--token <token>` | `ROVER_ADMIN_TOKEN` | 空 | 通过 `X-Rover-Admin-Token` 发送管理口鉴权令牌 |
| `--timeout-ms <ms>` | — | `5000` | 单次 HTTP 连接与读写超时（毫秒） |
| `--no-color` | `NO_COLOR` | 自动探测 TTY | 禁用 ANSI 彩色输出 |
| `-h`, `--help` | — | — | 查看全局或子命令帮助 |
| `-V`, `--version` | — | — | 输出版本号 |

示例：先配置环境变量，再免参调用各子命令：

```bash
export ROVER_GATEWAY_URL="http://127.0.0.1:80"
export ROVER_NAMESERVER_URL="http://127.0.0.1:8889"
export ROVER_ADMIN_TOKEN="your-admin-token"
```

---

## 3. 子命令速查与示例

### 3.1 `roverctl diff` — 路由变更预演

读取本地路由 JSON 文件（兼容顶层数组 `[...]` 或 `{"routes": [...]}` 两种结构），调用 Gateway `POST /_manage/routes/preview` 执行只读校验与逐条差异比对，不落盘、不生效；预览通过返回退出码 `0`，校验或鉴权失败返回非零退出码。

```bash
roverctl diff -f routes.json --gateway http://127.0.0.1:80
```

示例输出：

```text
Route Preview (http://127.0.0.1:80) [current revision: 4]
  + ADD     pay-api (/api/pay)
  ~ UPDATE  order-api (/api/orders)  (targets: weight 50 -> 100)
  - REMOVE  legacy (/legacy)
Summary: +1 added, ~1 updated, -1 removed (total 3) — preview only, not applied.
```

当配置与线上一致时输出 `No changes`。

---

### 3.2 `roverctl apply` — 乐观锁原子发布路由

先调用 `GET /_manage/routes` 拉取当前 `revision`，自动生成唯一幂等号 `operationId`（默认格式 `roverctl-<timestamp>-<rand>`，也可通过 `--operation-id` 显式指定以支持安全重试），再提交 `PUT /_manage/routes`（`{revision, operationId, routes}`）。

```bash
# 交互式确认后提交
roverctl apply -f routes.json

# CI/脚本模式跳过确认，并显式指定幂等 operationId
roverctl apply -f routes.json \
  --gateway http://127.0.0.1:80 \
  --operation-id release-20261216-01 \
  --yes
```

示例输出：

```text
Routes Apply: status=APPLIED revision=5 operationId=release-20261216-01 routeCount=3
```

- **幂等重放**：同一 `operationId` 与一致参数重复提交时，返回 `status=REPLAYED` 且退出码为 `0`。
- **并发冲突（HTTP 409）**：若期间他人已修改路由表，会直接报出冲突提示及服务端 `currentRevision` 并返回非零退出码，绝不静默覆盖。

---

### 3.3 `roverctl doctor` — 一键健康诊断

聚合巡检 Gateway 五大管理端点与 Nameserver 状态，并直接核验原生 **BoringSSL**、**Epoll/KQueue 传输层（含 `reusePort`/`tcpFastOpen`/`gcCollectors`）** 与 **18 个内置路由插件**就绪情况：

- Gateway：`/_manage/status`（解析 `sslProvider`/`openSslAvailable`、`ioTransport`/`reusePort`/`tcpFastOpen`/`gcCollectors`）、`/_manage/routes`、`/_manage/plugins`（同时汇总 `Gateway Plugins` 与 `Built-in Plugins`）、`/_manage/routes/instances/isolations`、`/_manage/metrics/selfcheck`
- Nameserver：`/_manage/status`（当网关 `discoveryType=NAMESERVER` 或显式指定 `--nameserver` / `ROVER_NAMESERVER_URL` 时作为必检项；静态路由模式默认作为可选探测，亦可用 `--skip-nameserver` 显式跳过）

```bash
# 巡检 Gateway + Nameserver
roverctl doctor \
  --gateway http://127.0.0.1:80 \
  --nameserver http://127.0.0.1:8889

# 仅巡检 Gateway（跳过 Nameserver）
roverctl doctor --skip-nameserver
```

示例输出：

```text
Rover-Suite Doctor (gateway=http://127.0.0.1:80)
------------------------------------------------------------------------------
CHECK                  STATUS   DETAIL
------------------------------------------------------------------------------
Gateway Status         OK       UP (port=80, discovery=NAMESERVER, inflight=3/1024, lb=ROUND_ROBIN)
SSL Provider           OK       OPENSSL (BoringSSL, native=true)
IO Transport           OK       EPOLL (native, reusePort=true, tcpFastOpen=256, gc=[ZGC Minor Cycles, ZGC Minor Pauses, ZGC Major Cycles, ZGC Major Pauses])
Gateway Routes         OK       4 route(s), revision=12, lastOp=op-12
Gateway Plugins        OK       18 registered, 2 template(s) [access-log, mock-response, proxy-cache, ip-restriction, request-validation, waf, ...]
Built-in Plugins       OK       18 built-in [access-log, mock-response, proxy-cache, ip-restriction, request-validation, waf, cors, circuit-breaker, ...]
Instance Isolations    OK       0 active (durable=true)
Metrics Selfcheck      OK       7/7 checks passed
Nameserver Status      OK       UP (port=8888, manage=8889, instances=6, push=true)
------------------------------------------------------------------------------
Overall: HEALTHY
```

- **原生加速自检提示**：若在生产环境回退到纯 Java SSL（`SSL Provider: WARN JDK`）或非原生传输（`IO Transport: WARN NIO (fallback, ...)`），`doctor` 会高亮 `WARN` 便于第一时间排查原生库或容器环境问题。
- 健康返回退出码 `0`；任一必检项失败、隔离存储异常或自检不一致返回退出码 `1`（可直接接入 CI / 监控探活脚本）。

---

### 3.4 `roverctl bench` — 多线程 HTTP/1.1 Keep-Alive 压测

内置多线程持久连接压测引擎：每个工作线程维护独立 TCP Keep-Alive 长连接并预编码请求字节流，统计 QPS、吞吐速率、状态码分布与精确延迟分位数（`Min` / `Avg` / `P50` / `P90` / `P95` / `P99` / `Max`）。

```bash
# 默认 16 并发、2000 次 GET Keep-Alive 请求
roverctl bench --url http://127.0.0.1:80/api/orders/ping

# 自定义并发、总数、方法、请求头与超时
roverctl bench \
  --url http://127.0.0.1:80/api/orders \
  -c 32 \
  -n 10000 \
  -m POST \
  -H "Content-Type: application/json" \
  -H "X-Tenant: prod" \
  -b '{"sku":"A001","qty":1}' \
  --timeout-ms 3000

# 如需测试短连接（禁用 Keep-Alive）
roverctl bench --url http://127.0.0.1:80/api/ping -c 16 -n 1000 --close
```

示例输出：

```text
Rover Benchmark GET http://127.0.0.1:80/api/orders/ping
----------------------------------------------------------------
  Concurrency:   16 workers (HTTP/1.1 Keep-Alive)
  Requests:      2000 completed / 2000 planned (errors: 0)
  Total Time:    0.142 s
  QPS:           14084.51 req/s
  Throughput:    2.68 MB/s (390.62 KB total read)
  Conn Reuses:   1984
----------------------------------------------------------------
  Status Codes:  2xx=2000  3xx=0  4xx=0  5xx=0  errors=0
----------------------------------------------------------------
  Latency Distribution (ms):
    Min:     0.21   Avg:     1.08   Max:     6.42
    P50:     0.95   P90:     1.68   P95:     2.12   P99:     3.45
----------------------------------------------------------------
```

> **提示**：出于零外部依赖设计，`roverctl` 直接基于纯 Rust `std::net::TcpStream` 通信，仅支持 `http://` 目标地址；若目标位于 HTTPS 入口后，请指向内网 HTTP 管理口或通过本地代理转发。
