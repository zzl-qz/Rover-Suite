/**
 * Kubernetes 云原生动态路由同步适配器（零 Fabric8 重型依赖，纯 JDK 17 {@code HttpClient} + Jackson）：
 *
 * <pre>
 *   K8sSyncSettings          In-Cluster / 自定义集群连接、命名空间、过滤与退避配置
 *   K8sRouteTranslator       Ingress (networking.k8s.io/v1) 与 HTTPRoute (gateway.networking.k8s.io/v1) 翻译器
 *   K8sApiClient             Kubernetes List + NDJSON Watch 增量流客户端（支持 SA Token 与 CA 信任）
 *   K8sGatewaySyncAdapter    全量 List + resourceVersion Watch + 410 Gone 自动重同步 + 原子快照推送
 * </pre>
 */
package com.rover.gateway.core.k8s;
