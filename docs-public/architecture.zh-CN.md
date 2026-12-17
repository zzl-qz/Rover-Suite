# Rover-Suite 架构

[English](./architecture.md) · [公开文档索引](./README.md) · [源码导读地图](./CODEBASE_TOUR.zh-CN.md)

> 本文与 [中文 README](../README.zh-CN.md) / [English README](../README.md) 配套阅读。  
> HTTP 契约与客户端生命周期见[服务注册指南](./service-registration.zh-CN.md)，18 大内置路由插件见
> [路由级插件手册](./ROUTE_PLUGINS.zh-CN.md)，本地构建与扩展流程见[二次开发指南](./development-guide.zh-CN.md)。

---

<p align="center">
  <img src="./assets/rover-suite-architecture.gif" alt="Rover-Suite 动态系统架构" width="100%">
</p>

> 动态信号覆盖请求与发现、完整指标诊断与控制面管理链路；仅示意依赖和数据方向，不代表实时流量。如果阅读器不播放 GIF，请使用静态预览或交互图。

<div align="center">

[静态架构图](./assets/rover-suite-architecture.png) · [打开可交互架构图](./rover-suite-architecture-editorial.html)

</div>

GIF、PNG、[SVG](./assets/rover-suite-architecture.svg) 与交互图使用同一份[架构源文件](./assets/rover-suite-architecture.architecture.json)。

## 1. 概览

Rover-Suite 将高吞吐请求数据面与注册发现、运维治理控制面清晰分层：

```text
客户端（HTTP/1.1、HTTPS/TLS、h2、h2c、gRPC、SSE、WS/WSS）
  → Rover-Gateway（四段式 Netty 数据面：Radix 路由 → 18 插件 → 选点 → 代理）
      → 业务服务（http / https / h2 / h2c / grpc / grpcs / ws / wss）

业务服务（Java Starter · Python / Node / Go 零依赖 SDK · HTTP Registrar）
  → Rover-Nameserver       （注册、租约续约、ETag HTTP 服务发现）

Rover-Nameserver
  → Rover-Gateway          （TCP 实例快照推送）

Rover-Gateway
  → Rover-Nameserver       （首次查询与周期对账）

Admin / roverctl
  → Gateway & Nameserver   （/_manage/** 控制面、遥测、diff/apply/doctor/bench）
```

| 组件 | 职责 |
| :--- | :--- |
| Nameserver | 纯内存软状态注册表、租约过期、TCP 查询/订阅/快照推送，以及 HTTP+JSON 注册与 ETag 服务发现（`GET /v1/client/instances`） |
| Gateway | 原生 BoringSSL TLS/SNI/ALPN、双向 mTLS 与 `h2c` 入站、$O(L)$ Radix Tree 路由、18 个编译态内置路由插件（含 Rust/Python 外部 Runner）、共享 Lettuce Redis、多节点 Redis/PG 实时配置同步、K8s `Ingress`/`HTTPRoute` Watch 适配器、主动健康检查与 `/healthz`/`/readyz`、W3C `traceparent` + 异步 OTLP 导出、本地发现缓存及 Netty 多路复用 HTTP/1.1、HTTPS、HTTP/2、gRPC、SSE 与 WS/WSS 代理 |
| Java Client / Starter | TCP 注册、心跳、重连、状态重放与 Spring Boot 生命周期集成 |
| 跨语言 HTTP SDK 与 Registrar | [`clients/`](../clients/README.md) 提供零依赖 Python / Node.js / Go SDK（注册、心跳、优雅注销与 `ETag`/`If-None-Match` 304 发现），[`examples/http-registration/`](../examples/http-registration/README.md) 保留极简可复制参考脚本 |
| 外部插件 Runner（`ext-runners/`） | 零依赖 Rust 与 Python 二进制 RPC 外部插件进程，由 Gateway `ext-plugin-pre-req` 插件经 Netty TCP/UDS 调用 |
| 运维 CLI（`roverctl/`） | 零依赖纯 Rust 单二进制工具，覆盖声明式路由 `diff`、乐观锁 `apply`、集群体检 `doctor` 与 Keep-Alive `bench` |
| Admin | 可选轻量 framed-sheet 管理台：实时 Dashboard、完整指标诊断、可视化 Radix 路由与 18 插件编排、实时 RBAC 与安全加固、历史日志查询（`/api/logs`）及数据库主备 HA 租约（`/api/cluster/lease`）；不进入转发热路径 |
| 统一多库存储层 | `com.rover.common.db` 默认使用嵌入式 **SQLite**（Admin WAL `./rover-logs/rover.db`；Gateway 路由事务库 `config/routes.overlay.json.state.db`，`DELETE` + `FULL` 同步），支持零改码切换 **MySQL**、**PostgreSQL** 或 **H2**；独立于 Nameserver 纯内存注册表 |

Nameserver 保留两种服务提供方传输方式，但只维护一套注册领域模型：

- Java 应用使用自定义 Netty TCP Client 与 Spring Boot Starter。
- Python、Node.js、Go、长驻 PHP 进程与 C++ 应用使用 HTTP+JSON 注册与发现 API。

两种传输最终都进入同一个
[`RegistrationService`](../rover-nameserver-core/src/main/java/com/rover/nameserver/core/registration/RegistrationService.java)
和同一个
[`InMemoryServiceRegistry`](../rover-nameserver-core/src/main/java/com/rover/nameserver/core/registry/InMemoryServiceRegistry.java)。
传输适配层不各自维护注册规则。

---

## 2. 部署与端口

```mermaid
flowchart TB
    subgraph Traffic["业务流量（全协议 Netty 数据面）"]
        direction LR
        Client["客户端"] -->|"HTTP/1.1 · HTTPS/TLS · h2/h2c · gRPC · WS/WSS"| GW["Rover-Gateway"]
        GW -->|"http/https · h2/h2c · grpc/grpcs · ws/wss"| Service["业务服务"]
        GW -.->|"ext-plugin-pre-req RPC"| Ext["ext-runners（Rust / Python）"]
    end

    subgraph Control["注册、发现与运维控制"]
        direction LR
        Java["Java · Starter"] -->|"TCP · 8888"| NS["Rover-Nameserver"]
        Other["Python / Node / Go SDK 与 Registrar"] -->|"HTTP+JSON + ETag · 8889"| NS
        NS -->|"实例快照推送"| Cache["Gateway Discovery / 本地缓存"]
        Cache -.->|"首次查询 + 周期对账"| NS
        Nacos["可选 Nacos 适配器"] -.->|"事件快照"| Cache
        Admin["Admin / roverctl"] -.->|"/_manage/** + SQLite/MySQL/PG/H2"| GW
    end

    Cache -.->|"请求时读取本地实例"| GW

    classDef edge fill:#F8FAFC,stroke:#64748B,color:#0F172A,stroke-width:1.5px;
    classDef gateway fill:#EAF4FF,stroke:#2563EB,color:#172554,stroke-width:2px;
    classDef service fill:#ECFDF5,stroke:#10B981,color:#064E3B,stroke-width:1.5px;
    classDef registry fill:#F5F3FF,stroke:#7C3AED,color:#3B0764,stroke-width:2px;
    class Client,Java,Other,Cache,Nacos,Ext,Admin edge;
    class GW gateway;
    class Service service;
    class NS registry;
    style Traffic fill:#FFFFFF,stroke:#CBD5E1,stroke-width:1px;
    style Control fill:#FFFFFF,stroke:#CBD5E1,stroke-width:1px;
```

| 进程或监听器 | 默认端口 | 用途 |
| :--- | :--- | :--- |
| Nameserver TCP 监听器 | `8888` | Java 注册、查询、订阅、推送与协议心跳 |
| Nameserver HTTP 监听器 | `8889` | `/_manage/**` 与可选的 `/v1/client/**` 注册发现 API |
| Gateway | 在 `rover-gateway.yml` 中配置（默认 `80`，Docker 为 `8080`） | 对外全协议流量入口（HTTP/1.1、TLS/SNI、`h2`/`h2c`、gRPC、SSE、WS/WSS）、`/healthz`、`/readyz` 与 `/_manage/**` |
| `rover-demo` | `8081` | 示例业务服务 |
| Admin | `9090` | 可选轻量管理台 JVM |

`8888` 与 `8889` 属于同一个 Nameserver 进程。HTTP 客户端 API 不会增加 Sidecar、守护进程、独立 Server 进程或额外部署 JAR。该 API 默认关闭，需要显式配置 `rover.nameserver.clientApiEnabled: true`。部署跨越信任边界时，请配置 `rover.nameserver.token`、收紧监听地址或增加外层网络/TLS 策略。

---

### 2.1 Admin、HA 主备租约与统一多数据库存储

Admin 通过管理 API 读取 Gateway 与 Nameserver；Dashboard 可见时每秒请求 live，指标诊断可见时约每 10 秒读取完整快照。全局展示 P99，路由/实例展示 P95；版本耗时取实例 P95 的最大值。统计口径与控制面端点见 [Admin 手册](./admin-guide.zh-CN.md) 与 [Admin API](./admin-api.zh-CN.md)。

在多副本共享 MySQL / PostgreSQL 部署中，Admin 内置 `JdbcDistributedLeaseManager`（`rover.cluster.lease.*`），通过 `rover_cluster_leases` 表协调主备选主并维护单调递增防脑裂 `fencingToken`，由 `GET /api/cluster/lease` 提供只读状态观测。

**统一多库存储层（`com.rover.common.db`）：** Admin 与 Gateway 共用 `DatabaseType`（`SQLITE | MYSQL | POSTGRESQL | H2`）、`DatabaseConfig`、`RoverDataSource`（HikariCP + 自动初始化 SQLite WAL/busy_timeout）、`SqlDialect` 与 `SqlSchemaHelper`：

- **Admin** 默认使用嵌入式 **SQLite WAL**（`./rover-logs/rover.db`，`rover.admin.storage.type=sqlite`），持久化登录账号、审计日志、遥测与诊断日志历史（`/api/logs`）及多副本 HA 分布式租约（`rover_cluster_leases`）。
- **Gateway** 默认使用嵌入式 **SQLite** 单文件模式（`config/routes.overlay.json.state.db`，`DELETE` + `FULL` 同步，`rover.gateway.storage.*`），同事务提交路由快照、幂等操作回执、路由代次实例隔离与配置动作。
- 两者均可通过配置零改码切换至 **MySQL**、**PostgreSQL** 或 **H2**。Nameserver 在线注册表始终保持纯内存软状态。

---

## 3. 服务提供方注册与发现面

### 3.1 Java TCP 链路

```text
Spring Boot 应用 ready
  → RoverNameserverLifecycle
  → NameserverClient
  → TCP REGISTER_REQUEST
  → RegisterListener
  → RegistrationService
  → InMemoryServiceRegistry
```

Java Client 保持 TCP 长连接，周期发送心跳，按固定间隔重连，并在重连后重放本地记忆的注册信息。
临时实例注册与所属 TCP Channel 绑定，所以在确认连接断开时可以立即摘除；租约过期扫描仍作为兜底。

相关实现：

- [`RoverNameserverLifecycle`](../rover-nameserver-starter/src/main/java/com/rover/nameserver/starter/autoconfigure/RoverNameserverLifecycle.java)
- [`NameserverClient`](../rover-nameserver-client/src/main/java/com/rover/nameserver/client/connection/NameserverClient.java)
- [`RegisterListener`](../rover-nameserver-core/src/main/java/com/rover/nameserver/core/event/listener/RegisterListener.java)
- [`ChannelInactiveListener`](../rover-nameserver-core/src/main/java/com/rover/nameserver/core/event/listener/ChannelInactiveListener.java)

Rover 的 Java 注册中心传输是基于 Netty 与 Protostuff 序列化的自定义 TCP 协议（与 Gateway 数据面的端到端 gRPC 代理相互独立）。

### 3.2 跨语言 HTTP 链路（注册 + ETag 服务发现）

```text
业务端点 ready
  → 零依赖 SDK（clients/python、clients/node、clients/go）或 HTTP Registrar
  → POST /v1/client/instances/register
  → 按固定周期 POST /v1/client/instances/heartbeat
  → 优雅退出时 POST /v1/client/instances/unregister
  → GET  /v1/client/instances?serviceName=...&group=...（支持 ETag / If-None-Match → 304）
  → NameserverClientApi
  → RegistrationService / InMemoryServiceRegistry
```

除服务提供方注册生命周期外，Nameserver HTTP 客户端 API 已提供轻量服务发现端点 `GET /v1/client/instances`，支持 `ETag` / `If-None-Match` 条件查询（未变化返回 `304 Not Modified`）与空闲超时加固。零依赖 Python / Node.js / Go SDK 位于 [`clients/`](../clients/README.md)，极简可复制 Registrar 脚本保留在 [`examples/http-registration/`](../examples/http-registration/README.md)。

短 HTTP 请求没有持久 Channel 身份，所以 HTTP 注册使用进程级 UUID `sessionId` 作为逻辑所有权围栏。注册表键仍是 `serviceName + instanceId`：

- 同一 owner 使用相同公开字段重复注册时，只续约租约。
- 新 owner 注册相同实例键时，按 **last-register-wins** 语义接管，并产生新的服务 revision。
- 旧 owner 的心跳与注销会被拒绝并返回 `STALE_SESSION`。
- 新 `sessionId` 无法判断两个并发进程在业务语义上谁更新，所以并发副本需要使用不同的 `instanceId`。

默认参考生命周期有意保持可预测：启动后立即注册，暂态失败后固定等待 5 秒重试，每 5 秒心跳一次，单次请求超时 3 秒。HTTP 实例没有长连接断开事件，通常依赖优雅注销或租约过期完成摘除。

实现与契约：

- [`NameserverClientApi`](../rover-nameserver-core/src/main/java/com/rover/nameserver/core/clientapi/NameserverClientApi.java)
- [OpenAPI v1 契约](../rover-nameserver-core/src/main/resources/openapi/rover-registration-v1.yaml)
- [零依赖多语言 SDK](../clients/README.md) · [Registrar 参考实现](../examples/http-registration/README.md)
- [服务注册详细指南](./service-registration.zh-CN.md)

### 3.3 共享领域模型

```mermaid
flowchart TB
    subgraph Adapter["传输适配"]
        direction LR
        TCP["TCP"]
        HTTP["HTTP+JSON"]
    end

    RS["RegistrationService"]

    subgraph Core["注册核心"]
        direction LR
        Registry["内存注册表"]
        Push["快照推送"]
        Metrics["指标"]
    end

    Health["HealthChecker"]
    TCP --> RS
    HTTP --> RS
    RS --> Registry
    RS --> Push
    RS --> Metrics
    Health -.-> Registry
    Health -.-> Push

    classDef adapter fill:#F8FAFC,stroke:#64748B,color:#0F172A,stroke-width:1.5px;
    classDef domain fill:#EAF4FF,stroke:#2563EB,color:#172554,stroke-width:2px;
    classDef core fill:#F5F3FF,stroke:#7C3AED,color:#3B0764,stroke-width:1.5px;
    class TCP,HTTP,Health adapter;
    class RS domain;
    class Registry,Push,Metrics core;
    style Adapter fill:#FFFFFF,stroke:#CBD5E1,stroke-width:1px;
    style Core fill:#FFFFFF,stroke:#CBD5E1,stroke-width:1px;
```

共享领域层统一负责注册、心跳、注销、owner 检查、revision 变化、指标与变更通知；注册表负责原子的比较与更新。只有消费方可见状态发生变化时才会推送，普通心跳不会产生新的 revision。

在同一个 Nameserver `epoch` 内，每个服务分别拥有单调递增的 `revision`。新增实例、注销、owner 接管、公开实例字段更新、过期或健康状态变化都会增加对应服务的 revision；同 owner 对已经健康且其他字段未变化的记录重试注册则不会。Nameserver 重启会产生新 epoch，revision 也会重新开始，所以消费方需要先比较 `epoch`，再比较 `revision`。

---

## 4. 软状态租约与纯内存恢复

在线实例是**软状态**，不是需要持久化的业务数据：

- Nameserver 注册表只存在于进程内存中。
- Nameserver 不会将实例快照持久化到数据库、WAL 或配置 overlay。
- 每次 Nameserver 进程启动都会生成新的 `epoch` 和空的在线注册表。
- 仍存活的客户端会在重连、收到 `INSTANCE_NOT_FOUND` 或下一次恢复周期重新注册。
- 某个历史地址不会仅仅因为以前注册过就被恢复。

这是安全取舍，不是尚未完成的持久化功能。过去的 Pod IP 或进程端口不能证明端点现在仍然存活。Nameserver 重启后的短暂空注册表窗口，比把流量发给尚未被任何活跃客户端重新确认的陈旧端点更安全。

Nameserver 的 [`HealthChecker`](../rover-nameserver-core/src/main/java/com/rover/nameserver/core/health/HealthChecker.java) 只扫描内存中的 `lastHeartbeatMillis`（主动向业务端点发起 HTTP/HTTPS/TCP 探活由 Gateway 数据面的 [`ActiveHealthChecker`](../rover-gateway-core/src/main/java/com/rover/gateway/core/health/ActiveHealthChecker.java) 负责）。默认情况下，HTTP 临时实例在 30 秒未成功续约后过期；加上默认 5 秒扫描周期，通常会在最后一次成功心跳后的约 30～35 秒内被摘除。

---

## 5. 发现面：推送加拉取对账

Rover 使用混合发现链路：

```text
Gateway 启动
  → 通过 TCP 订阅
  → 查询当前完整快照

注册表变化
  → Nameserver 推送带 epoch + revision 的完整快照
  → Gateway 更新本地缓存

周期对账或推送被拒绝
  → Gateway 再次查询当前快照
  → 按 Nameserver 当前状态对账服务实例
```

四类交互语义彼此独立：

| 方向 | 机制 | 语义 |
| :--- | :--- | :--- |
| 服务提供方 → Nameserver | TCP 心跳或 HTTP 周期续约 | 客户端主动周期上报 / 租约续约 |
| Nameserver → Gateway | TCP 实例快照通知 | 服务端 push |
| Gateway → Nameserver | 首次查询与周期对账 | 客户端 pull 修复 |
| 非 Java 消费方 → Nameserver | `GET /v1/client/instances` + `If-None-Match`（`ETag`） | 轻量条件拉取（未变返回 `304`） |

最后一个实例注销或过期后，服务端推进 revision 并推送空名单；Gateway 接受更新的空快照后清空该组。只有不比本地新的空包才会被推空保护拒绝。丢失推送、连接中断或首次订阅失败时，由周期对账修复（默认 `reconcileIntervalMs=30000`）。

`group` 是查询、订阅和版本路由的过滤维度，不属于实例唯一键。推送与本地缓存按 `service+group` 分键，具体组没有实例时不会回落到其他组。它可用于版本或环境区分，但不提供租户鉴权，详见 [服务注册指南](./service-registration.zh-CN.md#23-当前分组边界)。

相关实现：

- [`PushService`](../rover-nameserver-core/src/main/java/com/rover/nameserver/core/push/PushService.java)
- [`InstanceCache`](../rover-nameserver-client/src/main/java/com/rover/nameserver/client/cache/InstanceCache.java)
- [`NameserverServiceDiscovery`](../rover-gateway-core/src/main/java/com/rover/gateway/core/discovery/NameserverServiceDiscovery.java)

Nameserver 短暂不可用时，Gateway 会继续使用本地实例缓存提供请求服务；连接恢复后，周期 query/reconcile 会修复缓存。

---

## 6. 轻量化取舍

HTTP 注册与发现链路面向小团队多语言服务快速接入优化，保持零三方依赖：

| 决策 | 收益 | 接受的代价 |
| :--- | :--- | :--- |
| 非 Java 端使用标准 HTTP+JSON | `curl` 即可排障；Python/Node/Go SDK 零三方依赖 | 相比紧凑二进制协议，有少量 Header/JSON 解析开销 |
| 条件 `ETag` / `304` HTTP 发现代替重型二进制推送 SDK | 实例未变时几乎零带宽，无需跨语言维护复杂连接状态机 | 非 Java 消费方感知变更的延迟受限于轮询周期 |
| 复用现有 Nameserver HTTP 监听器（`8889`） | 无需 Sidecar、守护进程或额外部署构件 | 客户端 API 与管理 API 共用 `8889`，两套 token 域独立 |
| 默认全网卡监听、空 token | 本地或可信网络零配置启动 | 跨信任边界时由部署方按需配置 bind、token、ACL、VPN/TLS |
| 固定重试间隔 | 恢复行为可预测，状态机简单 | 超大规模实例同时恢复时可能产生尖峰 |
| Nameserver 租约过期 + Gateway 主动探活 | Nameserver 无探活扇出压力，Gateway 可主动摘除异常上游 | 无 Gateway 主动探活时，HTTP 异常退出摘除约需 30～35 秒 |
| 纯内存在线注册表 | 不恢复陈旧端点，Nameserver 无数据库依赖 | Nameserver 重启后客户端重新注册 |

---

## 7. 明确非目标（Nameserver 核心）

Nameserver 注册核心有意不提供：

- Nameserver 主动向业务端点发起 TCP 或 HTTP 健康探测（主动上游健康检查由 Gateway 数据面 `ActiveHealthChecker` 承担）。
- 持久化或恢复历史在线实例。
- 独立 Sidecar、服务网格 Agent 或额外注册代理。
- 每种语言一套重型 gRPC/Protobuf 二进制推送 SDK。
- 注册核心内置 TLS 终止或多租户治理平台（Nameserver `8888` TCP 与 `8889` HTTP 跨信任边界时应置于内网/VPN 或外层 TLS/ACL 之后）。

---

## 8. Gateway 四段式数据面架构

Rover-Gateway 是面向低延迟、热路径无锁化的纯 Netty 异步反向代理：

```mermaid
flowchart LR
    In["GatewayHttpServer\nTLS/SNI + ALPN h2/h1\nHttp2CleartextDetector\n/healthz & /readyz"] --> F1["第 1 段\nRouteMatchFilter\nRadixRouteTree O(L)"]
    F1 --> F2["第 2 段\nRoutePluginFilter（18 编译态）\n+ ext-plugin-pre-req\n+ RateLimitFilter"]
    F2 --> F3["第 3 段\nUpstreamSelectFilter\n灰度 · 隔离 · 主动健康检查\n熔断 · LB"]
    F3 --> F4["第 4 段\nProxyForwardFilter\nW3C traceparent + OTLP\nEventLoopChannelPool / H2 / WS"]
    F4 --> Up["上游服务\nhttp/https · h2/h2c\ngrpc/grpcs · ws/wss"]

    classDef ingress fill:#F8FAFC,stroke:#64748B,color:#0F172A,stroke-width:1.5px;
    classDef stage fill:#EAF4FF,stroke:#2563EB,color:#172554,stroke-width:1.5px;
    classDef up fill:#ECFDF5,stroke:#10B981,color:#064E3B,stroke-width:1.5px;
    class In ingress;
    class F1,F2,F3,F4 stage;
    class Up up;
```

### 8.1 接入层与协议协商（`GatewayHttpServer`）

- **I/O 与线程模型：** 入站 EventLoop 与出站 Channel 共用同一套 Netty I/O（`rover.gateway.server.ioTransport: auto` → Linux 选 **Epoll**，macOS 选 **KQueue**，缺失原生库时退 **NIO**）。`rover.gateway.server.workerThreads` 默认 `0`，自动收敛至 `[2, 16]`，兼顾容器核数密度与低尾延迟。
- **原生 TLS/SNI 与 ALPN：** 开启 `rover.gateway.tls.enabled=true` 后，[`SniCertRegistry`](../rover-gateway-core/src/main/java/com/rover/gateway/core/tls/SniCertRegistry.java) 负责多域名 SNI 匹配与零停机热换证（`reloadTls`），[`GatewayAlpnHandler`](../rover-gateway-core/src/main/java/com/rover/gateway/core/tls/GatewayAlpnHandler.java) 自动协商 `h2` 或 `http/1.1`。
- **明文 HTTP/2（`h2c`）自动识别：** 明文端口挂载 [`Http2CleartextDetector`](../rover-gateway-core/src/main/java/com/rover/gateway/core/server/Http2CleartextDetector.java)，在同一端口自动识别 HTTP/1.1 与 `h2c` prior-knowledge（含明文 gRPC），HTTP/1.1 路径零额外开销。
- **免鉴权 K8s 探针与零每请求定时任务：** `GatewayHttpServerHandler` 在鉴权与过滤器链之前优先响应 `GET /healthz` 与 `GET /readyz`（优雅停机排空期间自动返回 `503 DRAINING`）；[`InboundRequestStall`](../rover-gateway-core/src/main/java/com/rover/gateway/core/server/InboundRequestStall.java) 采用每连接复用 `Watch` 槽位 + 低频后台 Sweeper，热路径零 `ScheduledFuture` 分配。

### 8.2 四段式过滤器流水线

1. **第 1 段 — `RouteMatchFilter`（`MIN+250`）：** 通过压缩前缀树 [`RadixRouteTree`](../rover-gateway-core/src/main/java/com/rover/gateway/core/route/RadixRouteTree.java) 以 $O(L)$ 复杂度完成多维匹配（`hosts`、`methods`、`priority`、`conditions`、精确路径、`:param` 路径参数、`*wildcard` 与前缀），未命中直接返回 `404`。
2. **第 2 段 — `RoutePluginFilter`（`MIN+275`）与 `RateLimitFilter`（`MIN+300`）：**
   - 执行路由热更新时预编译好的不可变 `CompiledPlugin[]` 数组（热路径零 JSON 解析；无插件路由零分配直通）。
   - 内置 18 大插件：`access-log`、`mock-response`、`proxy-cache`、`ip-restriction`、`request-validation`、线性时间 Aho-Corasick 抗 ReDoS `waf`、`cors`、`circuit-breaker`、`fault-injection`、`key-auth`、`jwt-auth`（HS/RS256/ES256 + JWKS/OIDC）、`ext-plugin-pre-req`（Netty TCP/UDS 二进制 RPC 对接 Rust/Python 外部 Runner）、`rate-limit`（本地 GCRA + Redis 集群 Lua，挂载路由时跳过全局限流）、`grpc-transcode`、`header-rewrite`、`response-rewrite`、`response-compress`（`gzip`/`deflate`）与 `traffic-mirror`，并支持 `pluginConfigs` 模板跨路由复用。
   - 用户自定义全局 SPI `Filter` 在 `RateLimitFilter` 之后执行，此时可从按需懒分配的 `GatewayRequestContext` 直接读取命中路由与路径参数。
3. **第 3 段 — `UpstreamSelectFilter`（`MAX-100`）：**
   - 直接读取本地发现缓存（不在热路径同步请求 Nameserver），按 `WeightedTargetRouter` 选择灰度版本，过滤路由代次级隔离实例、结合主动健康检查（[`ActiveHealthChecker`](../rover-gateway-core/src/main/java/com/rover/gateway/core/health/ActiveHealthChecker.java) + [`InstanceHealthTracker`](../rover-gateway-core/src/main/java/com/rover/gateway/core/health/InstanceHealthTracker.java)）与进程内熔断器，最后由 `LoadBalancer` 选点。
   - 若动态发现中的持久实例全部不健康，回退到全量缓存实例继续尝试（可用性优先 fail-open）。
4. **第 4 段 — `ProxyForwardFilter`（`MAX`）与 `HttpProxyClient`：**
   - 传播 W3C `traceparent` / `tracestate`（[`W3cTraceContext`](../rover-gateway-core/src/main/java/com/rover/gateway/core/trace/W3cTraceContext.java) + [`ProxyHeaderSupport`](../rover-gateway-core/src/main/java/com/rover/gateway/core/proxy/ProxyHeaderSupport.java)），采样链路异步投递 [`OtlpTraceExporter`](../rover-gateway-core/src/main/java/com/rover/gateway/core/trace/OtlpTraceExporter.java)，在连接失败且未发包时执行同版本换台重试，并按协议分派：
   - **HTTP/1.1、HTTPS 与 SSE → [`NettyUpstreamClient`](../rover-gateway-core/src/main/java/com/rover/gateway/core/proxy/NettyUpstreamClient.java)：** 与入站共享同一 EventLoop，采用无锁单线程 [`EventLoopChannelPool`](../rover-gateway-core/src/main/java/com/rover/gateway/core/proxy/EventLoopChannelPool.java)、$O(1)$ 时间轮 [`UpstreamTimeoutWheel`](../rover-gateway-core/src/main/java/com/rover/gateway/core/proxy/UpstreamTimeoutWheel.java)、零正则 [`ParsedTarget`](../rover-gateway-core/src/main/java/com/rover/gateway/core/proxy/ParsedTarget.java)、原生出站 TLS/SNI（`OutboundTlsSupport`）、空 Body 一次构造零拷贝快路径与带背压的分块流式转发。SSE（`text/event-stream`）逐块 flush 并受 `proxy.streamIdleTimeoutSeconds` 保护。
   - **HTTP/2（`h2://`、`h2c://`）与 gRPC（`grpc://`、`grpcs://`）→ [`NettyHttp2UpstreamClient`](../rover-gateway-core/src/main/java/com/rover/gateway/core/proxy/NettyHttp2UpstreamClient.java) 与 [`NettyHttp2StreamHandler`](../rover-gateway-core/src/main/java/com/rover/gateway/core/proxy/NettyHttp2StreamHandler.java)：** 按 `(EventLoop, host, port, tls)` 维护单连接多路复用 HTTP/2 通道（支持 ALPN `h2` 与明文 prior-knowledge），完整透传双向流、gRPC 5 字节帧与尾部 `HEADERS`（`grpc-status` / `grpc-message` 与 Trailers-Only 响应）。
   - **WebSocket（`ws://`、`wss://`）→ [`WebSocketProxyClient`](../rover-gateway-core/src/main/java/com/rover/gateway/core/proxy/WebSocketProxyClient.java)：** 在同一端口完成 Upgrade 后使用专属非池化连接双向中继（受单机并发上限控制，原生支持 `wss://` 出站）。
   - **回退路径（`proxy.outbound=jdk`）：** 保留第一代 JDK `HttpClient` 用于回滚对照。

### 8.3 无锁指标体系与热路径工程优化

- **无锁指标与热路径工程优化：** [`FinalResponseWindow`](../rover-gateway-core/src/main/java/com/rover/gateway/core/metrics/FinalResponseWindow.java) 用秒级不可变 `SecondBucket` 切换 + 分片 `LongAdder` + $O(1)$ 位运算分桶取代了原先每请求 `synchronized (slot)` 锁；[`MetricsRegistry`](../rover-gateway-core/src/main/java/com/rover/gateway/core/metrics/MetricsRegistry.java) 的在途计数采用 `LongAdder`，消除多核高并发下的 cache-line 乒乓。
- **企业级子系统与云原生套件：**
  - `com.rover.gateway.core.redis`（`SharedRedisClientRegistry`、`AsyncRedisClient`）：共享 Lettuce `6.3.2.RELEASE` 连接池，统一支撑分布式 `rate-limit`、`proxy-cache` 与集群同步（单机 / TLS `rediss://` / Sentinel / Cluster）。
  - `com.rover.gateway.core.logging`（`AsyncAccessLogWriter`、`FileAccessLogSink`、`HttpAccessLogSink`）：无锁异步结构化 JSONL/HTTP 访问日志引擎（`access-log` 插件）。
  - `com.rover.gateway.core.sync`（`RedisConfigSyncBus`、`PostgresConfigSyncBus`、`PollingConfigSyncBus`）：多节点 Gateway 路由与插件百毫秒级实时同步总线。
  - `com.rover.gateway.core.k8s`（`K8sGatewaySyncAdapter`、`K8sRouteTranslator`）：零三方 SDK 的 Kubernetes `Ingress` 与 Gateway API `HTTPRoute` Watch 适配器。
  - `com.rover.gateway.core.plugin.jwt`（`JwksKeyProvider`、`JwtSignatureVerifier`、`JwtTokenCodec`）：RS256/ES256 非对称验签与 JWKS/OIDC 自动密钥轮转。
- 可执行 fat jar 内置默认 `INFO` 级别 `logback.xml`（`io.netty` 与 `com.zaxxer.hikari` 设为 `WARN`）。完整 Docker 4C/4G Linux Epoll 实测数据（Wave 2 & Phase 3：0 插件 **59.6k QPS** / 7+1 插件 WAF+JWT+W3C **54.4k** / BoringSSL TLS 1.3 **45.9k** / `h2c://` **55.4k** / `grpc://` **49.8k** / 1 MiB 流式 GET **6.50 GiB/s** 对比 Nginx）见 [`PERFORMANCE_BENCHMARK.zh-CN.md`](./PERFORMANCE_BENCHMARK.zh-CN.md)。

---

## 9. 模块依赖

仓库包含 **10 个 Maven 子模块**（连同根父 POM 共 11 个 `pom.xml`）及独立的多语言工具链目录（`roverctl/`、`ext-runners/`、`clients/`）。`A → B` 表示 **B 依赖 A**。

```mermaid
flowchart TB
    CM["rover-common"]

    CM --> NC["rover-nameserver-client"]
    CM --> NK["rover-nameserver-core"]
    CM --> GC["rover-gateway-core"]

    NC --> ST["rover-nameserver-starter"]
    NC --> GC
    NK --> NS["rover-nameserver-bootstrap"]
    GC --> GB["rover-gateway-bootstrap"]
    GC --> NA["rover-gateway-adapter-nacos"]
    ST --> DM["rover-gateway-test/backend"]
    CM --> AD["rover-admin"]

    classDef shared fill:#F8FAFC,stroke:#64748B,color:#0F172A,stroke-width:2px;
    classDef core fill:#EAF4FF,stroke:#2563EB,color:#172554;stroke-width:1.5px;
    classDef app fill:#ECFDF5,stroke:#10B981,color:#064E3B;stroke-width:1.5px;
    classDef experimental fill:#FFF7ED,stroke:#F97316,color:#7C2D12;stroke-width:1.5px;
    class CM shared;
    class NC,NK,GC core;
    class ST,NS,GB,DM,AD app;
    class NA experimental;
```

约定：

- `rover-common` 保存共享契约、SPI 接口（`RoutePluginFactory`、`Filter`、`LoadBalancer`）、协议原语、统一多库层（`com.rover.common.db`）、落盘记录库与 `Checks`。
- `*-core` 模块保存核心业务逻辑；`*-bootstrap` 模块与 `rover-admin` 均产出可执行 `target/app.jar`（`rover-admin/target/app.jar` 瘦身后 **53 MB**，`-61.3%`）。
- `rover-admin` 通过 HTTP 调用管理 API，编译时不依赖 Nameserver 或 Gateway core 模块，并直接承载数据库主备 HA 分布式租约（`com.rover.admin.cluster.JdbcDistributedLeaseManager`、`ClusterLeaseProperties`、`/api/cluster/lease`）。
- Admin 安全链：`AdminSecurityConfiguration` 配置安全响应头与 `SecurityFilterChain`，`LoginRateLimiter` 在 `UsernamePasswordAuthenticationFilter` 之前拦截暴力登录，`AdminAuthController` 提供登录态查询与自助改密（含 Session ID 轮换），`AdminSecurityFilters` / `AdminSecurityService` 负责实时 RBAC 鉴权（`READ` / `MANAGE_SYSTEM`）与优雅停机停写守卫。
- `rover-gateway-adapter-nacos` 为可选 Nacos 服务发现适配器，通过 Maven `nacos` profile 启用。
- 非 Maven 配套工具链与部署套件：[`roverctl/`](./ROVERCTL.zh-CN.md)（Rust CLI）、[`ext-runners/`](../ext-runners/README.md)（Rust & Python 外部路由插件 Runner）、[`clients/`](../clients/README.md)（Python / Node.js / Go 零依赖 SDK）、[`examples/http-registration/`](../examples/http-registration/README.md)、[`deploy/helm/README.md`](../deploy/helm/README.md)（Kubernetes Helm v2 Chart）、[`deploy/observability/README.md`](../deploy/observability/README.md)（Grafana + Prometheus 可观测套件）与 [`site/index.html`](../site/index.html)（静态产品官网）。

---

## 10. 扩展点

| 扩展 | 作用域与机制 |
| :--- | :--- |
| **`RoutePluginFactory` SPI（推荐）** | 路由级插件 JAR（热更新时预编译为不可变 `CompiledPlugin[]`；支持 `pluginConfigs` 模板与 Admin 可视化编排），见 [`ROUTE_PLUGINS.zh-CN.md`](./ROUTE_PLUGINS.zh-CN.md) |
| **外部插件 Runner（`ext-plugin-pre-req`）** | 进程外 Rust / Python 路由插件，通过二进制 RPC 交互（[`ext-runners/`](../ext-runners/README.md)） |
| **全局 `Filter` 插件 JAR** | 自定义全局请求流水线，组装 `FilterChain` 时加载 |
| **`LoadBalancer` 插件 JAR** | 自定义上游选择策略，在 `UpstreamSelectFilter` 阶段调用 |
| **`ServiceDiscovery` 源码适配层** | 接入外部发现源（如 `rover-gateway-adapter-nacos`） |
| **Registration 传输源码适配层** | 在 Nameserver 侧扩展新线协议，同时保留 `RegistrationService` 语义 |

Java 插件 JAR 当前不提供持续监听目录的热加载 watcher，替换 JAR 后需重建对应运行时对象或重启 Gateway 使其可预测地生效。

二开边界与验证命令见[插件开发与接入](./plugin-development.zh-CN.md)与[二次开发指南](./development-guide.zh-CN.md)。
