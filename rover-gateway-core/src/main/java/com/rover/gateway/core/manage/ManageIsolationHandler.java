package com.rover.gateway.core.manage;

import com.rover.common.json.JsonCodec;
import com.rover.common.model.ServiceInstance;
import com.rover.common.util.Checks;
import com.rover.gateway.core.discovery.DiscoveryType;
import com.rover.gateway.core.discovery.NameserverServiceDiscovery;
import com.rover.gateway.core.route.RouteConfig;
import com.rover.gateway.core.route.RouteInstanceIsolationStore;
import com.rover.gateway.core.route.RouteTarget;
import com.rover.gateway.core.runtime.GatewayRuntime;
import io.netty.channel.ChannelHandlerContext;
import io.netty.handler.codec.http.FullHttpRequest;
import io.netty.handler.codec.http.HttpMethod;
import io.netty.handler.codec.http.HttpResponseStatus;
import io.netty.handler.codec.http.QueryStringDecoder;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.stream.Collectors;

/** 处理 Gateway 实例隔离与恢复端点（/_manage/routes/instances/isolations）。 */
final class ManageIsolationHandler {

    private static final String OP_ISOLATE = "ISOLATE";
    private static final String OP_RESTORE = "RESTORE";
    private static final int DEFAULT_PAGE_LIMIT = 1000;
    private static final int MAX_CAPACITY_EVIDENCE_LENGTH = 256;
    private static final int MAX_OPERATION_ID_LENGTH = 128;
    private static final String OPERATION_ID_PATTERN = "[A-Za-z0-9._:-]{1,128}";

    private final GatewayRuntime runtime;

    ManageIsolationHandler(GatewayRuntime runtime) {
        this.runtime = runtime;
    }

    synchronized void handle(ChannelHandlerContext ctx, FullHttpRequest request) {
        if (HttpMethod.GET.equals(request.method())) {
            handleList(ctx, request);
            return;
        }
        if (!HttpMethod.POST.equals(request.method())) {
            GatewayManageApi.sendJson(ctx, HttpResponseStatus.METHOD_NOT_ALLOWED,
                    JsonCodec.toJson(Map.of("message", "只支持 GET/POST")));
            return;
        }
        runtime.withRouteMutationLock(() -> handleMutation(ctx, request));
    }

    private void handleList(ChannelHandlerContext ctx, FullHttpRequest request) {
        List<RouteInstanceIsolationStore.Isolation> allRows = runtime.getInstanceIsolationStore().list();
        int offset = 0;
        int limit = DEFAULT_PAGE_LIMIT;
        QueryStringDecoder decoder = new QueryStringDecoder(request.uri());
        try {
            if (decoder.parameters().containsKey("offset")) {
                offset = Math.max(0, Integer.parseInt(decoder.parameters().get("offset").get(0)));
            }
            if (decoder.parameters().containsKey("limit")) {
                int parsed = Integer.parseInt(decoder.parameters().get("limit").get(0));
                limit = Math.max(1, Math.min(DEFAULT_PAGE_LIMIT, parsed));
            }
        } catch (RuntimeException ex) {
            GatewayManageApi.sendJson(ctx, HttpResponseStatus.BAD_REQUEST,
                    JsonCodec.toJson(Map.of("message", "offset/limit 必须为整数")));
            return;
        }
        int from = Math.min(offset, allRows.size());
        int to = Math.min(allRows.size(), from + limit);
        long now = System.currentTimeMillis();
        List<Map<String, Object>> rows = allRows.subList(from, to).stream()
                .map(row -> toIsolationRow(row, now))
                .toList();
        Map<String, Object> response = Map.of(
                "isolations", rows,
                "total", allRows.size(),
                "offset", offset,
                "limit", limit,
                "hasMore", to < allRows.size(),
                "durable", runtime.getInstanceIsolationStore().healthy());
        GatewayManageApi.sendJson(ctx, HttpResponseStatus.OK, JsonCodec.toJson(response));
    }

    private void handleMutation(ChannelHandlerContext ctx, FullHttpRequest request) {
        Map<String, Object> body = JsonCodec.parseObjectMap(ManageRequestSupport.bodyOf(request));
        RouteInstanceIsolationStore.Key key = isolationKey(body);
        String operationId = requiredOperation(body);
        long now = System.currentTimeMillis();
        String opName = ManageRequestSupport.text(body.get("operation"));
        boolean restore = OP_RESTORE.equals(opName);
        RouteInstanceIsolationStore.Source source =
                RouteInstanceIsolationStore.Source.valueOf(ManageRequestSupport.text(body.get("source")));
        int expectedVersion = ManageRequestSupport.intValue(body.get("expectedVersion"));
        String requestedBy = ManageRequestSupport.text(body.get("requestedBy"));
        String capacityEvidence = ManageRequestSupport.text(body.get("capacityEvidence"));
        int minimumHealthyAfter = ManageRequestSupport.intValue(body.get("minimumHealthyAfter"));

        RouteInstanceIsolationStore store = runtime.getInstanceIsolationStore();
        RouteInstanceIsolationStore.Isolation prior = restore
                ? store.replayRestore(key, source, requestedBy, expectedVersion,
                        capacityEvidence, minimumHealthyAfter, operationId)
                : store.replayIsolate(key, source, requestedBy,
                        ManageRequestSupport.text(body.get("reason")), capacityEvidence,
                        minimumHealthyAfter, ManageRequestSupport.longValue(body.get("expiresAtMillis")),
                        expectedVersion, operationId);
        if (prior != null) {
            GatewayManageApi.sendJson(ctx, HttpResponseStatus.OK, JsonCodec.toJson(Map.of(
                    "status", prior.state().name(),
                    "version", prior.version(),
                    "operationId", operationId,
                    "replayed", true)));
            return;
        }

        RouteInstanceIsolationStore.Isolation existing = store.list().stream()
                .filter(row -> row.key().equals(key))
                .findFirst()
                .orElse(null);

        RouteInstanceIsolationStore.Isolation result;
        if (restore) {
            result = store.restore(key, source, requestedBy, expectedVersion,
                    capacityEvidence, minimumHealthyAfter, operationId, now, () -> {
                        validateIsolationTarget(key, true);
                        requireRestoreCapacity(body, key, existing);
                    });
        } else if (OP_ISOLATE.equals(opName)) {
            result = store.isolate(key, source, requestedBy,
                    ManageRequestSupport.text(body.get("reason")), capacityEvidence,
                    minimumHealthyAfter, ManageRequestSupport.longValue(body.get("expiresAtMillis")),
                    expectedVersion, operationId, now, () -> {
                        validateIsolationTarget(key, false);
                        requireRemainingCapacity(key, existing, body);
                    });
            // 隔离只拦新请求；已建立的 SSE/WS 不处理就一直连着这台实例，隔离对它们等于无效。
            runtime.drainStreamsOfIsolatedInstance(
                    key.routeUid(), key.generation(), key.host(), key.port());
        } else {
            throw new IllegalArgumentException("operation 必须是 ISOLATE 或 RESTORE");
        }

        GatewayManageApi.sendJson(ctx, HttpResponseStatus.OK, JsonCodec.toJson(Map.of(
                "status", result.state().name(),
                "version", result.version(),
                "operationId", operationId,
                "isolation", Map.of(
                        "routeUid", key.routeUid(),
                        "generation", key.generation(),
                        "instanceId", key.instanceId(),
                        "source", result.source().name(),
                        "lifecycle", result.lifecycle(now)))));
    }

    private static Map<String, Object> toIsolationRow(RouteInstanceIsolationStore.Isolation row, long now) {
        Map<String, Object> value = new LinkedHashMap<>();
        RouteInstanceIsolationStore.Key key = row.key();
        value.put("routeUid", key.routeUid());
        value.put("generation", key.generation());
        value.put("routeId", key.routeId());
        value.put("serviceName", key.serviceName());
        value.put("group", key.group());
        value.put("instanceId", key.instanceId());
        value.put("host", key.host());
        value.put("port", key.port());
        value.put("source", row.source().name());
        value.put("state", row.state().name());
        value.put("lifecycle", row.lifecycle(now));
        value.put("requestedBy", row.requestedBy());
        value.put("reason", row.reason());
        value.put("capacityEvidence", row.capacityEvidence());
        value.put("minimumHealthyAfter", row.minimumHealthyAfter());
        value.put("createdAtMillis", row.createdAtMillis());
        value.put("expiresAtMillis", row.expiresAtMillis());
        value.put("version", row.version());
        return value;
    }

    private void validateIsolationTarget(RouteInstanceIsolationStore.Key key, boolean restoring) {
        RouteConfig route = findMatchingRoute(key);
        RouteTarget target = route.getTargets() == null
                ? null
                : route.getTargets().stream()
                        .filter(item -> key.serviceName().equals(item.serviceName())
                                && (item.group() == null || item.group().isBlank()
                                        || key.group().equals(item.group())))
                        .findFirst()
                        .orElse(null);
        Checks.isTrue(runtime.getDiscoveryType() == DiscoveryType.NAMESERVER && target != null,
                () -> new IllegalArgumentException("实例隔离当前仅支持 Nameserver 动态服务路由"));

        if (!restoring) {
            boolean alreadyActive = runtime.getInstanceIsolationStore().list().stream()
                    .anyMatch(row -> row.key().routeUid().equals(key.routeUid())
                            && row.key().generation() == key.generation()
                            && row.key().routeId().equals(key.routeId())
                            && row.key().serviceName().equals(key.serviceName())
                            && row.key().instanceId().equals(key.instanceId())
                            && row.key().host().equals(key.host())
                            && row.key().port() == key.port()
                            && row.active());
            Checks.isTrue(!alreadyActive,
                    () -> new IllegalArgumentException("该实例已处于隔离状态，请核验当前记录"));
        }

        if (!(runtime.getServiceDiscovery() instanceof NameserverServiceDiscovery nameserver)) {
            throw new IllegalArgumentException("实例隔离当前仅支持 Nameserver 动态服务路由");
        }
        String discoveryGroup = target.group() == null || target.group().isBlank() ? null : target.group();
        List<ServiceInstance> instances = nameserver.getInstanceCache().get(key.serviceName(), discoveryGroup);
        boolean found = instances.stream().anyMatch(instance -> matchesInstance(instance, key, restoring));
        Checks.isTrue(found, () -> new IllegalArgumentException(restoring
                ? "实例身份不匹配或实例仍不健康，拒绝恢复流量"
                : "实例身份与 Gateway 当前发现快照不匹配"));
    }

    private static boolean matchesInstance(ServiceInstance instance,
                                           RouteInstanceIsolationStore.Key key,
                                           boolean restoring) {
        String id = instance.getInstanceId() == null || instance.getInstanceId().isBlank()
                ? instance.getHost() + ":" + instance.getPort()
                : instance.getInstanceId();
        String group = instance.getGroup() == null ? "" : instance.getGroup();
        return id.equals(key.instanceId())
                && instance.getHost().equals(key.host())
                && instance.getPort() == key.port()
                && group.equals(key.group())
                && (!restoring || instance.isHealthy());
    }

    private void requireRestoreCapacity(Map<String, Object> body,
                                        RouteInstanceIsolationStore.Key key,
                                        RouteInstanceIsolationStore.Isolation existing) {
        int minimum = ManageRequestSupport.intValue(body.get("minimumHealthyAfter"));
        String evidence = ManageRequestSupport.text(body.get("capacityEvidence"));
        Checks.isTrue(minimum >= 1 && !evidence.isBlank() && evidence.length() <= MAX_CAPACITY_EVIDENCE_LENGTH,
                () -> new IllegalArgumentException("恢复必须声明剩余容量证据及最少健康实例数"));
        Checks.isTrue(existing != null && existing.active(),
                () -> new IllegalArgumentException("该实例当前没有有效隔离记录"));

        RouteConfig route = findMatchingRoute(key);
        List<ServiceInstance> instances = capacityInstances(route, key);
        Set<RouteInstanceIsolationStore.Key> isolatedKeys = activeIsolatedKeys(key);
        long healthyAfter = instances.stream()
                .map(instance -> isolationKey(route, key.serviceName(), instance))
                .filter(instanceKey -> instanceKey.equals(key) || !isolatedKeys.contains(instanceKey))
                .count();
        Checks.isTrue(healthyAfter >= minimum,
                () -> new IllegalArgumentException("恢复后剩余容量门槛不满足；核对实例健康与隔离状态后再试"));
    }

    private void requireRemainingCapacity(RouteInstanceIsolationStore.Key key,
                                          RouteInstanceIsolationStore.Isolation existing,
                                          Map<String, Object> body) {
        String evidence = ManageRequestSupport.text(body.get("capacityEvidence"));
        int minimum = ManageRequestSupport.intValue(body.get("minimumHealthyAfter"));
        Checks.isTrue(!evidence.isBlank() && evidence.length() <= MAX_CAPACITY_EVIDENCE_LENGTH && minimum >= 1,
                () -> new IllegalArgumentException("隔离前必须提供容量核对记录及隔离后的最少健康实例数"));
        if (existing != null && existing.active()) {
            return;
        }

        RouteConfig route = findMatchingRoute(key);
        List<ServiceInstance> instances = capacityInstances(route, key);
        Set<RouteInstanceIsolationStore.Key> isolatedKeys = activeIsolatedKeys(key);
        long remaining = instances.stream()
                .map(instance -> isolationKey(route, key.serviceName(), instance))
                .filter(instanceKey -> !instanceKey.equals(key) && !isolatedKeys.contains(instanceKey))
                .count();
        Checks.isTrue(remaining >= minimum,
                () -> new IllegalArgumentException("隔离会使剩余健康实例低于门槛；先扩容或降低经核准的门槛"));
    }

    private RouteConfig findMatchingRoute(RouteInstanceIsolationStore.Key key) {
        return runtime.getRouteMatcher().listRoutes().stream()
                .filter(item -> key.routeUid().equals(item.getResourceUid())
                        && key.generation() == item.getGeneration()
                        && key.routeId().equals(item.getId()))
                .findFirst()
                .orElseThrow(() -> new IllegalArgumentException("路由 UID/代次已改变，旧隔离不得执行"));
    }

    private Set<RouteInstanceIsolationStore.Key> activeIsolatedKeys(RouteInstanceIsolationStore.Key key) {
        return runtime.getInstanceIsolationStore()
                .active(key.routeUid(), key.generation(), key.routeId(), key.serviceName(), "")
                .stream()
                .map(RouteInstanceIsolationStore.Isolation::key)
                .collect(Collectors.toSet());
    }

    private List<ServiceInstance> capacityInstances(RouteConfig route, RouteInstanceIsolationStore.Key key) {
        if (!(runtime.getServiceDiscovery() instanceof NameserverServiceDiscovery nameserver)) {
            return List.of();
        }
        boolean allGroups = route.getTargets().stream()
                .anyMatch(target -> key.serviceName().equals(target.serviceName())
                        && (target.group() == null || target.group().isBlank()));
        String group = allGroups ? null : key.group();
        return nameserver.getInstanceCache().get(key.serviceName(), group).stream()
                .filter(ServiceInstance::isHealthy)
                .toList();
    }

    private static RouteInstanceIsolationStore.Key isolationKey(RouteConfig route,
                                                                String serviceName,
                                                                ServiceInstance instance) {
        String instanceId = instance.getInstanceId() == null || instance.getInstanceId().isBlank()
                ? instance.getHost() + ":" + instance.getPort()
                : instance.getInstanceId();
        return new RouteInstanceIsolationStore.Key(
                route.getResourceUid(),
                route.getGeneration(),
                route.getId(),
                serviceName,
                instance.getGroup(),
                instanceId,
                instance.getHost(),
                instance.getPort());
    }

    private static RouteInstanceIsolationStore.Key isolationKey(Map<String, Object> body) {
        return new RouteInstanceIsolationStore.Key(
                ManageRequestSupport.text(body.get("routeUid")),
                ManageRequestSupport.longValue(body.get("generation")),
                ManageRequestSupport.text(body.get("routeId")),
                ManageRequestSupport.text(body.get("serviceName")),
                ManageRequestSupport.text(body.get("group")),
                ManageRequestSupport.text(body.get("instanceId")),
                ManageRequestSupport.text(body.get("host")),
                ManageRequestSupport.intValue(body.get("port")));
    }

    private static String requiredOperation(Map<String, Object> body) {
        String operation = ManageRequestSupport.text(body.get("operation"));
        String operationId = ManageRequestSupport.text(body.get("operationId"));
        Checks.isTrue(OP_ISOLATE.equals(operation) || OP_RESTORE.equals(operation),
                () -> new IllegalArgumentException("operation 必须是 ISOLATE 或 RESTORE"));
        Checks.isTrue(!operationId.isBlank()
                        && operationId.length() <= MAX_OPERATION_ID_LENGTH
                        && operationId.matches(OPERATION_ID_PATTERN),
                () -> new IllegalArgumentException("需要有效的 operationId"));
        return operationId;
    }
}
