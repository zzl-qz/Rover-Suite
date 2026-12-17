# Rover Gateway 可观测性模板（Grafana + Prometheus）

开箱即用的生产级监控大盘与告警规则，**所有指标名 100% 严格对齐 `MetricsExporter.java` 实际导出的 Prometheus 指标**（端点：`/_manage/prometheus`）。

## 文件清单

- [grafana-dashboard-rover-gateway.json](./grafana-dashboard-rover-gateway.json)：Grafana v10+ 监控大盘，覆盖：
  - 总 QPS、5xx 错误率、P99 延迟、在途请求、活跃连接、服务发现连接状态；
  - HTTP 状态码分布（2xx/3xx/4xx/5xx）与全局延迟曲线（Avg / P95 / P99 / Max）；
  - 并发与长连接（活跃连接、在途请求、SSE/WebSocket 活跃流、流限流跟踪 IP）；
  - 网关错误/拒绝/重试（`upstream_connect_fail`、`proxy_timeout`、`route_unmatched`、`inflight_limit`、`no_upstream`、`circuit_open`、`connect` 重试）；
  - 路由维度 QPS、5xx 错误率与 Avg/P95 延迟；
  - JVM 堆/非堆内存、堆占比仪表盘、GC 耗时与频率、活跃线程数与服务发现订阅失败率。
- [prometheus-alerts-rover.yml](./prometheus-alerts-rover.yml)：Prometheus 告警规则，覆盖实例宕机、服务发现断链、5xx 飙升（Warning/Critical）、路由级高错误率、上游建连失败、代理超时突刺、P99 延迟突刺、在途饱和 503 拒绝、无可用上游、熔断器打开与 JVM 堆/GC 异常。

## Prometheus 采集配置示例

若 Gateway 配置了 `adminToken`，需在采集配置中通过 `X-Rover-Admin-Token` 或 `Authorization: Bearer` 携带鉴权令牌：

```yaml
scrape_configs:
  - job_name: rover-gateway
    metrics_path: /_manage/prometheus
    scrape_interval: 15s
    authorization:
      type: Bearer
      credentials_file: /etc/prometheus/secrets/rover-admin-token
    static_configs:
      - targets: ["rover-gateway.rover-system.svc.cluster.local:8080"]
```

加载告警规则：

```yaml
rule_files:
  - /etc/prometheus/rules/prometheus-alerts-rover.yml
```

## Grafana 导入步骤

1. 打开 Grafana -> **Dashboards** -> **New** -> **Import**；
2. 上传 `deploy/observability/grafana-dashboard-rover-gateway.json`；
3. 选择目标 Prometheus 数据源后点击 **Import**，即可按 `Instance` 与 `Route` 维度筛选观测。

> Kubernetes 一键部署请参考 [`../helm/README.md`](../helm/README.md)，单机/内网生产配置模板见 [`../production/README.md`](../production/README.md)。
