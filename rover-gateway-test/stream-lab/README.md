# 长连接治理实验场

隔离的真实进程测试环境：Node mock 后端（SSE + WS echo + 控制接口）+ 真实网关 jar。
网关工作目录是 `run/`（已 gitignore），不会碰仓库根目录的 `config/`。

依赖：Node 18+、Java 17。端口：网关 18080，后端 19001。

```bash
cd rover-gateway-test/stream-lab
node lab.mjs --build        # 先重新打包网关 jar，再跑全部场景
node lab.mjs                # 跑全部场景
node lab.mjs per-ip rate    # 只跑指定场景
node lab.mjs up             # 拉起环境供手工 curl（Ctrl+C 退出）
```

| 场景 | 验证点 |
|---|---|
| `per-ip` | 单 IP 并发上限、SSE/WS 共享额度、XFF 不可信时伪造无效、额度归还、指标 |
| `trusted-xff` | 配 `trustedProxies` 后按真实客户端计数，XFF 前置伪造无法逃逸 |
| `rate` | 建连速率令牌桶（重连风暴）、`Retry-After` 抖动 |
| `breaker` | HALF_OPEN 探针是长 SSE 时，握手成功即判健康 |
| `drain` | 路由移除后存量 SSE/WS 被排空（WS 1001），后端连接同步释放 |
| `shutdown` | 停机时长连接断开时间被打散 |
| `leak` | 后端踢掉所有长连接后，网关额度不泄漏 |

后端控制接口（直连 19001）：`/_ctl/stats`、`/_ctl/mode?v=down|ok`（POST，模拟宕机）、`/_ctl/kick`（POST，踢掉所有长连接）。
