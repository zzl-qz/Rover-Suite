package com.rover.gateway.core.filter;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.netty.handler.codec.http.DefaultHttpRequest;
import io.netty.handler.codec.http.HttpMethod;
import io.netty.handler.codec.http.HttpVersion;
import java.lang.reflect.Field;
import java.util.List;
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

    private static Object readPrivateField(Object target, String name) throws Exception {
        Field field = GatewayRequestContext.class.getDeclaredField(name);
        field.setAccessible(true);
        return field.get(target);
    }
}
