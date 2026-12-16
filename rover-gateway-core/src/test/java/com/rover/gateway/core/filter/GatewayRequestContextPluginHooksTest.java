package com.rover.gateway.core.filter;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.rover.common.constants.HttpConstants;
import com.rover.common.spi.plugin.ResponseHeaderOp;
import com.rover.gateway.core.route.RouteConfig;
import com.rover.gateway.core.route.RouteValidator;
import io.netty.channel.ChannelHandlerContext;
import io.netty.channel.ChannelInboundHandlerAdapter;
import io.netty.channel.embedded.EmbeddedChannel;
import io.netty.handler.codec.http.DefaultFullHttpRequest;
import io.netty.handler.codec.http.FullHttpResponse;
import io.netty.handler.codec.http.HttpHeaderNames;
import io.netty.handler.codec.http.HttpMethod;
import io.netty.handler.codec.http.HttpVersion;
import java.net.InetSocketAddress;
import java.net.SocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

/** 验证 {@link GatewayRequestContext} 插件钩子、懒分配热路径与 {@link RouteConfig} 插件字段拷贝。 */
class GatewayRequestContextPluginHooksTest {

    @Test
    void exposesRequestMetadataHeadersQueryRewriteAndLazyResponseHeaderOps() {
        InetSocketAddress peer = new InetSocketAddress("10.20.30.40", 54321);
        ChannelFixture fixture = ChannelFixture.open(peer);
        try {
            DefaultFullHttpRequest req = new DefaultFullHttpRequest(
                    HttpVersion.HTTP_1_1, HttpMethod.POST, "/api/orders/list?page=2&tag=vip&tag=beta");
            req.headers().set("X-Init", "orig");
            GatewayRequestContext ctx = new GatewayRequestContext(fixture.ctx, req, "/api/orders/list");

            assertEquals("POST", ctx.requestMethod());
            assertEquals("/api/orders/list", ctx.requestPath());
            assertEquals("/api/orders/list?page=2&tag=vip&tag=beta", ctx.requestUri());
            assertEquals("10.20.30.40", ctx.clientIp());
            assertEquals("2", ctx.queryParam("page"));
            assertEquals("vip", ctx.queryParam("tag"));
            assertNull(ctx.queryParam("missing"));
            assertNull(ctx.rewrittenRequestUri());

            // 未登记响应头操作时零分配返回同一个空列表单例
            assertSame(List.of(), ctx.responseHeaderOps());

            ctx.setRequestHeader("X-Init", "updated");
            ctx.addRequestHeader("X-Multi", "a");
            ctx.addRequestHeader("X-Multi", "b");
            ctx.removeRequestHeader("X-Missing");
            assertEquals("updated", ctx.requestHeader("X-Init"));
            assertEquals(List.of("a", "b"), req.headers().getAll("X-Multi"));
            ctx.removeRequestHeader("X-Init");
            assertNull(ctx.requestHeader("X-Init"));

            ctx.setRequestUri("/v2/orders?page=9");
            assertEquals("/v2/orders?page=9", ctx.rewrittenRequestUri());
            assertEquals("/v2/orders?page=9", ctx.requestUri());
            assertEquals("9", ctx.queryParam("page"));
            assertNull(ctx.queryParam("tag"));
            assertThrows(IllegalArgumentException.class, () -> ctx.setRequestUri("   "));

            ctx.addResponseHeaderOp(null);
            assertSame(List.of(), ctx.responseHeaderOps());
            ctx.addResponseHeaderOp(ResponseHeaderOp.set("X-Trace", "t1"));
            ctx.addResponseHeaderOp(ResponseHeaderOp.remove("Server"));
            assertEquals(2, ctx.responseHeaderOps().size());
            assertEquals("X-Trace", ctx.responseHeaderOps().get(0).name());
            assertThrows(
                    UnsupportedOperationException.class,
                    () -> ctx.responseHeaderOps().add(ResponseHeaderOp.remove("Date")));
        } finally {
            fixture.close();
        }
    }

    @Test
    void writeResponseWritesCustomHeadersUtf8BodyAndPreventsDoubleWrite() {
        ChannelFixture fixture = ChannelFixture.open(null);
        try {
            DefaultFullHttpRequest req = new DefaultFullHttpRequest(
                    HttpVersion.HTTP_1_1, HttpMethod.GET, "/api/mock");
            GatewayRequestContext ctx = new GatewayRequestContext(fixture.ctx, req, "/api/mock");

            String jsonBody = "{\"msg\":\"你好\"}";
            Map<String, String> headers = Map.of(
                    "X-Plugin", "mocking",
                    "Content-Length", "9999",
                    "Transfer-Encoding", "chunked");
            ctx.writeResponse(429, HttpConstants.MEDIA_TYPE_JSON_UTF8, headers, jsonBody);
            // 第二次写回必须被 completed CAS 拦截，不能产生第二份响应
            ctx.writeResponse(200, HttpConstants.MEDIA_TYPE_TEXT_UTF8, Map.of(), "second");

            assertTrue(ctx.isCompleted());
            assertEquals(429, ctx.getStatusCode());
            assertEquals("GATEWAY", ctx.responseObservation().responseOrigin());
            assertEquals("FILTER", ctx.responseObservation().failurePhase());

            FullHttpResponse written = fixture.channel.readOutbound();
            assertNotNull(written);
            try {
                assertEquals(429, written.status().code());
                assertEquals(HttpConstants.MEDIA_TYPE_JSON_UTF8, written.headers().get(HttpHeaderNames.CONTENT_TYPE));
                assertEquals("mocking", written.headers().get("X-Plugin"));
                assertFalse(
                        written.headers().contains(HttpHeaderNames.TRANSFER_ENCODING),
                        "写定长响应时必须移除 Transfer-Encoding 防止双帧头冲突");
                byte[] expectedBytes = jsonBody.getBytes(StandardCharsets.UTF_8);
                assertEquals(expectedBytes.length, written.headers().getInt(HttpHeaderNames.CONTENT_LENGTH));
                assertEquals(jsonBody, written.content().toString(StandardCharsets.UTF_8));
            } finally {
                written.release();
            }
            assertNull(fixture.channel.readOutbound(), "已完成的请求不应再写出第二条响应");
        } finally {
            fixture.close();
        }
    }

    @Test
    void writeResponseWithInvalidHeaderLeavesContextIncompleteAndRecoverable() {
        ChannelFixture fixture = ChannelFixture.open(null);
        try {
            DefaultFullHttpRequest req = new DefaultFullHttpRequest(
                    HttpVersion.HTTP_1_1, HttpMethod.GET, "/api/bad-header");
            GatewayRequestContext ctx = new GatewayRequestContext(fixture.ctx, req, "/api/bad-header");

            assertThrows(
                    IllegalArgumentException.class,
                    () -> ctx.writeResponse(200, "text/plain", Map.of("X-Bad", "val\r\nInjected: 1"), "oops"));
            assertFalse(ctx.isCompleted(), "非法响应头抛异常时不能提前将请求标为已完成");
            assertNull(ctx.getStatusCode());
            assertNull(fixture.channel.readOutbound());

            // 后续错误处理路径仍可正常回写 500 响应
            ctx.writeResponse(500, null, null, "internal error");
            assertTrue(ctx.isCompleted());
            assertEquals(500, ctx.getStatusCode());
            FullHttpResponse fallback = fixture.channel.readOutbound();
            assertNotNull(fallback);
            try {
                assertEquals(500, fallback.status().code());
                assertEquals("internal error", fallback.content().toString(StandardCharsets.UTF_8));
            } finally {
                fallback.release();
            }
        } finally {
            fixture.close();
        }
    }

    @Test
    void writeResponseHandlesNullBodyAndServerErrorPhaseSafely() {
        DefaultFullHttpRequest req = new DefaultFullHttpRequest(HttpVersion.HTTP_1_1, HttpMethod.GET, "/api/err");
        GatewayRequestContext ctx = new GatewayRequestContext(null, req, "/api/err");

        assertEquals("", ctx.clientIp());
        ctx.writeResponse(500, null, null, null);
        assertTrue(ctx.isCompleted());
        assertEquals(500, ctx.getStatusCode());
        assertEquals("INTERNAL", ctx.responseObservation().failurePhase());
    }

    @Test
    void routeConfigDefaultsAndCopyRouteDeepCopyPlugins() {
        RouteConfig route = new RouteConfig();
        route.setId("orders");
        route.setBusinessPrefix("/api/orders");
        route.setTargetUrl("http://127.0.0.1:8080");
        route.setPluginConfigId("  shared-auth  ");
        Map<String, Object> keyAuth = new LinkedHashMap<>();
        List<String> keys = new ArrayList<>(List.of("k1"));
        keyAuth.put("keys", keys);
        route.getPlugins().put("key-auth", keyAuth);

        RouteConfig copied = RouteValidator.copyRoute(route);
        assertEquals("shared-auth", copied.getPluginConfigId());
        assertEquals(List.of("k1"), copied.getPlugins().get("key-auth").get("keys"));

        // 修改原路由配置不能污染副本
        keys.add("k2");
        assertEquals(List.of("k1"), copied.getPlugins().get("key-auth").get("keys"));
    }

    private static final class ChannelFixture {
        final EmbeddedChannel channel;
        final ChannelHandlerContext ctx;

        private ChannelFixture(EmbeddedChannel channel, ChannelHandlerContext ctx) {
            this.channel = channel;
            this.ctx = ctx;
        }

        static ChannelFixture open(SocketAddress remoteAddress) {
            final ChannelHandlerContext[] holder = new ChannelHandlerContext[1];
            EmbeddedChannel channel = new EmbeddedChannel(new ChannelInboundHandlerAdapter() {
                @Override
                public void handlerAdded(ChannelHandlerContext ctx) {
                    holder[0] = ctx;
                }
            }) {
                @Override
                public SocketAddress remoteAddress() {
                    return remoteAddress == null ? super.remoteAddress() : remoteAddress;
                }
            };
            return new ChannelFixture(channel, holder[0]);
        }

        void close() {
            channel.finishAndReleaseAll();
        }
    }
}
