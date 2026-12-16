# Rover Gateway 路由级插件（Route-Level Plugins）使用指南

Rover Gateway 提供 **APISIX 风格的路由级声明式插件体系**：按路由按需挂载鉴权、限流、IP 黑白名单、CORS、请求/响应改写与 Mock 挡板，支持可复用模板（`pluginConfigs`）、管理口原子热更新与版本回滚、Java 一行 Lambda 注册及 `plugins/` 外挂 JAR 扩展。

- **零额外热路径开销**：所有插件配置在启动或热更新时预编译为不可变的 `CompiledPlugin[]` 快照（正则表达式、CIDR 掩码、HMAC 密钥、响应头指令全部提前编译）；未配置插件的路由直接零分配短路放行。
- **原子热更新与一键回滚**：通过 `/_manage/routes/plugins` 热更新路由插件时复用乐观锁（`revision`）、幂等回执（`operationId`）与落盘前预编译校验——任何配置错误都会直接拒绝，绝不污染在线流量，且支持随时通过 `/_manage/routes/rollback` 恢复上一版本。
- **内置 8 个零三方依赖核心插件**：开箱即用，无需引入任何额外 JAR。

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

## 3 分钟上手：4 种接入方式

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

## 内置 8 大插件速查表

| 插件名（`name`） | 默认优先级 | 核心配置项 | 行为说明 | 性能与安全特性 |
| :--- | :---: | :--- | :--- | :--- |
| **`mock-response`** | `50` | `status`(200), `contentType`(`application/json; charset=UTF-8`), `body`(`""`), `headers` | 直接写回静态响应并短路，不请求上游；适合维护公告、联调挡板与灰度降级 | 编译期冻结状态/头/响应体；热路径零解析、零上游连接 |
| **`ip-restriction`** | `100` | `whitelist`, `blacklist`（至少配置其一）, `status`(403), `message` | 黑名单优先拒绝，再校验白名单；支持 IPv4、IPv6 及 IPv4-mapped IPv6（`::ffff:x.x.x.x`） | 编译期将 IPv4 CIDR 预编译为 `int` 掩码、IPv6 为 `byte[16]` + 前缀长度，热路径纯位运算 |
| **`cors`** | `150` | `allowOrigins`(`["*"]`), `allowMethods`, `allowHeaders`(`"*"`), `exposeHeaders`, `allowCredentials`(false), `maxAgeSeconds`(3600) | 无 `Origin` 头直接放行；`OPTIONS` 预检短路返回 `204`；普通请求注册响应头操作 | 编译期预构建 `ResponseHeaderOp`；`allowCredentials=true` 配合 `*` 时安全回显请求 `Origin` 并补 `Vary: Origin` |
| **`key-auth`** | `200` | `header`(`X-API-Key`), `query`, `keys`（`List` 或 `key -> consumerId` Map）, `hideCredentials`(true), `consumerHeader`(`X-Consumer-Id`), `status`(401), `message` | 从请求头或可选 query 参数提取 API Key 鉴权；通过后写入 `rover.plugin.consumer` 属性及可选透传头 | 编译期预编码 `byte[][]`；使用常量时间 `MessageDigest.isEqual` 防止时序侧信道攻击 |
| **`jwt-auth`** | `210` | `secret`(必填), `algorithm`(`HS256`/`HS384`/`HS512`), `header`(`Authorization`), `prefix`(`"Bearer "`), `issuer`, `audience`, `clockSkewSeconds`(30), `requireExp`(true), `subjectHeader`, `hideCredentials`(false), `status`(401), `message` | 校验 JWT 结构、算法、HMAC 签名、`exp`/`nbf`/`iss`/`aud`；通过后写入 `rover.plugin.jwt.claims` 与 `rover.plugin.jwt.subject` | 零三方依赖（纯 JDK `Mac` + 预编译 `SecretKeySpec`）；强制锁死配置算法、拒绝 `alg: none`、常量时间验签 |
| **`rate-limit`** | `300` | `algorithm`(`token_bucket`/`sliding_window`), `key`(`route`/`ip`/`path`/`header:<Name>`), `permitsPerSecond`(100), `burst`(200), `limit`(100), `windowSeconds`(1), `status`(429), `message` | 按路由/客户端 IP/路径/请求头执行本地限流，超限短路返回 `429`；命中本插件的路由自动跳过全局 `RateLimitFilter` | 复用核心令牌桶与滑动窗口限流器；编译期解析维度策略，热路径无字符串拆分 |
| **`header-rewrite`** | `400` | `set`, `add`, `remove`, `uriPrefix`(`[from, to]` 或 `{from, to}`), `regexUri`(`[pattern, replacement]`) | 转发上游前批量修改请求头或重写上游请求 URI | 编译期将规则压平为不可变数组并预编译 `Pattern`，热路径零 `Map` 迭代与正则编译 |
| **`response-rewrite`** | `450` | `set`, `add`, `remove` | 登记响应头操作，在代理层向上游响应刷回客户端前按序生效 | 编译期预构建 `ResponseHeaderOp[]`；编译期与代理层双重拦截 `Content-Length`/`Transfer-Encoding`，防止破坏 HTTP 分帧 |

---

## 常见问题

1. **为什么启动时报错 `pluginConfigId 未定义`？**  
   `GatewayConfigValidator` 在启动期会强校验每条路由的 `pluginConfigId` 是否存在于 `rover.gateway.pluginConfigs`，避免拼写错误带病上线。请核对组合 ID 拼写。
2. **为什么路由配了 `rate-limit` 插件后，全局 `rover.gateway.rateLimit` 还会不会生效？**  
   不会双重限流。当请求命中的路由存在处于启用状态的 `rate-limit` 插件时，`RateLimitFilter` 会自动跳过该请求的全局限流判断；未配置路由级 `rate-limit` 的路由仍受全局限流保护。
3. **路由级插件和全局 `Filter` SPI 有什么区别？**  
   全局 `Filter` SPI（见 [`plugin-development.zh-CN.md`](./plugin-development.zh-CN.md)）作用于全部请求、按 JVM 类装配且变更需重启；路由级 `RoutePlugin` 按路由精准编排、支持 `pluginConfigs` 模板复用与 `/_manage/routes/plugins` 热更新/回滚，日常业务治理优先选用路由级插件。
