package com.rover.gateway.core.manage;

import com.rover.common.constants.ManageApiPaths;
import com.rover.common.json.JsonCodec;
import com.rover.common.manage.ManageApiException;
import com.rover.gateway.core.config.GatewayConfigActionStore;
import com.rover.gateway.core.runtime.GatewayRuntime;
import io.netty.channel.ChannelHandlerContext;
import io.netty.handler.codec.http.FullHttpRequest;
import io.netty.handler.codec.http.HttpMethod;
import io.netty.handler.codec.http.HttpResponseStatus;
import java.util.LinkedHashMap;
import java.util.Map;

/** 处理 Gateway 受控配置动作与回执查询端点（/_manage/config-actions）。 */
final class ManageConfigActionHandler {

    /** Gateway authenticates the Admin service token; human approval identity lives in Admin audit. */
    private static final String CONFIG_ACTION_PRINCIPAL = "rover-admin";
    private static final String CONFIG_ACTIONS_ITEM_PREFIX = ManageApiPaths.CONFIG_ACTIONS + "/";

    private final GatewayRuntime runtime;

    ManageConfigActionHandler(GatewayRuntime runtime) {
        this.runtime = runtime;
    }

    void handle(ChannelHandlerContext ctx, FullHttpRequest request, String path) {
        if (HttpMethod.POST.equals(request.method()) && ManageApiPaths.CONFIG_ACTIONS.equals(path)) {
            Map<String, Object> body = JsonCodec.parseObjectMap(ManageRequestSupport.bodyOf(request));
            GatewayConfigActionStore.Receipt receipt;
            try {
                receipt = runtime.getConfigActionStore().execute(
                        ManageRequestSupport.text(body.get("operationId")),
                        ManageRequestSupport.text(body.get("key")),
                        ManageRequestSupport.text(body.get("expectedValue")),
                        ManageRequestSupport.text(body.get("desiredValue")),
                        CONFIG_ACTION_PRINCIPAL);
            } catch (GatewayConfigActionStore.IdempotencyConflictException ex) {
                throw new ManageApiException(HttpResponseStatus.CONFLICT, ex.getMessage());
            }
            GatewayManageApi.sendJson(ctx, HttpResponseStatus.OK, JsonCodec.toJson(toReceiptPayload(receipt)));
            return;
        }
        if (HttpMethod.GET.equals(request.method()) && path.startsWith(CONFIG_ACTIONS_ITEM_PREFIX)) {
            String operationId = path.substring(CONFIG_ACTIONS_ITEM_PREFIX.length());
            GatewayConfigActionStore.Receipt receipt = runtime.getConfigActionStore().query(operationId);
            if (receipt == null) {
                GatewayManageApi.sendJson(ctx, HttpResponseStatus.NOT_FOUND,
                        JsonCodec.toJson(Map.of("operationId", operationId, "status", "UNKNOWN")));
            } else {
                GatewayManageApi.sendJson(ctx, HttpResponseStatus.OK, JsonCodec.toJson(toReceiptPayload(receipt)));
            }
            return;
        }
        GatewayManageApi.sendJson(ctx, HttpResponseStatus.METHOD_NOT_ALLOWED,
                JsonCodec.toJson(Map.of("message", "config actions support POST collection and GET receipt")));
    }

    private static Map<String, Object> toReceiptPayload(GatewayConfigActionStore.Receipt receipt) {
        Map<String, Object> body = new LinkedHashMap<>(receipt.result());
        body.put("operationId", receipt.operationId());
        body.put("key", receipt.configKey());
        body.put("actor", receipt.actor());
        body.put("status", receipt.status());
        body.put("replayed", receipt.replayed());
        body.put("expectedValue", receipt.expectedValue());
        body.put("desiredValue", receipt.desiredValue());
        body.put("createdAtMillis", receipt.createdAtMillis());
        body.put("updatedAtMillis", receipt.updatedAtMillis());
        // The current shared Admin token authenticates the caller, not this caller-supplied name.
        body.put("actorAuthenticated", false);
        return body;
    }
}
