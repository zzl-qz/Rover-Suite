# Rover Gateway 路由级插件（Route-Level Plugins）使用指南

Rover Gateway 提供 **APISIX 风格的路由级声明式插件体系**：按路由按需挂载异步结构化访问日志、WAF 安全防护（含请求体扫描与自定义规则）、RS256/ES256/JWKS/OIDC 鉴权、本地与 Lettuce Redis 分布式限流、代理缓存、请求入参 Schema 校验、路由级熔断、流式响应压缩、HTTP/JSON→gRPC 转码、IP 黑白名单、CORS、非阻塞故障注入、异步影子流量镜像、请求/响应改写、Mock 挡板及跨语言外部插件，支持可复用模板（`pluginConfigs`）、Admin 控制台可视化编排、管理口原子热更新与版本回滚、Java 一行 Lambda 注册、`plugins/` 外挂 JAR 以及 Rust / Python 外部 Runner 扩展。

- **零额外热路径开销**：所有插件配置在启动或热更新时预编译为不可变的 `CompiledPlugin[]` 快照（Aho-Corasick 自动机、JSON Schema 规则树、正则表达式、CIDR 掩码、HMAC/RSA/EC 公钥、响应头指令全部提前编译）；未配置插件的路由直接零分配短路放行。
- **原子热更新与一键回滚**：通过 `/_manage/routes/plugins` 热更新路由插件时复用乐观锁（`revision`）、幂等回执（`operationId`）与落盘前预编译校验——任何配置错误都会直接拒绝，绝不污染在线流量，且支持随时通过 `/_manage/routes/rollback` 恢复上一版本。
- **内置 18 个企业级核心插件**：开箱即用，覆盖安全防护、非对称鉴权、分布式限流与缓存、入参校验与熔断、流式压缩与 gRPC 转码、异步访问日志、混沌演练、流量镜像与跨语言扩展（底层分布式 Redis 插件统一采用共享连接池 `io.lettuce:lettuce-core:6.3.2.RELEASE`，支持单机、TLS `rediss://`、Sentinel 与 Cluster）。

---

## 执行位置与优先级约定

路由级插件由内置过滤器 `RoutePluginFilter`（`order = Integer.MIN_VALUE + 275`）统一调度，位于路由匹配之后、上游选点之前：

```text
RouteMatchFilter (MIN+250)          确定命中的 RouteConfig（未命中直接 404）
  ▼
RoutePluginFilter (MIN+275)         按 priority 升序执行本路由已编译的 CompiledPlugin[]
  │                                 （无插件时零分配直通；短路插件直接写回响应并终止链路）
  ▼
RateLimitFilter (MIN+300)           全局本地限流（若本路由已启用路由级 rate-limit 插件则自动跳过，避免双重扣减）
  ▼
UpstreamSelectFilter (MAX-100)      灰度选版本 → 服务发现 → 隔离 → 熔断 → LB 选点
  ▼
ProxyForwardFilter (MAX)            应用改写后的 URI / 请求头转发上游，并在刷回客户端前应用响应头改写指令
```

**通用元配置字段**（每个插件参数块均支持）：

| 字段 | 类型 | 说明 |
| :--- | :--- | :--- |
| `_priority` | 整数（`int`） | 覆盖该插件的默认执行优先级，**数值越小越先执行**；同优先级按插件名字典序稳定排序。 |
| `_disabled` | 布尔（`true`/`false`） | 设为 `true` 时在编译阶段跳过该插件。适合**一键止血**或关闭从 `pluginConfigId` 继承的某个模板插件，无需删除配置。 |

> **提示**：无额外参数、完全使用默认值的插件在 YAML 中请显式写成空映射 `{}`（例如 `cors: {}`），不能留空（`null` 会在启动校验时报错）。

---

## 3 分钟上手：6 种接入与管理方式

### 方式一：YAML 零代码配置（推荐，支持模板复用与路由覆盖）

在 `config/rover-gateway.yml` 中通过 `rover.gateway.pluginConfigs` 定义可复用插件组合，然后在路由中用 `pluginConfigId` 引用并用 `plugins` 叠加或覆盖（合并规则：**路由内联 `plugins` 覆盖模板中同名插件**）：

```yaml
rover:
  gateway:
    # 1. 可复用插件模板（多个路由共享同一套基线策略）
    pluginConfigs:
      public-api-base:
        cors:
          allowOrigins: ["https://app.example.com"]
          allowCredentials: true
        rate-limit:
          algorithm: token_bucket
          key: ip
          permitsPerSecond: 200
          burst: 400
        response-rewrite:
          set:
            X-Content-Type-Options: "nosniff"
          remove:
            - "X-Powered-By"

    # 2. 按路由挂载与定制
    routes:
      - id: order-api
        businessPrefix: /api/orders
        targets:
          - serviceName: order-service
            weight: 100
        pluginConfigId: public-api-base   # 启动时强校验：引用不存在的组合 ID 会立即报错
        plugins:
          jwt-auth:
            _priority: 180                # 提前到默认 210 之前执行
            algorithm: HS256
            secret: "replace-with-32-char-production-secret"
            subjectHeader: "X-User-Id"
          header-rewrite:
            set:
              X-Gateway-Route: "order-api"
            remove:
              - "X-Internal-Debug"
          cors:
            _disabled: true               # 一键关闭从模板继承的 cors，保留其他模板插件
```

完整生产样例见 [`deploy/production/rover-gateway.example.yml`](../deploy/production/rover-gateway.example.yml)。

---

### 方式二：HTTP 管理口动态热更新与回滚（零重启）

所有写接口均支持通过 `X-Rover-Admin-Token` 携带管理口令牌（当配置了 `rover.gateway.adminToken` 时必填）。

#### 1. 查看已注册插件清单、当前模板与各路由生效插件

```bash
curl -sS http://127.0.0.1:80/_manage/plugins \
  -H "X-Rover-Admin-Token: $ROVER_ADMIN_TOKEN"
```

#### 2. 单条路由插件原子热更新（`PUT /_manage/routes/plugins`）

先通过 `GET /_manage/routes` 获取当前 `revision`（例如 `3`），再提交带幂等 `operationId` 的热更新请求：

```bash
curl -sS -X PUT http://127.0.0.1:80/_manage/routes/plugins \
  -H "Content-Type: application/json" \
  -H "X-Rover-Admin-Token: $ROVER_ADMIN_TOKEN" \
  -d '{
    "routeId": "order-api",
    "revision": 3,
    "operationId": "op-enable-order-ratelimit-20261216-01",
    "pluginConfigId": "public-api-base",
    "plugins": {
      "key-auth": {
        "header": "X-API-Key",
        "keys": { "prod-key-01": "partner-a" },
        "hideCredentials": true
      },
      "rate-limit": {
        "_priority": 260,
        "algorithm": "sliding_window",
        "key": "header:X-Consumer-Id",
        "limit": 500,
        "windowSeconds": 60
      }
    }
  }'
```

> 若想紧急止血停用某个插件，只需把该插件配置里的 `"_disabled": true` 热推上去即可；也可以用 `PATCH /_manage/routes/plugins`。

#### 3. 查看与热更新可复用插件模板（`GET` / `PUT /_manage/plugin-configs`）

```bash
# 查看当前全部命名插件模板
curl -sS http://127.0.0.1:80/_manage/plugin-configs \
  -H "X-Rover-Admin-Token: $ROVER_ADMIN_TOKEN"

# 原子热更新模板（支持 `{"pluginConfigs": {...}}` 包装格式或直接传模板映射；会自动用新模板重新预编译所有路由，任一路由校验失败则整批拒绝、零影响在线流量）
curl -sS -X PUT http://127.0.0.1:80/_manage/plugin-configs \
  -H "Content-Type: application/json" \
  -H "X-Rover-Admin-Token: $ROVER_ADMIN_TOKEN" \
  -d '{
    "pluginConfigs": {
      "public-api-base": {
        "cors": { "allowOrigins": ["https://app.example.com"], "allowCredentials": true },
        "rate-limit": { "algorithm": "token_bucket", "key": "ip", "permitsPerSecond": 300, "burst": 600 }
      }
    }
  }'
```

#### 4. 一键回滚到历史版本（`POST /_manage/routes/rollback`）

假设热更新后版本推进到 `4`，发现策略过严需要秒级回退到版本 `3`：

```bash
curl -sS -X POST http://127.0.0.1:80/_manage/routes/rollback \
  -H "Content-Type: application/json" \
  -H "X-Rover-Admin-Token: $ROVER_ADMIN_TOKEN" \
  -d '{
    "revision": 4,
    "toRevision": 3,
    "operationId": "op-rollback-order-plugins-20261216-01"
  }'
```

---

### 方式三：1 行 Java Lambda 编程注册（嵌入式网关 / 集成测试）

在 Java 中通过 `GatewayHttpServer.builder()` 直接注册自定义路由插件，无需写工厂样板类或 SPI 文件：

```java
GatewayHttpServer server = GatewayHttpServer.builder(8080)
        .routes(routes)
        .pluginConfigs(pluginConfigs)
        .registerPlugin("tenant-tag", 220, config -> {
            String tag = PluginConfigReader.requiredString(config, "tag");
            return (ctx, chain) -> {
                ctx.setRequestHeader("X-Tenant-Tag", tag);
                return chain.doFilter(ctx);
            };
        })
        .build();
```

也可以传入完整的 `RoutePluginFactory` 实例（`registerPlugin(factory)`），或使用 `RoutePluginFactory.stateless("name", priority, (ctx, chain) -> ...)` 注册无状态共享插件。

---

### 方式四：Java SPI / `plugins/` 外挂 JAR 零侵入扩展

当需要将业务插件独立发布、不改网关主仓库代码时，新建一个只依赖 `rover-common`（`<scope>provided</scope>`）的 Maven 模块，实现 `RoutePluginFactory` 并把 JAR 放入 Gateway 的 `plugins/` 目录即可自动发现。

#### 1. 实现插件工厂（约 20 行）

```java
package com.example.rover.plugin;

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
        String requiredTenant = PluginConfigReader.requiredString(config, "tenant");
        return (ctx, chain) -> {
            if (!requiredTenant.equals(ctx.requestHeader("X-Tenant-Id"))) {
                ctx.reject(403, "Tenant mismatch");
                return CompletableFuture.completedFuture(null);
            }
            return chain.doFilter(ctx);
        };
    }
}
```

#### 2. 注册标准 SPI 文件

在插件 JAR 的 `src/main/resources/META-INF/services/com.rover.common.spi.plugin.RoutePluginFactory` 中写入全限定类名：

```text
com.example.rover.plugin.TenantGuardPluginFactory
```

打包后将 JAR 放入网关运行目录的 `plugins/`（由 `rover.gateway.filters.pluginDir` 指定），重启网关后即可在 YAML 或 `/_manage/routes/plugins` 中按 `"tenant-guard"` 引用该插件，并通过 `GET /_manage/plugins` 看到其元数据。

> **开发最佳实践**：配置解析、正则编译、密钥初始化务必全部放在 `create(Map<String, Object> config)` 中完成；`RoutePlugin.execute(ctx, chain)` 位于高并发数据面热路径，应保持无锁、非阻塞且尽量零对象分配。如插件持有定时任务或连接池，请重写 `RoutePlugin.close()` 释放资源——热更新切换与网关停机时引擎会自动调用。

---

### 方式五：Admin 控制台可视化编排与模板中心

启动 `rover-admin` 后，可在左侧导航直接完成无手写 JSON 负担的插件治理：

- **插件中心（`plugins`）**：按 `BUILTIN` / `SPI` / 全部筛选查看全部已注册插件、默认优先级与已挂载路由统计，并可视化增删改可复用模板（`pluginConfigs`）。
- **路由插件抽屉（`routes`）**：点击任意路由的「插件」入口，一键插入 **18 大内置插件**的标准预设（含 `jwt-auth` RS256/JWKS/OIDC、`rate-limit` Lettuce Redis 集群限流、`waf` 请求体与自定义规则等），支持前端 JSON 语法实时校验、`_disabled` 紧急开关、`_priority` 覆写及 `409` 乐观锁版本冲突自动刷新。

---

### 方式六：Rust / Python 多语言外部插件 Runner（`ext-plugin-pre-req`）

若团队希望使用 **Rust** 或 **Python** 编写业务网关插件（无需写 Java），可通过内置插件 `ext-plugin-pre-req` 基于轻量二进制 RPC 协议（支持 TCP `tcp://127.0.0.1:19900` 或原生 Unix Domain Socket `unix:///tmp/rover-ext.sock`）对接独立外部插件进程。客户端已迁移至 **Netty EventLoop 非阻塞连接池**（原生支持 Linux `EpollDomainSocketChannel` 与 macOS `KQueueDomainSocketChannel`）：

- **零依赖 Rust Runner**：位于 [`ext-runners/rust-runner/`](../ext-runners/rust-runner/)（纯 Rust 标准库，无三方 crate，编译快、内存占用极低；宿主机 macOS 原生 KQueue UDS 实测 **54.9k QPS / P99 1.45 ms**）。
- **零依赖 Python Runner**：位于 [`ext-runners/python-runner/`](../ext-runners/python-runner/)（纯 Python 3 标准库，含 `rover_runner.py` 与 `example_plugins.py` 示例插件；Docker 4C/4G Epoll TCP 稳态实测 **28.0k QPS / 0 错误**）。
- **协议与启动说明**：详见 [`ext-runners/README.md`](../ext-runners/README.md)。支持请求头增删改、URI 改写、直接短路响应、连接池复用以及 `allowDegradation: true` 故障降级放行。

---

## 内置 18 大插件速查表（按默认执行优先级升序）

| 插件名（`name`） | 默认优先级 | 核心配置项 | 行为说明 | 性能与安全特性 |
| :--- | :---: | :--- | :--- | :--- |
| **`access-log`** | `10` | `sink`(`stdout`/`file`/`http`), `filePath`, `maxFileSizeMb`(100), `maxBackups`(5), `httpEndpoint`, `format`(`ndjson`/`otlp`), `httpHeaders`, `httpTimeoutMs`(3000), `batchSize`(256), `flushIntervalMs`(200), `maxQueueSize`(16384), `alwaysLogErrors`(true), `slowThresholdMs`(1000), `sampleRate`(1.0), `includeHeaders`, `redactHeaders`, `includeDefaultRedactions`(true), `redactedValue`(`"[REDACTED]"`) | 无锁有界队列异步输出结构化 JSON 访问日志（支持文件滚动、NDJSON/OTLP HTTP 推送与错误/慢请求兜底采样） | 热路径仅入队不阻塞 I/O；默认自动脱敏 `Authorization`/`Cookie`/`X-API-Key`；Docker 4C/4G 实测 211 万条 `dropped=0` |
| **`mock-response`** | `50` | `status`(200), `contentType`(`application/json; charset=UTF-8`), `body`(`""`), `headers` | 直接写回静态响应并短路，不请求上游；适合维护公告、联调挡板与灰度降级 | 编译期冻结状态/头/响应体；热路径零解析、零上游连接 |
| **`proxy-cache`** | `80` | `store`(`memory`/`redis`), `ttlSeconds`(30), `maxEntries`(1024), `maxBodyBytes`(262144), `cacheStatuses`(`[200,301,302,404]`), `redisUri`, `redisHost`, `redisPort`, `redisUsername`, `redisPassword`, `redisDatabase`, `redisTls`, `redisSentinelMasterId`, `redisClusterNodes`, `redisTimeoutMs`, `redisPoolSize`, `redisKeyPrefix`(`rover:cache:`) | 缓存幂等 `GET`/`HEAD` 上游响应，写入 `X-Cache-Status: HIT / MISS` 并遵守 `Cache-Control` 语义；支持单机内存 LRU 或多节点共享 Lettuce Redis 缓存 | 内存命中较直连提升 `+9.4% QPS / -24.3% CPU`（44.5k QPS）；真 Docker Redis 命中 39.5k QPS；基于 `io.lettuce:lettuce-core:6.3.2.RELEASE` 共享连接池 |
| **`ip-restriction`** | `100` | `whitelist`, `blacklist`（至少配置其一）, `status`(403), `message` | 黑名单优先拒绝，再校验白名单；支持 IPv4、IPv6 及 IPv4-mapped IPv6（`::ffff:x.x.x.x`） | 编译期将 IPv4 CIDR 预编译为 `int` 掩码、IPv6 为 `byte[16]` + 前缀长度，热路径纯位运算 |
| **`request-validation`** | `115` | `requiredHeaders`, `requiredQueryParams`, `queryPatterns`, `bodySchema`（递归 JSON Schema：`type`/`required`/`properties`/`items`/`minLength`/`maxLength`/`pattern`/`minimum`/`maximum`/`enum` 等）, `maxBodyBytes`(65536), `status`(400) | 编译期预编译必填头/参数、Query 正则与递归 JSON Schema 树；违例立即短路返回结构化 JSON 违例清单 | 经 `InboundBodyPipe.inspectBytes()` 非破坏性有界收集，在默认 `dispatchOnEventLoop: false` 与 `true` 下均完整支持流式 HTTP/1.1 请求体 |
| **`waf`** | `120` | `mode`(`block`/`log`), `rulesets`(`sqli`/`xss`/`path-traversal`/`cmd-injection`/`ssrf`/`scanner`), `customKeywords`, `customRules`(`[{id, category, pattern}]`), `inspectPath`, `inspectQuery`, `inspectHeaders`, `inspectBody`(false), `maxBodyInspectBytes`(65536), `maxInspectChars`(4096), `status`(403), `message` | 线性时间扫描路径、Query、敏感请求头及可选请求体（`inspectBody: true`），支持自定义命名规则集 `customRules`；`block` 拦截，`log` 观测放行 | 编译期构建紧凑 `char[]` **Aho-Corasick DFA 自动机**，严格 `O(n)` 线性扫描免疫 ReDoS；开启 `inspectBody` 时通过 `InboundBodyPipe` 兼容流式请求体 |
| **`cors`** | `150` | `allowOrigins`(`["*"]`), `allowMethods`, `allowHeaders`(`"*"`), `exposeHeaders`, `allowCredentials`(false), `maxAgeSeconds`(3600) | 无 `Origin` 头直接放行；`OPTIONS` 预检短路返回 `204`；普通请求注册响应头操作 | 编译期预构建 `ResponseHeaderOp`；`allowCredentials=true` 配合 `*` 时安全回显请求 `Origin` 并补 `Vary: Origin` |
| **`circuit-breaker`** | `170` | `windowSeconds`(10), `minRequests`(20), `errorRateThreshold`(0.5), `slowCallMs`(2000), `slowCallRateThreshold`(0.8), `openDurationSeconds`(15), `halfOpenMaxCalls`(3), `fallbackStatus`(503), `fallbackBody`(`{"error":"circuit_open"}`), `fallbackContentType`(`application/json; charset=UTF-8`) | 路由级滑动时间窗熔断器，支持错误率与慢调用率双阈值触发 `CLOSED → OPEN → HALF_OPEN → CLOSED` 自动恢复，打开时短路返回 `X-Circuit-Breaker: OPEN` | 无锁滑动窗口计数，精准隔离故障路由而不影响其他健康业务 |
| **`fault-injection`** | `180` | `delay`(`durationMillis`, `percentage`), `abort`(`status`, `body`, `contentType`, `headers`, `percentage`), `headerMatch`, `vars` | 按条件与比例向匹配流量注入延迟或中止响应，用于全链路混沌演练与容错验证 | 延迟调度直接复用 Netty `ChannelHandlerContext.executor().schedule(...)`，**严禁 `Thread.sleep`**，零阻塞且保持 EventLoop 亲和 |
| **`key-auth`** | `200` | `header`(`X-API-Key`), `query`, `keys`（`List` 或 `key -> consumerId` Map）, `hideCredentials`(true), `consumerHeader`(`X-Consumer-Id`), `status`(401), `message` | 从请求头或可选 query 参数提取 API Key 鉴权；通过后写入 `rover.plugin.consumer` 属性及可选透传头 | 编译期预编码 `byte[][]`；使用常量时间 `MessageDigest.isEqual` 防止时序侧信道攻击 |
| **`jwt-auth`** | `210` | `algorithm`(`HS256`/`HS384`/`HS512`/`RS256`/`ES256`), `secret`(HMAC), `publicKey`(PEM), `jwks`(内联), `jwksUri`, `oidcIssuer`, `jwksRefreshSeconds`(300), `jwksMinUnknownKidRefreshSeconds`(15), `jwksTimeoutMs`(3000), `header`(`Authorization`), `prefix`(`"Bearer "`), `issuer`, `audience`, `clockSkewSeconds`(30), `requireExp`(true), `subjectHeader`, `hideCredentials`(false), `status`(401), `message` | 支持对称 HMAC 与非对称 **RS256 / ES256（P-256）**、静态 PEM 公钥、内联/远程 JWKS 及 OIDC 自动发现（`/.well-known/openid-configuration`），遇到未知 `kid` 时带防风暴冷却自动刷新密钥 | 拒绝 `alg: none` 与公钥混淆攻击；内置 4,096 槽位已验签名缓存（Docker 4C/4G 实测 RS256 热缓存 100% 命中 **43.1k QPS**，冷请求 0% 命中纯 RSA-2048 验签 **36.4k QPS**） |
| **`ext-plugin-pre-req`** | `250` | `socket`(`tcp://...` 或 `unix://...`), `conf`（外部插件名与配置列表）, `timeoutMillis`(500), `poolSize`(8), `allowDegradation`(false) | 将请求上下文经二进制长度前缀 RPC（RVRP v1）转发至外部 Rust/Python Runner 执行，支持改写头/URI 或直接短路 | Netty EventLoop 非阻塞 TCP/原生 UDS 连接池 + 超时保护；支持失败降级（`allowDegradation`），隔离多语言插件故障 |
| **`rate-limit`** | `300` | `policy`(`local`/`redis`), `algorithm`(`token_bucket`/`sliding_window`), `key`(`route`/`ip`/`path`/`header:<Name>`), `permitsPerSecond`(100), `burst`(200), `limit`(100), `windowSeconds`(1), `redisUri`, `redisHost`, `redisPort`, `redisUsername`, `redisPassword`, `redisDatabase`, `redisTls`, `redisSentinelMasterId`, `redisClusterNodes`, `redisTimeoutMs`, `redisPoolSize`, `redisKeyPrefix`(`rover:rl:`), `fallbackToLocal`(true), `failOpen`(false), `status`(429), `message` | 支持本地无锁 GCRA/滑窗与 **Lettuce Redis 分布式集群限流**（Lua 原子脚本 + `EVALSHA`/`NOSCRIPT` 自动重载），Redis 断连时自动降级本地限流（0 个 500）并在恢复后切回共享配额；命中本插件的路由自动跳过全局 `RateLimitFilter` | 底层共享 `io.lettuce:lettuce-core:6.3.2.RELEASE`（支持单机、TLS `rediss://`、Sentinel、Cluster）；Docker 4C/4G 实测本地 **46.4k QPS**、Redis Lua **33.8k QPS**（P50 仅 `+0.27 ms`） |
| **`grpc-transcode`** | `390` | `service`(必填), `method`(必填), `timeoutMs`(0), `contentType`(`application/grpc+json`), `maxBodyBytes`(1048576) | 将入站 HTTP/1.1 JSON 请求封装为 5 字节 gRPC 长度前缀帧转发至 HTTP/2 gRPC 上游（`/service/method`），并将上游 `grpc-status` 自动映射为 HTTP 状态码（如 `0→200`、`5→404`） | 经 `InboundBodyPipe.replaceBody()` 透明兼容 `dispatchOnEventLoop: false/true` 与流式 HTTP/1.1 请求体 |
| **`header-rewrite`** | `400` | `set`, `add`, `remove`, `uriPrefix`(`[from, to]` 或 `{from, to}`), `regexUri`(`[pattern, replacement]`) | 转发上游前批量修改请求头或重写上游请求 URI | 编译期将规则压平为不可变数组并预编译 `Pattern`，热路径零 `Map` 迭代与正则编译 |
| **`response-rewrite`** | `450` | `set`, `add`, `remove` | 登记响应头操作，在代理层向上游响应刷回客户端前按序生效 | 编译期预构建 `ResponseHeaderOp[]`；编译期与代理层双重拦截 `Content-Length`/`Transfer-Encoding`，防止破坏 HTTP 分帧 |
| **`response-compress`** | `460` | `level`(6, `1..9`), `minLength`(1024), `contentTypes`(默认 JSON/text/JS/XML/SVG), `encodings`(`["gzip", "deflate"]`) | 按客户端 `Accept-Encoding` 协商（含 `q` 权重）对上游响应进行流式压缩并自动补齐 `Content-Encoding` 与 `Vary: Accept-Encoding`；自动跳过小于 `minLength`、已压缩及 `text/event-stream`（SSE）响应 | **明确仅支持 `gzip` 与 `deflate`（不含 `brotli`/`zstd`）**；Docker 4C/4G 实测 6KB JSON 压缩率 **89.38%（9.42×）**、稳态 **30.4k QPS** |
| **`traffic-mirror`** | `480` | `host`(必填), `sampleRatio`(1.0), `timeoutMillis`(1000), `maxInflight`(64), `pathPrefix`, `mirrorHeader` | 按采样比例将主流量异步复制至影子集群做回归压测，主链路零等待直通 | `Semaphore(maxInflight)` 硬限流超限即丢弃、`HttpClient.sendAsync` 零缓冲丢弃影子响应体，严格保证主链路零影响 |

---

## 新增与升级插件 YAML 配置示例

### 1. `access-log`（异步结构化 JSON 访问日志）

```yaml
plugins:
  access-log:
    sink: file
    filePath: /var/log/rover/access.jsonl
    maxFileSizeMb: 100
    maxBackups: 5
    batchSize: 512
    flushIntervalMs: 200
    maxQueueSize: 65536
    alwaysLogErrors: true
    slowThresholdMs: 500
    sampleRate: 1.0
    includeHeaders: ["X-Request-Id", "Authorization"]
    redactHeaders: ["X-Internal-Secret"]   # 默认已含 Authorization / Cookie / X-API-Key
```

### 2. `jwt-auth`（RS256/ES256 非对称验签 + OIDC / JWKS 自动轮转）

```yaml
plugins:
  jwt-auth:
    algorithm: RS256                       # 支持 HS256/HS384/HS512/RS256/ES256
    oidcIssuer: "https://idp.example.com"  # 或直接指定 jwksUri / publicKey(PEM) / jwks
    issuer: "https://idp.example.com"
    audience: "rover-api"
    jwksRefreshSeconds: 300
    jwksMinUnknownKidRefreshSeconds: 15
    subjectHeader: "X-Auth-Subject"
    hideCredentials: true
```

### 3. `rate-limit`（Lettuce Redis 分布式限流 + 故障自动降级本地）

> 底层统一使用共享连接池 `io.lettuce:lettuce-core:6.3.2.RELEASE`，除单机 `redisHost`/`redisPort` 外，同样支持 `redisUri`（含 TLS `rediss://`）、`redisTls: true`、Sentinel（`redisSentinelMasterId`）及 Cluster（`redisClusterNodes`）。

```yaml
plugins:
  rate-limit:
    policy: redis                          # local | redis
    algorithm: sliding_window              # token_bucket | sliding_window
    key: ip                                # route | ip | path | header:<Name>
    limit: 1000
    windowSeconds: 60
    redisUri: "rediss://redis.internal:6379/0"
    redisPassword: "${ROVER_REDIS_PASSWORD}"
    redisTimeoutMs: 500
    redisPoolSize: 8
    redisKeyPrefix: "rover:rl:"
    fallbackToLocal: true                  # Redis 断连自动降级本地无锁 GCRA，0 个 500
    failOpen: false
```

### 4. `proxy-cache`（内存 / 共享 Lettuce Redis 代理缓存）

```yaml
plugins:
  proxy-cache:
    store: redis                           # memory | redis
    ttlSeconds: 60
    maxBodyBytes: 262144
    cacheStatuses: [200, 301, 302]
    redisHost: "redis.internal"
    redisPort: 6379
    redisPassword: "${ROVER_REDIS_PASSWORD}"
    redisKeyPrefix: "rover:cache:"
```

### 5. `request-validation` + `waf`（流式请求体 Schema 校验 + 请求体 WAF 与自定义规则）

```yaml
plugins:
  request-validation:
    requiredHeaders: ["X-Client-Id"]
    requiredQueryParams: ["version"]
    queryPatterns:
      version: "^v[0-9]+$"
    maxBodyBytes: 65536
    bodySchema:
      type: object
      required: ["name", "age"]
      properties:
        name: { type: string, minLength: 2, maxLength: 64 }
        age: { type: integer, minimum: 18, maximum: 120 }
  waf:
    mode: block
    rulesets: ["sqli", "xss", "path-traversal", "cmd-injection", "ssrf"]
    inspectBody: true
    maxBodyInspectBytes: 65536
    customRules:
      - id: "corp-ban-01"
        category: "custom"
        pattern: "forbidden_keyword"
```

### 6. `circuit-breaker`（路由级滑动窗口熔断）

```yaml
plugins:
  circuit-breaker:
    windowSeconds: 10
    minRequests: 20
    errorRateThreshold: 0.5
    slowCallMs: 2000
    slowCallRateThreshold: 0.8
    openDurationSeconds: 15
    halfOpenMaxCalls: 3
    fallbackStatus: 503
    fallbackBody: '{"error":"circuit_open"}'
```

### 7. `response-compress`（流式 `gzip` / `deflate` 压缩）

```yaml
plugins:
  response-compress:
    level: 6                               # 1..9
    minLength: 1024                        # 小于此字节自动跳过
    encodings: ["gzip", "deflate"]         # 仅支持 gzip / deflate（不含 brotli / zstd）
    contentTypes: ["application/json", "text/*", "application/javascript"]
```

### 8. `grpc-transcode`（HTTP/1.1 JSON → HTTP/2 gRPC 转码）

```yaml
routes:
  - id: greeter-transcode
    businessPrefix: /v1/greet
    targetUrl: h2c://127.0.0.1:9090
    plugins:
      grpc-transcode:
        service: demo.Greeter
        method: SayHello
        timeoutMs: 3000
```

---

## 常见问题

1. **为什么启动时报错 `pluginConfigId 未定义`？**  
   `GatewayConfigValidator` 在启动期会强校验每条路由的 `pluginConfigId` 是否存在于 `rover.gateway.pluginConfigs`，避免拼写错误带病上线。请核对组合 ID 拼写。
2. **为什么路由配了 `rate-limit` 插件后，全局 `rover.gateway.rateLimit` 还会不会生效？**  
   不会双重限流。当请求命中的路由存在处于启用状态的 `rate-limit` 插件时，`RateLimitFilter` 会自动跳过该请求的全局限流判断；未配置路由级 `rate-limit` 的路由仍受全局限流保护。
3. **路由级插件和全局 `Filter` SPI 有什么区别？**  
   全局 `Filter` SPI（见 [`plugin-development.zh-CN.md`](./plugin-development.zh-CN.md)）作用于全部请求、按 JVM 类装配且变更需重启；路由级 `RoutePlugin` 按路由精准编排、支持 `pluginConfigs` 模板复用与 `/_manage/routes/plugins` 热更新/回滚，日常业务治理优先选用路由级插件。
