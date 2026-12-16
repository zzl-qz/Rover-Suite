# Rover Nameserver 多语言 HTTP 客户端 SDK（零依赖）

面向 **Python / Node.js / Go** 等非 Java 服务的轻量零依赖客户端，直接对接 Nameserver 的 HTTP+JSON Client API（默认监听在 `managePort`，例如 `http://127.0.0.1:8889`，需在 Nameserver 配置 `clientApiEnabled: true`）。

## HTTP 协议一览

| 接口 | 方法 | 说明 |
| --- | --- | --- |
| `/v1/client/instances/register` | `POST` | 注册实例（需携带 UUID `sessionId`，支持 `group` / `weight` / `metadata`） |
| `/v1/client/instances/heartbeat` | `POST` | 心跳续租（返回 `404 INSTANCE_NOT_FOUND` 或 `409 STALE_SESSION` 时自动重注册） |
| `/v1/client/instances/unregister` | `POST` | 优雅停机主动注销 |
| `/v1/client/instances?serviceName=...&group=...&healthyOnly=true` | `GET` | 按服务名、分组查询健康实例列表（返回 `revision`、`epoch` 与 `instances`） |

> 若 Nameserver 配置了协议 `token`，所有请求需携带 `Authorization: Bearer <token>`。

## 快速上手

### 1. Python 3（零 pip 依赖）
```python
from rover_nameserver import RoverNameserverClient

with RoverNameserverClient("http://127.0.0.1:8889", token="dev-token") as client:
    client.register(service_name="order-py", host="10.0.0.12", port=8000, group="v1")
    instances = client.discover("user-service", group="v1")
    print(instances)
```
测试：`python3 -m unittest clients/python/test_rover_nameserver.py`

### 2. Node.js 18+（零 npm 依赖）
```js
import { RoverNameserverClient } from './clients/node/rover-nameserver.mjs';

const client = new RoverNameserverClient('http://127.0.0.1:8889', { token: 'dev-token' });
await client.register({ serviceName: 'order-node', host: '10.0.0.13', port: 3000, group: 'v1' });
const { instances } = await client.discover('user-service', { group: 'v1' });
await client.close();
```
测试：`node --test clients/node/rover-nameserver.test.mjs`

### 3. Go 1.21+（零外部依赖）
见 [`clients/go/roverclient.go`](./go/roverclient.go)（纯 `net/http` 标准库实现，支持 `Register` / `StartHeartbeat` / `Unregister` / `Discover`）。
