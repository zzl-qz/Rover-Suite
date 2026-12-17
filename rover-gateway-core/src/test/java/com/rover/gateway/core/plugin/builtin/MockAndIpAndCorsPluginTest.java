package com.rover.gateway.core.plugin.builtin;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.rover.common.constants.HttpConstants;
import com.rover.common.spi.plugin.ResponseHeaderOp;
import com.rover.common.spi.plugin.RoutePlugin;
import io.netty.buffer.ByteBuf;
import io.netty.buffer.Unpooled;
import io.netty.channel.embedded.EmbeddedChannel;
import io.netty.handler.codec.http.DefaultFullHttpResponse;
import io.netty.handler.codec.http.HttpResponseEncoder;
import io.netty.handler.codec.http.HttpResponseStatus;
import io.netty.handler.codec.http.HttpVersion;
import io.netty.util.AsciiString;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

/** 验证 mock-response、ip-restriction、cors 三个内置插件的正常路径、安全边界与配置校验。 */
class MockAndIpAndCorsPluginTest {

    @Test
    void mockResponseShortCircuitsWithDefaultsAndCustomPayload() {
        MockResponsePluginFactory factory = new MockResponsePluginFactory();

        RoutePlugin defaultPlugin = factory.create(Map.of());
        StubRequestContext defaultCtx = new StubRequestContext();
        defaultPlugin.execute(defaultCtx, defaultCtx.trackingChain()).join();
        assertFalse(defaultCtx.chainInvoked());
        assertTrue(defaultCtx.isCompleted());
        assertEquals(200, defaultCtx.responseStatus());
        assertEquals(HttpConstants.MEDIA_TYPE_JSON_UTF8, defaultCtx.responseContentType());
        assertEquals("", defaultCtx.responseBody());
        assertTrue(defaultCtx.responseHeaders().isEmpty());

        RoutePlugin customPlugin = factory.create(Map.of(
                "status", 201,
                "contentType", "application/json",
                "body", "{\"ok\":true}",
                "headers", Map.of("X-Mock", "yes", "Cache-Control", "no-store")));
        StubRequestContext customCtx = new StubRequestContext();
        customPlugin.execute(customCtx, customCtx.trackingChain()).join();
        assertFalse(customCtx.chainInvoked());
        assertEquals(201, customCtx.responseStatus());
        assertEquals("application/json", customCtx.responseContentType());
        assertEquals("{\"ok\":true}", customCtx.responseBody());
        assertEquals("yes", customCtx.responseHeaders().get("X-Mock"));
        assertEquals("no-store", customCtx.responseHeaders().get("Cache-Control"));
    }

    @Test
    void mockResponseRejectsInvalidConfig() {
        MockResponsePluginFactory factory = new MockResponsePluginFactory();
        assertThrows(IllegalArgumentException.class, () -> factory.create(Map.of("status", 99)));
        assertThrows(IllegalArgumentException.class, () -> factory.create(Map.of("status", 600)));
        assertThrows(IllegalArgumentException.class, () -> factory.create(Map.of("contentType", "  ")));
        assertThrows(IllegalArgumentException.class, () -> factory.create(Map.of(
                "headers", Map.of("X-Test", "bad\r\nInjected: 1"))));
        assertThrows(IllegalArgumentException.class, () -> factory.create(Map.of(
                "headers", Map.of("Bad Header", "val"))));
    }

    @Test
    void ipRestrictionEnforcesIpv4Ipv6CidrBoundariesAndMappedAddresses() {
        IpRestrictionPluginFactory factory = new IpRestrictionPluginFactory();
        RoutePlugin plugin = factory.create(Map.of(
                "whitelist", List.of("10.0.0.0/8", "192.168.1.10/32", "2001:db8:abcd::/45", "::1"),
                "blacklist", List.of("10.0.0.99", "2001:db8:abcd::bad"),
                "status", 403,
                "message", "Denied by IP"));

        // 命中白名单且不在黑名单
        assertAllowed(plugin, "10.255.255.254");
        assertAllowed(plugin, "192.168.1.10");
        assertAllowed(plugin, "::ffff:10.1.2.3");
        assertAllowed(plugin, "2001:db8:abcd::1");
        assertAllowed(plugin, "2001:db8:abcf:ffff::1");
        assertAllowed(plugin, "::1");
        assertAllowed(plugin, "[::1]");

        // 黑名单优先级高于白名单
        assertRejected(plugin, "10.0.0.99", 403, "Denied by IP");
        assertRejected(plugin, "::ffff:10.0.0.99", 403, "Denied by IP");
        assertRejected(plugin, "2001:db8:abcd::bad", 403, "Denied by IP");

        // 越过 CIDR 边界拒绝
        assertRejected(plugin, "11.0.0.1", 403, "Denied by IP");
        assertRejected(plugin, "192.168.1.11", 403, "Denied by IP");
        assertRejected(plugin, "2001:db8:abd0::1", 403, "Denied by IP");
        assertRejected(plugin, "", 403, "Denied by IP");

        // IPv4-mapped IPv6 规则同时匹配纯 IPv4 与 mapped IPv6
        RoutePlugin mappedRule = factory.create(Map.of("whitelist", List.of("::ffff:172.16.0.0/108")));
        assertAllowed(mappedRule, "172.16.5.9");
        assertAllowed(mappedRule, "::ffff:172.16.5.9");
        assertRejected(mappedRule, "172.32.0.1", 403, "Forbidden");

        // 仅黑名单模式：支持带 zone ID 的链路本地 IPv6
        RoutePlugin blacklistOnly = factory.create(Map.of("blacklist", List.of("fe80::1")));
        assertRejected(blacklistOnly, "fe80::1%en0", 403, "Forbidden");
        assertAllowed(blacklistOnly, "fe80::2%en0");
    }

    @Test
    void ipRestrictionRejectsInvalidConfigAndMalformedCidrs() {
        IpRestrictionPluginFactory factory = new IpRestrictionPluginFactory();
        assertThrows(IllegalArgumentException.class, () -> factory.create(Map.of()));
        assertThrows(IllegalArgumentException.class, () -> factory.create(Map.of("whitelist", List.of())));
        assertThrows(IllegalArgumentException.class, () -> factory.create(Map.of("whitelist", List.of("10.0.0.0/33"))));
        assertThrows(IllegalArgumentException.class, () -> factory.create(Map.of("whitelist", List.of("10.0.0.0/-1"))));
        assertThrows(IllegalArgumentException.class, () -> factory.create(Map.of("whitelist", List.of("10.0.0.256"))));
        assertThrows(IllegalArgumentException.class, () -> factory.create(Map.of("whitelist", List.of("192.168.01.1"))));
        assertThrows(IllegalArgumentException.class, () -> factory.create(Map.of("whitelist", List.of("example.com"))));
        assertThrows(IllegalArgumentException.class, () -> factory.create(Map.of("blacklist", List.of("2001:db8::/129"))));
        assertThrows(IllegalArgumentException.class, () -> factory.create(Map.of("blacklist", List.of(":::"))));
        assertThrows(IllegalArgumentException.class, () -> factory.create(Map.of("blacklist", List.of("1:2:3:4::5:6:7:8"))));
    }

    @Test
    void corsHandlesPreflightNormalRequestsCredentialsAndOriginWhitelist() {
        CorsPluginFactory factory = new CorsPluginFactory();

        // 默认通配符配置
        RoutePlugin defaultCors = factory.create(Map.of());
        StubRequestContext noOrigin = new StubRequestContext().method("GET");
        defaultCors.execute(noOrigin, noOrigin.trackingChain()).join();
        assertTrue(noOrigin.chainInvoked());
        assertTrue(noOrigin.responseHeaderOps().isEmpty());

        StubRequestContext preflight = new StubRequestContext()
                .method("OPTIONS")
                .header("Origin", "https://app.example.com")
                .header("Access-Control-Request-Method", "POST");
        defaultCors.execute(preflight, preflight.trackingChain()).join();
        assertFalse(preflight.chainInvoked());
        assertEquals(204, preflight.responseStatus());
        assertEquals("*", preflight.responseHeaders().get("Access-Control-Allow-Origin"));
        assertEquals("3600", preflight.responseHeaders().get("Access-Control-Max-Age"));

        // allowCredentials=true + allowOrigins=["*"] 时安全回显 Origin + Vary: Origin + 请求头
        RoutePlugin credWildcard = factory.create(Map.of(
                "allowOrigins", "*",
                "allowCredentials", true,
                "exposeHeaders", List.of("X-Request-Id", "X-Rate-Limit"),
                "maxAgeSeconds", 600));
        StubRequestContext credPreflight = new StubRequestContext()
                .method("OPTIONS")
                .header("Origin", "https://portal.example.com")
                .header("Access-Control-Request-Method", "PUT")
                .header("Access-Control-Request-Headers", "Authorization, X-Trace");
        credWildcard.execute(credPreflight, credPreflight.trackingChain()).join();
        assertEquals(204, credPreflight.responseStatus());
        assertEquals("https://portal.example.com", credPreflight.responseHeaders().get("Access-Control-Allow-Origin"));
        assertEquals("true", credPreflight.responseHeaders().get("Access-Control-Allow-Credentials"));
        assertEquals("Origin", credPreflight.responseHeaders().get("Vary"));
        assertEquals("Authorization, X-Trace", credPreflight.responseHeaders().get("Access-Control-Allow-Headers"));
        assertEquals("X-Request-Id,X-Rate-Limit", credPreflight.responseHeaders().get("Access-Control-Expose-Headers"));

        // 显式白名单：命中与未命中
        RoutePlugin explicit = factory.create(Map.of(
                "allowOrigins", "https://a.example.com, https://b.example.com",
                "allowCredentials", true));
        StubRequestContext allowedNormal = new StubRequestContext()
                .method("GET")
                .header("Origin", "https://a.example.com");
        explicit.execute(allowedNormal, allowedNormal.trackingChain()).join();
        assertTrue(allowedNormal.chainInvoked());
        assertEquals(
                ResponseHeaderOp.set("Access-Control-Allow-Origin", "https://a.example.com"),
                allowedNormal.responseHeaderOps().get(0));
        assertTrue(allowedNormal.responseHeaderOps().contains(ResponseHeaderOp.add("Vary", "Origin")));
        assertTrue(allowedNormal.responseHeaderOps().contains(ResponseHeaderOp.set("Access-Control-Allow-Credentials", "true")));

        StubRequestContext deniedPreflight = new StubRequestContext()
                .method("OPTIONS")
                .header("Origin", "https://evil.example.com")
                .header("Access-Control-Request-Method", "DELETE");
        explicit.execute(deniedPreflight, deniedPreflight.trackingChain()).join();
        assertFalse(deniedPreflight.chainInvoked());
        assertEquals(204, deniedPreflight.responseStatus());
        assertNull(deniedPreflight.responseHeaders().get("Access-Control-Allow-Origin"));

        StubRequestContext crlfOrigin = new StubRequestContext()
                .method("GET")
                .header("Origin", "https://a.example.com\r\nX-Evil: 1");
        defaultCors.execute(crlfOrigin, crlfOrigin.trackingChain()).join();
        assertTrue(crlfOrigin.chainInvoked());
        assertTrue(crlfOrigin.responseHeaderOps().isEmpty());
    }

    @Test
    void corsRejectsInvalidConfig() {
        CorsPluginFactory factory = new CorsPluginFactory();
        assertThrows(IllegalArgumentException.class, () -> factory.create(Map.of("maxAgeSeconds", -1)));
        assertThrows(IllegalArgumentException.class, () -> factory.create(Map.of("allowOrigins", List.of())));
        assertThrows(IllegalArgumentException.class, () -> factory.create(Map.of("allowOrigins", "   ")));
        assertThrows(IllegalArgumentException.class, () -> factory.create(Map.of("allowMethods", " ")));
    }

    @Test
    void corsPrecompilesAsciiHeadersCachesDynamicOriginOpsAndEncodesIdentically() {
        CorsPluginFactory factory = new CorsPluginFactory();

        // 1. 静态通配符配置：所有预检与常规静态 CORS 头均预编译为 AsciiString，编码字节与 String 完全等价
        RoutePlugin wildcard = factory.create(Map.of(
                "allowOrigins", "*",
                "allowMethods", List.of("GET", "POST"),
                "allowHeaders", List.of("Authorization", "Content-Type"),
                "exposeHeaders", List.of("X-Request-Id"),
                "maxAgeSeconds", 1800));
        CorsPluginFactory.CorsPlugin wildcardImpl =
                assertInstanceOf(CorsPluginFactory.CorsPlugin.class, wildcard);
        assertEquals(5, wildcardImpl.staticPreflightAsciiHeaders().length);
        assertEquals(2, wildcardImpl.staticNormalAsciiHeaders().length);

        DefaultFullHttpResponse asciiResp = new DefaultFullHttpResponse(
                HttpVersion.HTTP_1_1, HttpResponseStatus.NO_CONTENT, Unpooled.EMPTY_BUFFER);
        DefaultFullHttpResponse plainResp = new DefaultFullHttpResponse(
                HttpVersion.HTTP_1_1, HttpResponseStatus.NO_CONTENT, Unpooled.EMPTY_BUFFER);
        try {
            for (CorsPluginFactory.AsciiHeaderPair pair : wildcardImpl.staticPreflightAsciiHeaders()) {
                assertInstanceOf(AsciiString.class, pair.name());
                assertInstanceOf(AsciiString.class, pair.value());
                pair.applySetTo(asciiResp.headers());
                plainResp.headers().set(pair.name().toString(), pair.value().toString());
            }
            assertEquals(encodeResponse(plainResp), encodeResponse(asciiResp));
        } finally {
            asciiResp.release();
            plainResp.release();
        }

        // 2. allowCredentials=true + allowOrigins=*：动态回显 Origin 命中缓存复用同一 ResponseHeaderOp
        RoutePlugin credWildcard = factory.create(Map.of(
                "allowOrigins", "*",
                "allowCredentials", true,
                "exposeHeaders", "X-Trace-Id"));
        CorsPluginFactory.CorsPlugin credImpl =
                assertInstanceOf(CorsPluginFactory.CorsPlugin.class, credWildcard);
        for (CorsPluginFactory.AsciiHeaderPair pair : credImpl.dynamicNormalExtraAsciiHeaders()) {
            assertInstanceOf(AsciiString.class, pair.name());
            assertInstanceOf(AsciiString.class, pair.value());
        }

        StubRequestContext req1 = new StubRequestContext().method("GET").header("Origin", "https://web.example.com");
        StubRequestContext req2 = new StubRequestContext()
                .method("GET")
                .header("Origin", new String("https://web.example.com"));
        credWildcard.execute(req1, req1.trackingChain()).join();
        credWildcard.execute(req2, req2.trackingChain()).join();
        assertEquals(4, req1.responseHeaderOps().size());
        assertSame(req1.responseHeaderOps().get(0), req2.responseHeaderOps().get(0),
                "动态回显 Origin 应命中缓存复用不可变 ResponseHeaderOp");
        assertSame(req1.responseHeaderOps().get(1), req2.responseHeaderOps().get(1));
        assertSame(req1.responseHeaderOps().get(2), req2.responseHeaderOps().get(2));
        assertSame(req1.responseHeaderOps().get(3), req2.responseHeaderOps().get(3));
    }

    private static String encodeResponse(DefaultFullHttpResponse response) {
        EmbeddedChannel channel = new EmbeddedChannel(new HttpResponseEncoder());
        try {
            channel.writeOutbound(response.retainedDuplicate());
            ByteBuf encoded = channel.readOutbound();
            try {
                return encoded.toString(StandardCharsets.ISO_8859_1);
            } finally {
                encoded.release();
            }
        } finally {
            channel.finishAndReleaseAll();
        }
    }

    private static void assertAllowed(RoutePlugin plugin, String clientIp) {
        StubRequestContext ctx = new StubRequestContext().clientIp(clientIp);
        plugin.execute(ctx, ctx.trackingChain()).join();
        assertTrue(ctx.chainInvoked(), "预期放行 IP: " + clientIp);
        assertFalse(ctx.isCompleted());
    }

    private static void assertRejected(RoutePlugin plugin, String clientIp, int status, String message) {
        StubRequestContext ctx = new StubRequestContext().clientIp(clientIp);
        plugin.execute(ctx, ctx.trackingChain()).join();
        assertFalse(ctx.chainInvoked(), "预期拒绝 IP: " + clientIp);
        assertTrue(ctx.isCompleted());
        assertEquals(status, ctx.responseStatus());
        assertEquals(message, ctx.responseBody());
    }
}
