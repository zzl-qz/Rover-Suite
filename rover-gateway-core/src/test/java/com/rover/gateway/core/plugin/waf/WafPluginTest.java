package com.rover.gateway.core.plugin.waf;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.rover.common.spi.filter.FilterChain;
import com.rover.common.spi.filter.RequestContext;
import com.rover.common.spi.plugin.PluginMetadata;
import com.rover.common.spi.plugin.RoutePlugin;
import com.rover.common.spi.plugin.RoutePluginConstants;
import com.rover.gateway.core.filter.GatewayRequestContext;
import com.rover.gateway.core.plugin.builtin.WafPluginFactory;
import io.netty.buffer.Unpooled;
import io.netty.channel.ChannelInboundHandlerAdapter;
import io.netty.channel.embedded.EmbeddedChannel;
import io.netty.handler.codec.http.DefaultFullHttpRequest;
import io.netty.handler.codec.http.DefaultHttpRequest;
import io.netty.handler.codec.http.HttpHeaderNames;
import io.netty.handler.codec.http.HttpMethod;
import io.netty.handler.codec.http.HttpVersion;
import java.nio.charset.StandardCharsets;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.atomic.AtomicBoolean;
import org.junit.jupiter.api.Test;

/**
 * {@link WafPluginFactory} 与 {@link WafPlugin} 全量测试：
 * 覆盖 6 类内置规则集正负样本、观测/拦截双模式、自定义关键词、配置校验、ReDoS 免疫与十万级吞吐基准。
 */
class WafPluginTest {

    private final WafPluginFactory factory = new WafPluginFactory();

    @Test
    void exposesExpectedFactoryMetadata() {
        assertEquals("waf", factory.name());
        assertEquals(120, factory.defaultPriority());
        PluginMetadata metadata = factory.metadata();
        assertEquals("waf", metadata.name());
        assertEquals(120, metadata.defaultPriority());
        assertEquals(RoutePluginConstants.SOURCE_BUILTIN, metadata.source());
    }

    @Test
    void blocksAllSixBuiltinRulesetsIncludingEncodedAndMixedCasePayloads() {
        RoutePlugin plugin = factory.create(Map.of());

        // 1. sqli
        assertBlocked(plugin, ctx("/api/users?id=1+UnIoN+SeLeCt+username,password+FROM+users"), "sqli:");
        assertBlocked(plugin, ctx("/api/login?user=%27%20or%20%271%27%3d%271"), "sqli:");
        assertBlocked(plugin, ctx("/api/items?q=1;+DROP+TABLE+users"), "sqli:");
        assertBlocked(plugin, ctx("/api/items?id=1+AND+sleep(5)"), "sqli:");
        assertBlocked(plugin, ctx("/api/items?id=benchmark(1000000,md5(1))"), "sqli:");
        assertBlocked(plugin, ctx("/api/items?q=information_schema.tables"), "sqli:");
        assertBlocked(plugin, ctx("/api/items?q=1;+WAITFOR+DELAY+'0:0:5'"), "sqli:");

        // 2. xss
        assertBlocked(plugin, ctx("/api/search?q=%3cscript%3ealert(1)%3c/script%3e"), "xss:");
        assertBlocked(plugin, ctx("/api/redirect?next=JaVaScRiPt:alert(1)"), "xss:");
        assertBlocked(plugin, ctx("/api/profile?bio=<img+src=x+onerror=alert(1)>"), "xss:");
        assertBlocked(plugin, ctx("/api/profile?bio=<svg/onload=alert(1)>"), "xss:");
        assertBlocked(plugin, ctx("/api/page").header("Referer", "https://evil.example/?x=document.cookie"), "xss:");

        // 3. path-traversal
        assertBlocked(plugin, ctx("/static/%2e%2e%2f%2e%2e%2fetc/passwd"), "path-traversal:");
        assertBlocked(plugin, ctx("/static/%252e%252e%252fsecret"), "path-traversal:");
        assertBlocked(plugin, ctx("/download?file=..\\..\\windows\\win.ini"), "path-traversal:");
        assertBlocked(plugin, ctx("/files?path=/etc/shadow"), "path-traversal:");
        assertBlocked(plugin, ctx("/files?path=/proc/self/environ"), "path-traversal:");

        // 4. cmd-injection
        assertBlocked(plugin, ctx("/api/ping?host=127.0.0.1;+cat+/etc/hosts"), "cmd-injection:");
        assertBlocked(plugin, ctx("/api/ping?host=localhost+|+cat+README"), "cmd-injection:");
        assertBlocked(plugin, ctx("/api/exec?arg=$(whoami)"), "cmd-injection:");
        assertBlocked(plugin, ctx("/api/exec?arg=`id`"), "cmd-injection:");
        assertBlocked(plugin, ctx("/api/exec?shell=/bin/bash"), "cmd-injection:");
        assertBlocked(plugin, ctx("/api/exec?shell=powershell+-enc+abc"), "cmd-injection:");

        // 5. ssrf
        assertBlocked(plugin, ctx("/api/fetch?url=http://169.254.169.254/latest/meta-data/"), "ssrf:");
        assertBlocked(plugin, ctx("/api/fetch?url=http://metadata.google.internal/computeMetadata/v1/"), "ssrf:");
        assertBlocked(plugin, ctx("/api/fetch?url=http://100.100.100.200/latest/meta-data/"), "ssrf:");

        // 6. scanner
        assertBlocked(plugin, ctx("/api/users").header("User-Agent", "sqlmap/1.8.2#stable"), "scanner:");
        assertBlocked(plugin, ctx("/api/users").header("User-Agent", "Mozilla/5.0 Nikto/2.1.6"), "scanner:");
        assertBlocked(plugin, ctx("/api/users").header("User-Agent", "Acunetix-Product"), "scanner:");
        assertBlocked(plugin, ctx("/api/users").header("User-Agent", "masscan/1.3"), "scanner:");
        assertBlocked(plugin, ctx("/api/users").header("User-Agent", "Nessus SOAP"), "scanner:");
    }

    @Test
    void allowsNormalBusinessTrafficWithZeroFalsePositives() {
        RoutePlugin plugin = factory.create(Map.of());

        List<TestRequestContext> cleanRequests = List.of(
                ctx("/api/users/123?page=1&sort=desc")
                        .header("User-Agent",
                                "Mozilla/5.0 (Macintosh; Intel Mac OS X 10_15_7) AppleWebKit/537.36 Chrome/128.0.0.0")
                        .header("Referer", "https://console.example.com/users?tab=active")
                        .header("X-Forwarded-For", "127.0.0.1, 10.20.30.40")
                        .header("Cookie", "session_id=abc123+xyz==; id=42; cat=persian; theme=dark; update=1"),
                ctx("/api/v2/orders/98765?status=paid&q=union+station&limit=20&offset=0")
                        .header("User-Agent", "okhttp/4.12.0")
                        .header("Referer", "http://localhost:3000/orders"),
                ctx("/api/v1/environments/prod?sleep=false&discount=100%25&lang=zh-CN")
                        .header("User-Agent", "curl/8.7.1")
                        .header("Cookie", "locale=zh_CN; pref=compact"),
                ctx("/api/articles/how-to-build-a-gateway?tags=java,netty&author=alice")
                        .header("User-Agent", "PostmanRuntime/7.40.0"));

        for (TestRequestContext context : cleanRequests) {
            plugin.execute(context, context.trackingChain()).join();
            assertTrue(context.chainInvoked(), "正常请求不应被拦截: " + context.requestUri());
            assertFalse(context.isCompleted());
            assertNull(context.responseStatus());
            assertNull(context.getAttribute(WafPluginFactory.ATTR_WAF_HIT));
        }
    }

    @Test
    void supportsLogObserveOnlyModeAndCustomRejectResponse() {
        RoutePlugin logPlugin = factory.create(Map.of("mode", "log"));
        TestRequestContext logCtx = ctx("/api/users?id=1+union+select+1");
        logPlugin.execute(logCtx, logCtx.trackingChain()).join();
        assertTrue(logCtx.chainInvoked(), "log 模式应放行请求");
        assertFalse(logCtx.isCompleted());
        assertNull(logCtx.responseStatus());
        assertEquals("sqli:union select", logCtx.getAttribute(WafPluginFactory.ATTR_WAF_HIT));

        RoutePlugin blockPlugin = factory.create(Map.of(
                "mode", "block",
                "status", 429,
                "message", "Request Denied By Security Policy"));
        TestRequestContext blockCtx = ctx("/api/users?id=1+union+select+1");
        blockPlugin.execute(blockCtx, blockCtx.trackingChain()).join();
        assertFalse(blockCtx.chainInvoked(), "block 模式应短路拒绝请求");
        assertTrue(blockCtx.isCompleted());
        assertEquals(429, blockCtx.responseStatus());
        assertEquals("Request Denied By Security Policy", blockCtx.responseBody());
        assertEquals("sqli:union select", blockCtx.getAttribute(WafPluginFactory.ATTR_WAF_HIT));
    }

    @Test
    void supportsRulesetSelectionCustomKeywordsAndFieldToggles() {
        RoutePlugin sqliOnly = factory.create(Map.of(
                "rulesets", List.of("sqli"),
                "customKeywords", List.of("forbidden-internal-token", "绝密配置")));

        // XSS 未启用时放行
        TestRequestContext xssCtx = ctx("/api/comment?body=<script>alert(1)</script>");
        sqliOnly.execute(xssCtx, xssCtx.trackingChain()).join();
        assertTrue(xssCtx.chainInvoked());

        // 自定义 ASCII 与 UTF-8 关键词命中
        assertBlocked(sqliOnly, ctx("/api/export?token=FORBIDDEN-INTERNAL-TOKEN"), "custom:forbidden-internal-token");
        assertBlocked(sqliOnly, ctx("/api/export?q=获取绝密配置"), "custom:绝密配置");

        // 仅 customKeywords（rulesets 为空列表）也可工作
        RoutePlugin customOnly = factory.create(Map.of(
                "rulesets", List.of(),
                "customKeywords", List.of("canary-ban"),
                "inspectPath", false,
                "inspectQuery", false,
                "inspectHeaders", List.of("X-Custom-Header")));
        TestRequestContext pathHitIgnored = ctx("/canary-ban?x=canary-ban");
        customOnly.execute(pathHitIgnored, pathHitIgnored.trackingChain()).join();
        assertTrue(pathHitIgnored.chainInvoked());

        assertBlocked(customOnly, ctx("/api/ok").header("X-Custom-Header", "prefix-CANARY-BAN"), "custom:canary-ban");

        // maxInspectChars 生效：超过截断长度后的字符不再扫描
        RoutePlugin capped = factory.create(Map.of(
                "rulesets", List.of("xss"),
                "maxInspectChars", 64));
        TestRequestContext longCleanPrefix = ctx("/api/ok?q=" + "a".repeat(80) + "<script>");
        capped.execute(longCleanPrefix, longCleanPrefix.trackingChain()).join();
        assertTrue(longCleanPrefix.chainInvoked());
    }

    @Test
    void rejectsInvalidConfigurationsAtCompileTime() {
        assertThrows(IllegalArgumentException.class,
                () -> factory.create(Map.of("rulesets", List.of("unknown-ruleset"))));
        assertThrows(IllegalArgumentException.class,
                () -> factory.create(Map.of("rulesets", List.of("   "))));
        assertThrows(IllegalArgumentException.class,
                () -> factory.create(Map.of("mode", "enforce")));
        assertThrows(IllegalArgumentException.class,
                () -> factory.create(Map.of("rulesets", List.of())));
        assertThrows(IllegalArgumentException.class,
                () -> factory.create(Map.of("customKeywords", List.of("   "))));
        assertThrows(IllegalArgumentException.class,
                () -> factory.create(Map.of("maxInspectChars", 63)));
        assertThrows(IllegalArgumentException.class,
                () -> factory.create(Map.of("maxInspectChars", 65537)));
        assertThrows(IllegalArgumentException.class,
                () -> factory.create(Map.of("status", 200)));
        assertThrows(IllegalArgumentException.class,
                () -> factory.create(Map.of("status", 600)));
        assertThrows(IllegalArgumentException.class,
                () -> factory.create(Map.of("inspectHeaders", List.of("Bad:Header"))));
    }

    @Test
    void redosImmunityScans100KbAdversarialPayloadsUnderFiveMillis() {
        WafPlugin plugin = (WafPlugin) factory.create(Map.of("maxInspectChars", 65536));
        AhoCorasickMatcher matcher = plugin.matcher();

        String repeatedA = "a".repeat(100_000);
        String repeatedOr = "' or ".repeat(10_000);
        String repeatedUnion = "union ".repeat(20_000);
        String repeatedScript = "<scr".repeat(25_000);

        // 预热 JIT，避免冷启动编译噪声影响纳秒级计时
        for (int i = 0; i < 20; i++) {
            assertNull(matcher.findFirst(repeatedA));
            assertNull(matcher.findFirst(repeatedOr));
            assertNull(matcher.findFirst(repeatedUnion));
            assertNull(matcher.findFirst(repeatedScript));
        }

        long t1 = measureMillis(() -> assertNull(matcher.findFirst(repeatedA)));
        long t2 = measureMillis(() -> assertNull(matcher.findFirst(repeatedOr)));
        long t3 = measureMillis(() -> assertNull(matcher.findFirst(repeatedUnion)));
        long t4 = measureMillis(() -> assertNull(matcher.findFirst(repeatedScript)));

        TestRequestContext largeCtx = ctx("/api/search?q=" + repeatedOr);
        // 同步预热 WafPlugin + WafNormalizer 完整链路，消除首次冷编译噪声
        for (int i = 0; i < 20; i++) {
            largeCtx.resetResponse();
            plugin.execute(largeCtx, largeCtx.trackingChain()).join();
            assertTrue(largeCtx.chainInvoked());
        }
        long t5 = measureMillis(() -> {
            largeCtx.resetResponse();
            plugin.execute(largeCtx, largeCtx.trackingChain()).join();
            assertTrue(largeCtx.chainInvoked());
        });

        System.out.printf(
                "WAF ReDoS immunity timings: a*100k=%dms, \"' or \"*10k=%dms, \"union \"*20k=%dms, "
                        + "\"<scr\"*25k=%dms, plugin(64KB)=%dms%n",
                t1, t2, t3, t4, t5);

        assertTrue(t1 < 5, "100KB repeated 'a' scan exceeded 5ms: " + t1 + "ms");
        assertTrue(t2 < 5, "50KB repeated \"' or \" scan exceeded 5ms: " + t2 + "ms");
        assertTrue(t3 < 5, "120KB repeated \"union \" scan exceeded 5ms: " + t3 + "ms");
        assertTrue(t4 < 5, "100KB repeated \"<scr\" scan exceeded 5ms: " + t4 + "ms");
        assertTrue(t5 < 5, "64KB WafPlugin end-to-end scan exceeded 5ms: " + t5 + "ms");
    }

    @Test
    void throughputBenchmarkScans100kCleanRequestsWellUnderHalfSecond() {
        WafPlugin plugin = (WafPlugin) factory.create(Map.of());
        TestRequestContext cleanCtx = ctx("/api/v1/users/123456/orders?page=2&size=20&sort=created_at_desc&status=paid")
                .header("User-Agent",
                        "Mozilla/5.0 (Macintosh; Intel Mac OS X 10_15_7) AppleWebKit/537.36 Chrome/128.0.0.0")
                .header("Referer", "https://shop.example.com/account/orders?filter=recent")
                .header("X-Forwarded-For", "203.0.113.42, 10.0.0.15")
                .header("Cookie", "sid=9f8e7d6c5b4a3210; uid=123456; locale=zh_CN; theme=light");
        FilterChain noopChain = context -> CompletableFuture.completedFuture(null);

        // JIT 预热
        for (int i = 0; i < 10_000; i++) {
            plugin.execute(cleanCtx, noopChain);
        }

        int iterations = 100_000;
        long startNanos = System.nanoTime();
        for (int i = 0; i < iterations; i++) {
            plugin.execute(cleanCtx, noopChain);
        }
        long elapsedNanos = System.nanoTime() - startNanos;
        double elapsedMillis = elapsedNanos / 1_000_000.0;
        double qps = iterations / (elapsedNanos / 1_000_000_000.0);

        System.out.printf(
                "WAF throughput benchmark: %d clean requests (path+query+4 headers) in %.2f ms (%.0f req/s, "
                        + "states=%d, rules=%d)%n",
                iterations,
                elapsedMillis,
                qps,
                plugin.matcher().stateCount(),
                plugin.matcher().ruleCount());

        assertFalse(cleanCtx.isCompleted());
        assertNull(cleanCtx.getAttribute(WafPluginFactory.ATTR_WAF_HIT));
        assertTrue(elapsedMillis < 500.0,
                "100,000 clean requests exceeded 500ms budget: " + elapsedMillis + "ms");
    }

    @Test
    void supportsOptionalBoundedBodyInspectionWithoutMutatingReaderIndexOrBufferingStreams() {
        // 1. 默认 inspectBody=false 保持零缓冲向后兼容：正文含 SQLi 仍放行
        RoutePlugin defaultWaf = factory.create(Map.of());
        assertBodyInspection(defaultWaf, "{\"sql\":\"1 UNION SELECT password FROM users\"}",
                "application/json", false, null);

        // 2. inspectBody=true 拦截小包 ASCII JSON、表单及 UTF-8 自定义规则，且不移动 readerIndex
        RoutePlugin bodyWaf = factory.create(Map.of(
                "inspectBody", true,
                "maxBodyInspectBytes", 128,
                "customRules", List.of(Map.of(
                        "id", "dlp-secret-01",
                        "category", "dlp",
                        "pattern", "绝密口令"))));
        assertBodyInspection(bodyWaf, "{\"q\":\"1 UNION SELECT * FROM users\"}",
                "application/json", true, "sqli:");
        assertBodyInspection(bodyWaf, "comment=%3cscript%3ealert(1)%3c/script%3e",
                "application/x-www-form-urlencoded", true, "xss:");
        assertBodyInspection(bodyWaf, "{\"note\":\"包含绝密口令字段\"}",
                "application/json", true, "dlp:dlp-secret-01:");
        assertBodyInspection(bodyWaf, "{\"name\":\"alice\",\"age\":28}",
                "application/json", false, null);

        // 3. 超过 maxBodyInspectBytes(128B) 的 FullHttpRequest 跳过正文扫描，避免大包开销
        String largePayload = "{\"pad\":\"" + "a".repeat(140) + "\",\"x\":\"UNION SELECT\"}";
        assertBodyInspection(bodyWaf, largePayload, "application/json", false, null);

        // 4. 非 FullHttpRequest 的流式请求绝不缓冲，直接放行
        EmbeddedChannel ch = new EmbeddedChannel(new ChannelInboundHandlerAdapter());
        try {
            DefaultHttpRequest streamingReq = new DefaultHttpRequest(
                    HttpVersion.HTTP_1_1, HttpMethod.POST, "/api/upload");
            GatewayRequestContext gw = new GatewayRequestContext(ch.pipeline().lastContext(), streamingReq, "/api/upload");
            AtomicBoolean passed = new AtomicBoolean();
            bodyWaf.execute(gw, c -> {
                passed.set(true);
                return CompletableFuture.completedFuture(null);
            }).join();
            assertTrue(passed.get(), "流式上传请求绝不缓冲且不得误拦");
        } finally {
            ch.finishAndReleaseAll();
        }
    }

    @Test
    void supportsHotLoadedCustomRulesInAhoCorasickAndValidatesConfig() {
        RoutePlugin customOnly = factory.create(Map.of(
                "rulesets", List.of(),
                "customRules", List.of(
                        Map.of("id", "biz-001", "category", "business-ban", "pattern", "FORBIDDEN_COUPON"),
                        Map.of("id", "biz-002", "category", "dlp", "pattern", "内部机密"))));

        TestRequestContext hit1 = ctx("/api/redeem?code=forbidden_coupon");
        assertBlocked(customOnly, hit1, "business-ban:biz-001:forbidden_coupon");
        assertEquals("biz-001", hit1.getAttribute(WafPlugin.ATTR_WAF_RULE_ID));

        TestRequestContext hit2 = ctx("/api/export?tag=内部机密");
        assertBlocked(customOnly, hit2, "dlp:biz-002:内部机密");
        assertEquals("biz-002", hit2.getAttribute(WafPlugin.ATTR_WAF_RULE_ID));

        // 正常流量放行
        TestRequestContext clean = ctx("/api/redeem?code=WELCOME2026");
        customOnly.execute(clean, clean.trackingChain()).join();
        assertTrue(clean.chainInvoked());

        // 非法 customRules 与 maxBodyInspectBytes 校验
        assertThrows(IllegalArgumentException.class, () -> factory.create(Map.of(
                "maxBodyInspectBytes", 16)));
        assertThrows(IllegalArgumentException.class, () -> factory.create(Map.of(
                "customRules", List.of(Map.of("id", "r1", "category", "dlp")))));
        assertThrows(IllegalArgumentException.class, () -> factory.create(Map.of(
                "customRules", List.of(Map.of("id", "  ", "pattern", "abc")))));
        assertThrows(IllegalArgumentException.class, () -> factory.create(Map.of(
                "customRules", "not-a-list")));
    }

    private static void assertBodyInspection(
            RoutePlugin plugin, String body, String contentType, boolean expectBlocked, String expectedHitPrefix) {
        EmbeddedChannel ch = new EmbeddedChannel(new ChannelInboundHandlerAdapter());
        try {
            byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
            DefaultFullHttpRequest req = new DefaultFullHttpRequest(
                    HttpVersion.HTTP_1_1, HttpMethod.POST, "/api/submit", Unpooled.wrappedBuffer(bytes));
            req.headers().set(HttpHeaderNames.CONTENT_TYPE, contentType);
            req.headers().setInt(HttpHeaderNames.CONTENT_LENGTH, bytes.length);
            GatewayRequestContext gw = new GatewayRequestContext(ch.pipeline().lastContext(), req, "/api/submit");
            AtomicBoolean passed = new AtomicBoolean();
            plugin.execute(gw, c -> {
                passed.set(true);
                return CompletableFuture.completedFuture(null);
            }).join();
            assertEquals(0, req.content().readerIndex(), "WAF 正文扫描不得移动 readerIndex");
            assertEquals(!expectBlocked, passed.get());
            if (expectBlocked) {
                Object hit = gw.getAttribute(WafPluginFactory.ATTR_WAF_HIT);
                assertNotNull(hit);
                assertTrue(String.valueOf(hit).startsWith(expectedHitPrefix),
                        "期望命中前缀 '" + expectedHitPrefix + "'，实际: " + hit);
            }
            req.release();
        } finally {
            ch.finishAndReleaseAll();
        }
    }

    private static long measureMillis(Runnable task) {
        long start = System.nanoTime();
        task.run();
        return (System.nanoTime() - start) / 1_000_000L;
    }

    private static void assertBlocked(RoutePlugin plugin, TestRequestContext context, String expectedHitPrefix) {
        plugin.execute(context, context.trackingChain()).join();
        assertFalse(context.chainInvoked(), "攻击请求必须被拦截: " + context.requestUri());
        assertTrue(context.isCompleted());
        assertEquals(403, context.responseStatus());
        assertEquals(WafConfig.DEFAULT_MESSAGE, context.responseBody());
        Object hit = context.getAttribute(WafPluginFactory.ATTR_WAF_HIT);
        assertNotNull(hit, "命中规则属性不能为空");
        assertTrue(
                String.valueOf(hit).startsWith(expectedHitPrefix),
                "预期命中前缀 '" + expectedHitPrefix + "'，实际为: " + hit);
    }

    private static TestRequestContext ctx(String uri) {
        return new TestRequestContext(uri);
    }

    /** WAF 单元测试专用轻量 {@link RequestContext} 桩。 */
    private static final class TestRequestContext implements RequestContext {

        private final String uri;
        private final String path;
        private final Map<String, String> headers = new LinkedHashMap<>();
        private final Map<String, Object> attributes = new HashMap<>();
        private boolean completed;
        private boolean chainInvoked;
        private Integer responseStatus;
        private String responseBody;

        private TestRequestContext(String uri) {
            this.uri = uri;
            int q = uri.indexOf('?');
            this.path = q >= 0 ? uri.substring(0, q) : uri;
        }

        TestRequestContext header(String name, String value) {
            headers.put(name.toLowerCase(Locale.ROOT), value);
            return this;
        }

        FilterChain trackingChain() {
            return context -> {
                chainInvoked = true;
                return CompletableFuture.completedFuture(null);
            };
        }

        void resetResponse() {
            completed = false;
            chainInvoked = false;
            responseStatus = null;
            responseBody = null;
            attributes.clear();
        }

        boolean chainInvoked() {
            return chainInvoked;
        }

        Integer responseStatus() {
            return responseStatus;
        }

        String responseBody() {
            return responseBody;
        }

        @Override
        public Object getAttribute(String key) {
            return attributes.get(key);
        }

        @Override
        public void setAttribute(String key, Object value) {
            attributes.put(key, value);
        }

        @Override
        public String getRequestPath() {
            return path;
        }

        @Override
        public String requestMethod() {
            return "GET";
        }

        @Override
        public String requestUri() {
            return uri;
        }

        @Override
        public String clientIp() {
            return "198.51.100.7";
        }

        @Override
        public String requestHeader(String name) {
            return headers.get(name.toLowerCase(Locale.ROOT));
        }

        @Override
        public void reject(int status, String body) {
            this.completed = true;
            this.responseStatus = status;
            this.responseBody = body;
        }

        @Override
        public boolean isCompleted() {
            return completed;
        }

        @Override
        public void markCompleted() {
            this.completed = true;
        }
    }
}
