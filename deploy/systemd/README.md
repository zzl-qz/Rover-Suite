# systemd 单机部署示例

适合小团队在单台 Linux 宿主机上以 systemd 托管 Nameserver + Gateway（可选同步部署 Admin）。

## 1. 准备运行用户、目录与产物

安装 JDK 17+，创建专用运行用户与目录（确保 SQLite 数据目录对 `rover` 可写、TLS 私钥仅对 `rover` 只读）：

```bash
sudo useradd -r -s /usr/sbin/nologin rover || true
sudo mkdir -p /opt/rover/config /opt/rover/data /opt/rover/plugins /etc/rover/certs
sudo chown -R rover:rover /opt/rover
sudo chown -R root:rover /etc/rover/certs
sudo chmod 750 /etc/rover/certs
```

在仓库根目录执行 `mvn -DskipTests package` 后，三个模块的真实构建产物均为 `target/app.jar`：

- `rover-nameserver-bootstrap/target/app.jar`
- `rover-gateway-bootstrap/target/app.jar`
- `rover-admin/target/app.jar`（可选，瘦身后约 **53 MB**，`-61.3%`）

将产物复制到 `/opt/rover/` 并与 `.service.example` 中的 `ExecStart` 对齐（或直接修改 unit 中的 jar 路径），同时将 [`../production/`](../production/README.md) 样例改好后放入 `/opt/rover/config/`：

```bash
sudo cp rover-nameserver-bootstrap/target/app.jar /opt/rover/rover-nameserver-bootstrap.jar
sudo cp rover-gateway-bootstrap/target/app.jar /opt/rover/rover-gateway-bootstrap.jar
sudo cp deploy/production/rover-nameserver.example.yml /opt/rover/config/rover-nameserver.yml
sudo cp deploy/production/rover-gateway.example.yml /opt/rover/config/rover-gateway.yml
sudo chown -R rover:rover /opt/rover
```

> **提示**：
> - 若启用原生入站 TLS（`rover.gateway.tls.enabled: true`），将 PEM 证书链与私钥放到 `/etc/rover/certs/`（私钥 `chmod 640`、属组 `rover`）；若直接监听 80 / 443 特权端口，可在 `[Service]` 中加入 `AmbientCapabilities=CAP_NET_BIND_SERVICE`。
> - 默认存储为嵌入式 **SQLite**（Gateway 默认写入 `/opt/rover/config/routes.overlay.json.state.db`，也可配置 `rover.gateway.storage.path: /opt/rover/data/rover-gateway.db`）；如需切换 **MySQL / PostgreSQL**，直接在 `rover-gateway.yml` 中配置 `rover.gateway.storage.*` 并保持 `/opt/rover/config` 权限收紧。

## 2. 安装并调整 systemd unit

```bash
sudo cp deploy/systemd/rover-nameserver.service.example /etc/systemd/system/rover-nameserver.service
sudo cp deploy/systemd/rover-gateway.service.example /etc/systemd/system/rover-gateway.service
```

按实际机器资源调整 `ExecStart`（内置 `logback.xml` 默认根级别 `INFO`，`workerThreads` 默认 `0` 自动收敛至 `[2, 16]`）：

- 常规 2C/2G 宿主机建议：`-Xms512m -Xmx512m -Drover.log.level=INFO`
- 4C/4G 及以上高并发 TLS/WAF/gRPC/流式转发建议：`-Xms1g -Xmx1g -XX:MaxDirectMemorySize=1g -Dio.netty.leakDetection.level=disabled -Drover.log.level=INFO`
- 示例 unit 已内置 `Environment=ROVER_STRICT_SECURITY=true`，确保空 token 无法启动。

重载并启动：

```bash
sudo systemctl daemon-reload
sudo systemctl enable --now rover-nameserver
sudo systemctl enable --now rover-gateway
```

查看运行日志（默认 `INFO`，排障时临时改 `-Drover.log.level=DEBUG`）：

```bash
sudo journalctl -u rover-nameserver -u rover-gateway -f
```

## 3. 启动顺序

| 顺序 | 进程 | 说明 |
| --- | --- | --- |
| 1 | Nameserver | 注册与推送；单机内存注册表，进程停止后实例租约会清空 |
| 2 | Gateway | `Requires=rover-nameserver.service`；Nameserver 短暂不可用时，Gateway 仍可用本地实例缓存转发，对账恢复后自动跟上 |
| 3 | 业务服务 / Admin | 业务向 Nameserver 注册；Admin 可选，仅放运维网段，首次建库建议设 `ROVER_ADMIN_BOOTSTRAP_PASSWORD` |

## 4. 探活与巡检

Gateway 业务端口内置免鉴权存活与就绪探针（开启 TLS 时改为 `https://`）：

```bash
curl -fsS http://127.0.0.1:80/healthz   # 期望：{"status":"UP"}
curl -fsS http://127.0.0.1:80/readyz    # 期望：{"status":"READY"}（优雅停机摘流立即返 503 DRAINING）
```

管理口开启且配置了 `adminToken` 时，管理探活需带请求头：

```bash
curl -fsS -H "X-Rover-Admin-Token: YOUR_TOKEN" http://127.0.0.1:8889/_manage/health
curl -fsS -H "X-Rover-Admin-Token: YOUR_TOKEN" http://127.0.0.1:80/_manage/health
```

期望：`{"status":"UP","component":"..."}`；完整巡检可直接执行 `roverctl doctor --gateway http://127.0.0.1:80 --nameserver http://127.0.0.1:8889 --token YOUR_TOKEN`（见 [`../../docs-public/ROVERCTL.zh-CN.md`](../../docs-public/ROVERCTL.zh-CN.md)）。Prometheus/Grafana 监控大盘见 [`../observability/README.md`](../observability/README.md)，Kubernetes Helm 部署见 [`../helm/README.md`](../helm/README.md)。
