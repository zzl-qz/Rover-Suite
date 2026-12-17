package com.rover.gateway.core.filter;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.rover.gateway.core.plugin.builtin.JwtAuthPluginFactory;
import com.rover.gateway.core.plugin.builtin.KeyAuthPluginFactory;
import com.rover.gateway.core.plugin.waf.WafPlugin;
import com.rover.gateway.core.proxy.HttpProxyClient;
import com.rover.gateway.core.route.RouteTarget;
import io.netty.handler.codec.http.DefaultHttpRequest;
import io.netty.handler.codec.http.HttpMethod;
import io.netty.handler.codec.http.HttpVersion;
import java.lang.reflect.Field;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

/** 验证 {@link GatewayRequestContext} 集合字段懒分配与公开 API 契约兼容性。 */
class GatewayRequestContextLazyAllocTest {

    @Test
    void freshContextKeepsCollectionsNullUntilWritten() throws Exception {
        DefaultHttpRequest req = new DefaultHttpRequest(HttpVersion.HTTP_1_1, HttpMethod.GET, "/api/items");
        GatewayRequestContext ctx = new GatewayRequestContext(null, req, "/api/items");
        ctx.setTraceEnabled(false);

        assertNull(ctx.getAttribute("missing"));
        assertEquals(0L, ctx.phaseCostSumNanos());
        assertSame(List.of(), ctx.phaseCostsMillis());
        assertSame(List.of(), ctx.getAttempts());
        assertTrue(ctx.responseObservation().attempts().isEmpty());

        // traceEnabled=false 时 markPhase 空转且不触发 phases 分配
        ctx.markPhase("receive", 5_000_000L);
        assertEquals(0L, ctx.phaseCostSumNanos());
        assertSame(List.of(), ctx.phaseCostsMillis());

        assertNull(readPrivateField(ctx, "attributes"), "未写入前 attributes 应保持 null");
        assertNull(readPrivateField(ctx, "phases"), "未记录阶段前 phases 应保持 null");
        assertNull(readPrivateField(ctx, "attempts"), "未记录上游尝试前 attempts 应保持 null");

        // 开启 trace 后按需分配 phases 并准确汇总
        ctx.setTraceEnabled(true);
        ctx.markPhase("receive", 2_000_000L);
        ctx.markPhase("proxy", 3_000_000L);
        assertNotNull(readPrivateField(ctx, "phases"));
        assertEquals(5_000_000L, ctx.phaseCostSumNanos());
        assertEquals(2, ctx.phaseCostsMillis().size());
        assertEquals(2L, ctx.phaseCostsMillis().get(0).getCostMs());
        assertEquals(3L, ctx.phaseCostsMillis().get(1).getCostMs());
    }

    @Test
    void getAttributesRemainsMutableAndConsistentWithSetAttribute() throws Exception {
        DefaultHttpRequest req = new DefaultHttpRequest(HttpVersion.HTTP_1_1, HttpMethod.GET, "/api/attr");
        GatewayRequestContext ctx = new GatewayRequestContext(null, req, "/api/attr");

        // 外部直接通过 getAttributes().put(...) 写入不得抛 NPE 或 UnsupportedOperationException
        ctx.getAttributes().put("direct", "ok");
        assertEquals("ok", ctx.getAttribute("direct"));

        ctx.setAttribute("viaSetter", 42);
        assertEquals(42, ctx.getAttributes().get("viaSetter"));
        assertNotNull(readPrivateField(ctx, "attributes"));
    }

    @Test
    void hotBuiltInAttributesAvoidHashMapAllocationAndSyncWithGetAttributesView() throws Exception {
        DefaultHttpRequest req = new DefaultHttpRequest(HttpVersion.HTTP_1_1, HttpMethod.GET, "/api/users/42");
        GatewayRequestContext ctx = new GatewayRequestContext(null, req, "/api/users/42");

        Map<String, String> pathParams = Map.of("id", "42");
        Map<String, Object> jwtClaims = Map.of("sub", "alice", "role", "admin");

        ctx.setAttribute(GatewayContextKeys.TRACE_ID, "trace-001");
        ctx.setAttribute(GatewayContextKeys.PATH_PARAMS, pathParams);
        ctx.setAttribute(KeyAuthPluginFactory.ATTR_CONSUMER, "tenant-a");
        ctx.setAttribute(JwtAuthPluginFactory.ATTR_CLAIMS, jwtClaims);
        ctx.setAttribute(JwtAuthPluginFactory.ATTR_SUBJECT, "alice");
        ctx.setAttribute(WafPlugin.ATTR_WAF_HIT, "sqli:union");

        assertEquals("trace-001", ctx.getAttribute(GatewayContextKeys.TRACE_ID));
        assertSame(pathParams, ctx.getAttribute(GatewayContextKeys.PATH_PARAMS));
        assertEquals("tenant-a", ctx.getAttribute(KeyAuthPluginFactory.ATTR_CONSUMER));
        assertSame(jwtClaims, ctx.getAttribute(JwtAuthPluginFactory.ATTR_CLAIMS));
        assertEquals("alice", ctx.getAttribute(JwtAuthPluginFactory.ATTR_SUBJECT));
        assertEquals("sqli:union", ctx.getAttribute(WafPlugin.ATTR_WAF_HIT));
        assertNull(ctx.getAttribute(null));
        assertNull(readPrivateField(ctx, "attributes"),
                "所有内置热点属性写入与读取不得触发 HashMap 分配");

        // 首次调用 getAttributes() 应把全部热点槽位物化到可变 Map 中，且后续双向读写一致
        Map<String, Object> attrs = ctx.getAttributes();
        assertNotNull(readPrivateField(ctx, "attributes"));
        assertEquals("trace-001", attrs.get(GatewayContextKeys.TRACE_ID));
        assertSame(pathParams, attrs.get(GatewayContextKeys.PATH_PARAMS));
        assertEquals("tenant-a", attrs.get(KeyAuthPluginFactory.ATTR_CONSUMER));
        assertSame(jwtClaims, attrs.get(JwtAuthPluginFactory.ATTR_CLAIMS));
        assertEquals("alice", attrs.get(JwtAuthPluginFactory.ATTR_SUBJECT));
        assertEquals("sqli:union", attrs.get(WafPlugin.ATTR_WAF_HIT));

        attrs.put(GatewayContextKeys.TRACE_ID, "trace-002");
        assertEquals("trace-002", ctx.getAttribute(GatewayContextKeys.TRACE_ID));

        attrs.remove(KeyAuthPluginFactory.ATTR_CONSUMER);
        assertNull(ctx.getAttribute(KeyAuthPluginFactory.ATTR_CONSUMER));

        ctx.setAttribute(GatewayContextKeys.TRACE_ID, "trace-003");
        assertEquals("trace-003", attrs.get(GatewayContextKeys.TRACE_ID));
        assertFalse(attrs.containsKey(KeyAuthPluginFactory.ATTR_CONSUMER));
    }

    @Test
    void singleForwardAttemptAvoidsArrayListAllocationAndUpgradesOnRetry() throws Exception {
        DefaultHttpRequest req = new DefaultHttpRequest(HttpVersion.HTTP_1_1, HttpMethod.GET, "/api/orders");
        GatewayRequestContext ctx = new GatewayRequestContext(null, req, "/api/orders");
        RouteTarget target = new RouteTarget("orders-svc", "DEFAULT", 100);

        HttpProxyClient.ProxyResult first = HttpProxyClient.ProxyResult.upstream(200, 3L);
        ctx.recordAttempt("10.0.0.1:8080", target, first);

        assertNull(readPrivateField(ctx, "attempts"), "单次转发无重试时不应分配 ArrayList");
        assertEquals(1, ctx.getAttempts().size());
        assertSame(ctx.getAttempts(), ctx.responseObservation().attempts(),
                "单次尝试应零拷贝复用不可变单元素视图");
        assertEquals("10.0.0.1:8080", ctx.getAttempts().get(0).hostPort());

        HttpProxyClient.ProxyResult second = HttpProxyClient.ProxyResult.upstream(200, 5L);
        ctx.recordAttempt("10.0.0.2:8080", target, second);
        assertNotNull(readPrivateField(ctx, "attempts"), "重试发生第二次尝试后应升级为多元素列表");
        assertEquals(2, ctx.getAttempts().size());
        assertEquals("10.0.0.1:8080", ctx.getAttempts().get(0).hostPort());
        assertEquals("10.0.0.2:8080", ctx.getAttempts().get(1).hostPort());
        assertEquals(2, ctx.responseObservation().attempts().size());
    }

    @Test
    void requestHeaderMutationRejectsCrlfInjection() {
        DefaultHttpRequest req = new DefaultHttpRequest(HttpVersion.HTTP_1_1, HttpMethod.GET, "/api/safe");
        GatewayRequestContext ctx = new GatewayRequestContext(null, req, "/api/safe");

        assertThrows(IllegalArgumentException.class, () -> ctx.setRequestHeader("X-Bad", "ok\r\nEvil: 1"));
        assertThrows(IllegalArgumentException.class, () -> ctx.addRequestHeader("X-Bad\nName", "ok"));
        assertThrows(IllegalArgumentException.class, () -> ctx.setRequestHeader("X-Null", "a\0b"));
    }

    private static Object readPrivateField(Object target, String name) throws Exception {
        Field field = GatewayRequestContext.class.getDeclaredField(name);
        field.setAccessible(true);
        return field.get(target);
    }
}
