# Rover-Suite 5 分钟源码导读地图

> 这份文档面向**第一次打开源码的人类程序员**。不需要通读全部 12 个模块，按下面的顺序在 IDE 里顺着点击 6 个核心类，5 分钟即可掌握 Rover-Gateway 的全部主干链路。

---

## 1. 一眼看懂：一个 HTTP 请求的完整生命周期

```text
客户端 HTTP / SSE / WebSocket
  │
  ▼
[1] GatewayApplication            (rover-gateway-bootstrap)
      读取 YAML → 合并成不可变 GatewayOptions → GatewayHttpServer.builder(...).build()
  │
  ▼
[2] GatewayHttpServer             (rover-gateway-core/.../server)
      启动 Netty Boss/Worker/Biz 线程组，挂载 HttpServerCodec → IdleCloser → Cors → Handler
  │
  ▼
[3] GatewayHttpServerHandler      (rover-gateway-core/.../server)
      ① 占连接锁、检查 /_manage/** 管理口分流
      ② 申请整机在途许可（Semaphore），创建 GatewayRequestContext + InboundBodyPipe
      ③ 登记显式 onStreamStarted 回调（SSE 首包即提前归还许可）
      ④ 交给 DefaultFilterChain 推进异步过滤器链
  │
  ▼
[4] 四段式过滤器链                 (rover-gateway-core/.../filter)
      AccessLogFilter        (MIN+100)  完成时打 debug 访问日志
      MetricsFilter          (MIN+200)  完成时汇总 QPS / 状态码 / P95 / P99
      ── 第 1 段 ──
      RouteMatchFilter       (MIN+250)  路由匹配前置，挂上 RouteConfig，未命中即 404
      ── 第 2 段 ──
      RateLimitFilter        (MIN+300)  本地限流（令牌桶 / 滑动窗口）
      [外部 SPI / 配置插件]   (默认 0)    鉴权、改写等扩展（此时已可直接读取命中的 RouteConfig）
      ── 第 3 段 ──
      UpstreamSelectFilter   (MAX-100)  灰度选版本 → 服务发现 → 路由级隔离 → 熔断过滤 → LB 选点
      ── 第 4 段 ──
      ProxyForwardFilter     (MAX)      拼接目标 URL → 流式转发 → 连接失败同版本换台重试 → 提交结果
  │
  ▼
[5] HttpProxyClient               (rover-gateway-core/.../proxy)
      按请求协议与配置分派：
      - 普通 HTTP / SSE   → NettyUpstreamClient（与入站共 EventLoop，零整包拷贝）
      - WebSocket Upgrade → WebSocketProxyClient（独立非池化双向中继）
      - outbound=jdk      → JDK HttpClient（HTTPS 上游回退路径）
```

---

## 2. 一眼看懂：一次路由热更新如何做到“原子生效、重启可对账”

```text
PUT / POST / DELETE /_manage/routes
  │
  ▼
GatewayManageApi                  (rover-gateway-core/.../manage)
  鉴权、解析 revision + operationId
  │
  ▼
GatewayRuntime                    (rover-gateway-core/.../runtime)
  轻量运行时容器与门面，委托给 RouteTableManager
  │
  ▼
RouteTableManager                 (rover-gateway-core/.../runtime)
  ① 幂等重放检查（按 operationId + SHA-256 请求摘要查持久回执）
  ② 乐观锁检查（expectedRevision == currentRevision）
  ③ RouteValidator 清洗校验 + 维护 resourceUid / generation + 检查活动实例隔离
  ④ 落盘前预构建：提前组装下一版 RouteMatcher 与完整 FilterChain（失败不脏盘）
  ⑤ 事务落盘：RouteOperationStore 将新路由快照与操作回执同事务提交到 H2 + Fence 文件
  ⑥ 原子发布：切换 routeMatcherRef / StaticUpstreamCluster / filters
  ⑦ 排空失效长连接：StreamLifecycleCoordinator 对不再匹配的 SSE/WS 错峰优雅结束
```

---

## 3. 配置如何从 YAML / `-D` 流入核心模块（零隐式暗渠）

- **唯一合并边界**：启动时 `GatewayConfig.toGatewayOptions()` 按 **`YAML > -D > GatewayDefaults`** 生成不可变强类型对象 [`GatewayOptions`](../rover-gateway-core/src/main/java/com/rover/gateway/core/config/GatewayOptions.java)。
- **核心约束**：不再使用 `System.setProperty(...)` 跨层回写；`GatewayHttpServer`、`GatewayRuntime`、`GatewayHttpServerHandler`、`HttpProxyClient`、`NettyUpstreamClient`、`WebSocketProxyClient`、`StreamAdmission`、`RouteValidator` 全部显式消费 `GatewayOptions`。
- **单测兼容**：未显式传入 `GatewayOptions` 的便捷构造器会在入口处调用一次 `GatewayOptions.fromSystemProperties()`，保持所有独立测试零改动兼容。

---

## 4. 模块与核心包速查表

| 我想改什么 | 直接打开这些文件 |
| :--- | :--- |
| **加一个网关过滤器 / 治理插件** | `rover-common/.../spi/filter/Filter.java`、`GatewayFilterAssembler.java` |
| **改路由匹配规则（前缀/域名/方法/Header）** | `RouteConfig.java`、`RouteMatcher.java`、`RouteMatchFilter.java` |
| **改灰度分流 / 负载均衡 / 熔断 / 隔离** | `UpstreamSelector.java`、`UpstreamSelectFilter.java`、`WeightedTargetRouter.java` |
| **改转发逻辑 / URL 改写 / 重试条件** | `ProxyForwardFilter.java`、`ProxyOptions.java`、`NettyUpstreamClient.java` |
| **改路由热更新 / 版本回滚 / 幂等回执** | `RouteTableManager.java`、`RouteOperationStore.java`、`RouteOverlayStore.java` |
| **改 SSE / WebSocket 排空与发现对账** | `StreamLifecycleCoordinator.java`、`LongLivedRegistry.java`、`StreamAdmission.java` |
| **加一个启动期配置项** | `GatewayDefaults.java` → `GatewayOptions.java` → `GatewayConfig.java` |
| **复用通用前置参数校验** | `rover-common/.../util/Checks.java` |
| **改服务注册与快照推送** | `rover-nameserver-core/.../registration/RegistrationService.java`、`InMemoryServiceRegistry.java` |
| **改运维 Agent 调查与审批闭环** | `rover-agent-core`（纯领域）→ `rover-agent-runtime`（编排与存储）→ `rover-admin`（控制台） |
