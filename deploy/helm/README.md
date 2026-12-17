# Rover-Suite Helm Chart

生产级 Kubernetes Helm v2 Chart，用于一键部署 **Rover Gateway**（含 HPA、PDB、TLS/mTLS、Epoll + BoringSSL、K8s Ingress/HTTPRoute 同步 RBAC）、**Rover Nameserver** 与 **Rover Admin**。

## 目录结构

```text
deploy/helm/rover-suite/
├── Chart.yaml
├── values.yaml
└── templates/
    ├── _helpers.tpl
    ├── configmap.yaml              # rover-gateway.yml / rover-nameserver.yml / application.yml
    ├── gateway-deployment.yaml     # /healthz + /readyz 探针、TLS/mTLS Secret、非 root 安全上下文
    ├── gateway-service.yaml
    ├── gateway-hpa.yaml            # CPU / Memory 自动扩缩容
    ├── gateway-pdb.yaml            # 滚动升级与节点维护最小可用保障
    ├── nameserver-deployment.yaml
    ├── nameserver-service.yaml
    ├── admin-deployment.yaml
    ├── admin-service.yaml
    ├── pvc.yaml                    # SQLite 模式自动创建持久化卷声明
    ├── rbac.yaml                   # ServiceAccount + 可选 Ingress/HTTPRoute Watch ClusterRole
    └── NOTES.txt
```

## 快速安装

### 1. 创建认证 Secret（推荐生产方式）

```bash
kubectl create namespace rover-system

kubectl -n rover-system create secret generic rover-auth \
  --from-literal=admin-token="$(openssl rand -hex 24)" \
  --from-literal=protocol-token="$(openssl rand -hex 24)"
```

### 2. 单节点 / 测试环境安装（内置 SQLite PVC）

```bash
helm upgrade --install rover deploy/helm/rover-suite \
  --namespace rover-system \
  --set global.auth.existingSecretName=rover-auth \
  --set gateway.replicaCount=1 \
  --set gateway.autoscaling.enabled=false
```

### 3. 多副本生产高可用安装（PostgreSQL + Redis 分布式限流 + TLS/mTLS + Generational ZGC）

```bash
# 创建 TLS 证书与外部数据库/Redis Secret
kubectl -n rover-system create secret tls rover-gateway-tls \
  --cert=tls.crt --key=tls.key
kubectl -n rover-system create secret generic rover-mtls-ca \
  --from-file=ca.crt=client-ca.crt
kubectl -n rover-system create secret generic rover-db-creds \
  --from-literal=db-password="CHANGE_ME_DB_PASS"
kubectl -n rover-system create secret generic rover-redis-creds \
  --from-literal=redis-password="CHANGE_ME_REDIS_PASS"

helm upgrade --install rover deploy/helm/rover-suite \
  --namespace rover-system \
  --set global.auth.existingSecretName=rover-auth \
  --set gateway.storage.type=postgresql \
  --set gateway.storage.external.url="jdbc:postgresql://postgres.db.svc.cluster.local:5432/rover_gateway" \
  --set gateway.storage.external.existingSecretName=rover-db-creds \
  --set gateway.redis.enabled=true \
  --set gateway.redis.host="redis-master.redis.svc.cluster.local" \
  --set gateway.redis.existingSecretName=rover-redis-creds \
  --set gateway.tls.enabled=true \
  --set gateway.tls.secretName=rover-gateway-tls \
  --set gateway.tls.clientAuth=OPTIONAL \
  --set gateway.tls.trustCertSecretName=rover-mtls-ca \
  --set gateway.server.workerThreads=4 \
  --set gateway.server.reusePort=true \
  --set gateway.jvm.gcMode=zgc-generational \
  --set gateway.k8sSync.enabled=true
```

## 关键生产特性说明

| 能力 | 配置项 | 说明 |
| --- | --- | --- |
| K8s 探针与优雅摘流 | `gateway.probes.*`, `preStopSleepSeconds` | `startupProbe`/`livenessProbe` 探测 `/healthz`，`readinessProbe` 探测 `/readyz`（收到 SIGTERM 立即 503 摘流） |
| TLS / HTTP/2 / mTLS | `gateway.tls.*` | 挂载 TLS Secret（0400）与 CA 信任证书，原生 BoringSSL 加速 + ALPN 协商 h2/http1.1 |
| 存储后端切换 | `gateway.storage.type` | `sqlite` 自动挂载 PVC；多副本 HA 推荐切换 `mysql` 或 `postgresql` |
| Redis 集群同步 | `gateway.redis.*` | 自动注入分布式滑动窗口限流 `pluginConfigs.cluster-rate-limit` 与集群同步配置 |
| Netty & GC 调优 | `gateway.server.{workerThreads,reusePort}`, `gateway.jvm.gcMode` | 支持 Epoll、`SO_REUSEPORT`、G1GC（默认）与 Generational ZGC（需 JDK 21+ 运行时镜像） |
| 安全上下文 | `podSecurityContext`, `securityContext` | 默认 `runAsNonRoot: true`、`readOnlyRootFilesystem: true`、`drop: [ALL]`，`/tmp` 挂载 `emptyDir` 供原生库解压 |
| K8s 路由同步 RBAC | `gateway.k8sSync.enabled` | 启用后自动创建 `ClusterRole`/`ClusterRoleBinding` 授予 `Ingress` 与 `HTTPRoute` 只读 Watch 权限 |
| Admin HA 主备租约 | `admin.*`（`rover.cluster.lease.*`） | 多副本 Admin 共享 MySQL/PostgreSQL 时通过 `rover_cluster_leases` 与防脑裂 `fencingToken` 选主（`GET /api/cluster/lease`） |

> 配套 Grafana v10+ 监控大盘与 Prometheus 告警规则见 [`../observability/README.md`](../observability/README.md)，非 K8s 生产配置模板见 [`../production/README.md`](../production/README.md)。

## 本地校验 Chart

```bash
helm lint deploy/helm/rover-suite
helm template rover deploy/helm/rover-suite --debug
```
