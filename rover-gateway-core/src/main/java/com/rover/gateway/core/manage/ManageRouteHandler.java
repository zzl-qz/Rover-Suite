package com.rover.gateway.core.manage;

import com.rover.common.constants.ManageApiPaths;
import com.rover.common.json.JsonCodec;
import com.rover.common.util.Checks;
import com.rover.gateway.core.route.RouteConfig;
import com.rover.gateway.core.route.RouteDiff;
import com.rover.gateway.core.route.RouteOperationStore;
import com.rover.gateway.core.route.RouteOverlayStore;
import com.rover.gateway.core.route.RouteTarget;
import com.rover.gateway.core.runtime.GatewayRuntime;
import io.netty.channel.ChannelHandlerContext;
import io.netty.handler.codec.http.FullHttpRequest;
import io.netty.handler.codec.http.HttpMethod;
import io.netty.handler.codec.http.HttpResponseStatus;
import io.netty.handler.codec.http.QueryStringDecoder;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/** 处理 Gateway 路由管理端点：routes、preview、targets/weight、rollback、operations。 */
final class ManageRouteHandler {

    /** 整表提交里承载路由列表的字段名。 */
    private static final String ROUTES_FIELD = "routes";

    private final GatewayRuntime runtime;

    ManageRouteHandler(GatewayRuntime runtime) {
        this.runtime = runtime;
    }

    /**
     * 处理 /_manage/routes。
     *
     * <p>所有写路径都必须带 {@code revision}，没有绕过乐观锁的后门：
     * GET 路由表（含当前版本）、PUT 整表、POST 单条、DELETE 按 id 或 prefix。
     */
    void handleRoutes(ChannelHandlerContext ctx, FullHttpRequest request) {
        if (HttpMethod.GET.equals(request.method())) {
            GatewayManageApi.sendJson(ctx, HttpResponseStatus.OK, routesStateJson());
            return;
        }
        if (HttpMethod.PUT.equals(request.method())) {
            Map<String, Object> body = JsonCodec.parseObjectMap(ManageRequestSupport.bodyOf(request));
            List<RouteConfig> routes = strictRoutes(body);
            GatewayRuntime.RouteChangeResult result = runtime.applyRoutes(
                    ManageRequestSupport.requiredRevision(body),
                    ManageRequestSupport.operationId(body),
                    routes);
            GatewayManageApi.sendJson(ctx, HttpResponseStatus.OK, changeResponse(result));
            return;
        }
        if (HttpMethod.POST.equals(request.method())) {
            Map<String, Object> body = JsonCodec.parseObjectMap(ManageRequestSupport.bodyOf(request));
            Object routeNode = body.get("route");
            List<Map<String, Object>> rows = routeNode == null
                    ? List.of(body)
                    : objectRows(routeNode instanceof List<?> list ? list : List.of(routeNode));
            Checks.isTrue(!rows.isEmpty(), () -> new IllegalArgumentException("请求体需要路由对象"));
            GatewayRuntime.RouteChangeResult result = runtime.addOrReplaceRoute(
                    ManageRequestSupport.requiredRevision(body),
                    ManageRequestSupport.operationId(body),
                    RouteOverlayStore.toRoutes(rows).get(0));
            GatewayManageApi.sendJson(ctx, HttpResponseStatus.OK, changeResponse(result));
            return;
        }
        if (HttpMethod.DELETE.equals(request.method())) {
            QueryStringDecoder decoder = new QueryStringDecoder(request.uri());
            String key = ManageRequestSupport.firstQuery(decoder, ManageApiPaths.PARAM_ID);
            if (key == null || key.isBlank()) {
                key = ManageRequestSupport.firstQuery(decoder, ManageApiPaths.PARAM_BUSINESS_PREFIX);
            }
            GatewayRuntime.RouteChangeResult result = runtime.removeRoute(
                    ManageRequestSupport.requiredRevision(
                            ManageRequestSupport.firstQuery(decoder, ManageApiPaths.PARAM_REVISION)),
                    ManageRequestSupport.firstQuery(decoder, ManageApiPaths.PARAM_OPERATION_ID),
                    key);
            GatewayManageApi.sendJson(ctx, HttpResponseStatus.OK, changeResponse(result));
            return;
        }
        GatewayManageApi.sendJson(ctx, HttpResponseStatus.METHOD_NOT_ALLOWED,
                JsonCodec.toJson(Map.of("message", "routes 支持 GET/PUT/POST/DELETE")));
    }

    /** 处理 POST /_manage/routes/preview：只回差异与校验结果，不落盘、不生效。 */
    void handleRoutesPreview(ChannelHandlerContext ctx, FullHttpRequest request) {
        if (!HttpMethod.POST.equals(request.method())) {
            GatewayManageApi.sendJson(ctx, HttpResponseStatus.METHOD_NOT_ALLOWED,
                    JsonCodec.toJson(Map.of("message", "routes/preview 只支持 POST")));
            return;
        }
        Map<String, Object> body = JsonCodec.parseObjectMap(ManageRequestSupport.bodyOf(request));
        List<RouteConfig> candidate = strictRoutes(body);
        Map<String, Object> resp = new LinkedHashMap<>();
        resp.put("revision", runtime.getRevision());
        resp.put("appliedOperationId", runtime.getAppliedOperationId());
        resp.put("message", "预览通过，未落盘、未生效");

        List<Map<String, Object>> changes = new ArrayList<>();
        for (RouteDiff.Change change : runtime.previewRoutes(candidate)) {
            Map<String, Object> row = new LinkedHashMap<>();
            row.put("kind", change.kind());
            row.put("routeId", change.routeId());
            row.put("businessPrefix", change.businessPrefix());
            row.put("detail", change.detail());
            changes.add(row);
        }
        resp.put("changes", changes);
        resp.put("changeCount", changes.size());
        GatewayManageApi.sendJson(ctx, HttpResponseStatus.OK, JsonCodec.toJson(resp));
    }

    /**
     * 处理 POST /_manage/routes/targets/weight：放量/停推原语。
     *
     * <p>语义上只改一个版本的权重，内部仍走「整表 + 乐观锁」协议——
     * 读当前整表、定位目标、改权重、整表提交，因此不会和别人的并发修改互相覆盖。
     */
    void handleTargetWeight(ChannelHandlerContext ctx, FullHttpRequest request) {
        if (!HttpMethod.POST.equals(request.method())) {
            GatewayManageApi.sendJson(ctx, HttpResponseStatus.METHOD_NOT_ALLOWED,
                    JsonCodec.toJson(Map.of("message", "routes/targets/weight 只支持 POST")));
            return;
        }
        Map<String, Object> body = JsonCodec.parseObjectMap(ManageRequestSupport.bodyOf(request));
        String routeKey = ManageRequestSupport.text(body.get(ManageApiPaths.PARAM_ROUTE_ID));
        String serviceName = ManageRequestSupport.text(body.get("serviceName"));
        String group = ManageRequestSupport.text(body.get("group"));
        int weight = ManageRequestSupport.intValue(body.get("weight"));
        Checks.isTrue(!routeKey.isBlank(), () -> new IllegalArgumentException("需要 routeId"));
        Checks.isTrue(!serviceName.isBlank(), () -> new IllegalArgumentException("需要 serviceName"));
        Checks.inRange(weight, 0, RouteTarget.MAX_WEIGHT,
                () -> new IllegalArgumentException("weight 必须在 0~" + RouteTarget.MAX_WEIGHT + " 之间"));

        int expectedGeneration = body.containsKey("expectedGeneration")
                ? ManageRequestSupport.intValue(body.get("expectedGeneration"))
                : 0;
        GatewayRuntime.RouteChangeResult result = runtime.adjustTargetWeight(
                ManageRequestSupport.requiredRevision(body),
                ManageRequestSupport.operationId(body),
                routeKey,
                serviceName,
                group,
                weight,
                ManageRequestSupport.text(body.get("expectedResourceUid")),
                expectedGeneration);
        GatewayManageApi.sendJson(ctx, HttpResponseStatus.OK, changeResponse(result));
    }

    /** 处理 POST /_manage/routes/rollback：从最近已应用快照回滚，产生新版本。 */
    void handleRollback(ChannelHandlerContext ctx, FullHttpRequest request) {
        if (!HttpMethod.POST.equals(request.method())) {
            GatewayManageApi.sendJson(ctx, HttpResponseStatus.METHOD_NOT_ALLOWED,
                    JsonCodec.toJson(Map.of("message", "routes/rollback 只支持 POST")));
            return;
        }
        Map<String, Object> body = JsonCodec.parseObjectMap(ManageRequestSupport.bodyOf(request));
        Object toRevision = Checks.isNotNull(
                body.get("toRevision"),
                () -> new IllegalArgumentException("需要 toRevision"));
        GatewayRuntime.RouteChangeResult result = runtime.rollback(
                ManageRequestSupport.requiredRevision(body),
                ManageRequestSupport.operationId(body),
                ManageRequestSupport.intValue(toRevision));
        GatewayManageApi.sendJson(ctx, HttpResponseStatus.OK, changeResponse(result));
    }

    /** 处理 GET /_manage/routes/operations/{operationId}：请求超时后确认是否已执行。 */
    void handleOperationQuery(ChannelHandlerContext ctx, FullHttpRequest request, String path) {
        if (!HttpMethod.GET.equals(request.method())) {
            GatewayManageApi.sendJson(ctx, HttpResponseStatus.METHOD_NOT_ALLOWED,
                    JsonCodec.toJson(Map.of("message", "operations 只支持 GET")));
            return;
        }
        String operationId = path.substring(ManageApiPaths.ROUTES_OPERATIONS.length());
        Checks.isTrue(!operationId.isBlank(), () -> new IllegalArgumentException("需要 operationId"));
        GatewayRuntime.OperationRecord record = runtime.operationOf(operationId);
        Map<String, Object> resp = new LinkedHashMap<>();
        resp.put("operationId", operationId);
        if (record == null) {
            // 没有记录 != 没执行：可能是操作表已淘汰，也可能是压根没提交过
            resp.put("status", "UNKNOWN");
            resp.put("message", "没有可证明的持久回执：可能从未提交或来自旧版本；UNKNOWN 不表示没有执行，禁止换号补做");
        } else {
            resp.put("status", record.status().name());
            resp.put("revision", record.revision());
            resp.put("message", record.message());
            resp.put("atMillis", record.atMillis());
            resp.put("requestHash", record.requestHash());
            resp.put("expiresAtMillis", record.expiresAtMillis());
        }
        resp.put("currentRevision", runtime.getRevision());
        GatewayManageApi.sendJson(ctx, HttpResponseStatus.OK, JsonCodec.toJson(resp));
    }

    /** 变更成功/重放响应。 */
    private static String changeResponse(GatewayRuntime.RouteChangeResult result) {
        Map<String, Object> resp = new LinkedHashMap<>();
        resp.put("status", result.status());
        resp.put("revision", result.revision());
        resp.put("operationId", result.operationId());
        resp.put("message", result.message());
        resp.put("routeCount", result.routes().size());
        resp.put("routes", RouteOverlayStore.toResourceRows(result.routes()));
        return JsonCodec.toJson(resp);
    }

    /**
     * 路由表 + 当前版本号。
     *
     * <p>版本号必须在路由表里一起给出：调用方拿到路由表却不知道版本，就没法安全地提交变更
     * （写路径要求 {@code revision}），只能再猜一次——那才是并发覆盖的根源。
     */
    private String routesStateJson() {
        List<RouteConfig> routes = runtime.getRouteMatcher().listRoutes();
        Map<String, Object> resp = new LinkedHashMap<>();
        resp.put("revision", runtime.getRevision());
        resp.put("appliedOperationId", runtime.getAppliedOperationId());
        resp.put("routeCount", routes.size());
        resp.put("operationReceiptRetentionMillis", RouteOperationStore.RECEIPT_RETENTION_MILLIS);
        resp.put("routes", RouteOverlayStore.toResourceRows(routes));
        return JsonCodec.toJson(resp);
    }

    /** 把 JSON 值收敛成字段表列表：非数组当空，数组里的非对象元素丢弃。 */
    private static List<Map<String, Object>> objectRows(Object value) {
        List<Map<String, Object>> rows = new ArrayList<>();
        if (!(value instanceof List<?> list)) {
            return rows;
        }
        for (Object item : list) {
            if (item instanceof Map<?, ?> map) {
                Map<String, Object> row = new LinkedHashMap<>();
                map.forEach((key, val) -> row.put(String.valueOf(key), val));
                rows.add(row);
            }
        }
        return rows;
    }

    /**
     * 严格解析整表提交里的 {@code routes} 字段。
     *
     * <p>这里刻意不做宽松收敛。字段缺失或拼错键名时若当成「空表」，逐条校验会全部通过，
     * 于是「请求体写错了」变成「清空整张路由表并落盘」——线上全站 404，重启也回不来。
     * 只有显式写 {@code []} 才算「确实要把路由表清空」。
     */
    private static List<RouteConfig> strictRoutes(Map<String, Object> body) {
        Checks.isTrue(body.containsKey(ROUTES_FIELD), () -> new IllegalArgumentException(
                "请求体缺少 " + ROUTES_FIELD + " 字段：整表提交必须显式给出 " + ROUTES_FIELD
                        + " 数组，清空路由表请传 []"));
        Object value = body.get(ROUTES_FIELD);
        if (!(value instanceof List<?> list)) {
            throw new IllegalArgumentException(ROUTES_FIELD + " 必须是数组");
        }
        List<Map<String, Object>> rows = new ArrayList<>(list.size());
        for (Object item : list) {
            if (!(item instanceof Map<?, ?> map)) {
                throw new IllegalArgumentException(ROUTES_FIELD + " 的元素必须是路由对象");
            }
            Map<String, Object> row = new LinkedHashMap<>();
            map.forEach((key, val) -> row.put(String.valueOf(key), val));
            rows.add(row);
        }
        return RouteOverlayStore.toRoutes(rows);
    }
}
