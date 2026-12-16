package com.rover.common.spi.plugin;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.rover.common.constants.ManageApiPaths;
import com.rover.common.spi.filter.RequestContext;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Test;

/** 验证插件 SPI 契约、便捷工厂方法、元数据及 {@link RequestContext} 向后兼容默认方法。 */
class RoutePluginFactoryTest {

    @Test
    void factoryOfAndStatelessCompileAndValidate() {
        RoutePluginFactory configurable = RoutePluginFactory.of("tag-injector", 120, config -> {
            String tag = PluginConfigReader.string(config, "tag", "default");
            return (ctx, chain) -> {
                ctx.setAttribute("tag", tag);
                return chain.doFilter(ctx);
            };
        });

        assertEquals("tag-injector", configurable.name());
        assertEquals(120, configurable.defaultPriority());
        assertEquals(RoutePluginConstants.SOURCE_CUSTOM, configurable.metadata().source());

        RoutePlugin compiled = configurable.create(null);
        AtomicReference<Object> seenTag = new AtomicReference<>();
        RequestContext stub = minimalContext("/api/orders", seenTag);
        compiled.execute(stub, ctx -> CompletableFuture.completedFuture(null)).join();
        assertEquals("default", seenTag.get());

        RoutePlugin shared = (ctx, chain) -> chain.doFilter(ctx);
        RoutePluginFactory stateless = RoutePluginFactory.stateless("noop", 300, shared);
        assertSame(shared, stateless.create(Map.of("any", "value")));
        assertEquals(RoutePluginConstants.META_DISABLED, RoutePluginFactory.META_DISABLED);
        assertEquals(RoutePluginConstants.META_PRIORITY, RoutePluginFactory.META_PRIORITY);

        RoutePluginFactory returnsNull = RoutePluginFactory.of("broken", 500, config -> null);
        assertThrows(IllegalArgumentException.class, () -> returnsNull.create(Map.of()));
        assertThrows(IllegalArgumentException.class, () -> RoutePluginFactory.of(" ", 500, cfg -> shared));
        assertThrows(IllegalArgumentException.class, () -> RoutePluginFactory.stateless("x", 500, null));
    }

    @Test
    void metadataAndResponseHeaderOpValidateInputs() {
        PluginMetadata meta = PluginMetadata.of(" key-auth ", 100, null);
        assertEquals("key-auth", meta.name());
        assertEquals(100, meta.defaultPriority());
        assertEquals("", meta.description());
        assertEquals(RoutePluginConstants.SOURCE_CUSTOM, meta.source());
        assertEquals(RoutePluginConstants.SOURCE_BUILTIN, meta.withSource(RoutePluginConstants.SOURCE_BUILTIN).source());
        assertThrows(IllegalArgumentException.class, () -> PluginMetadata.of(" ", 100, "desc"));

        ResponseHeaderOp setOp = ResponseHeaderOp.set(" X-Env ", "prod");
        assertEquals(ResponseHeaderOp.Action.SET, setOp.action());
        assertEquals("X-Env", setOp.name());
        assertEquals("prod", setOp.value());

        ResponseHeaderOp addOp = ResponseHeaderOp.add("Vary", "Origin");
        assertEquals(ResponseHeaderOp.Action.ADD, addOp.action());

        ResponseHeaderOp removeOp = ResponseHeaderOp.remove("Server");
        assertEquals(ResponseHeaderOp.Action.REMOVE, removeOp.action());
        assertNull(removeOp.value());

        assertThrows(IllegalArgumentException.class, () -> ResponseHeaderOp.set("X-Env", null));
        assertThrows(IllegalArgumentException.class, () -> ResponseHeaderOp.add(" ", "v"));
        assertThrows(IllegalArgumentException.class, () -> new ResponseHeaderOp(null, "X-A", "1"));
    }

    @Test
    void requestContextDefaultMethodsStayBackwardCompatible() {
        AtomicInteger rejectedStatus = new AtomicInteger();
        AtomicReference<String> rejectedBody = new AtomicReference<>();
        RequestContext legacy = new RequestContext() {
            @Override
            public Object getAttribute(String key) {
                return null;
            }

            @Override
            public void setAttribute(String key, Object value) {
            }

            @Override
            public String getRequestPath() {
                return "/legacy/path";
            }

            @Override
            public void reject(int status, String body) {
                rejectedStatus.set(status);
                rejectedBody.set(body);
            }

            @Override
            public boolean isCompleted() {
                return false;
            }

            @Override
            public void markCompleted() {
            }
        };

        assertEquals("", legacy.requestMethod());
        assertEquals("/legacy/path", legacy.requestPath());
        assertEquals("/legacy/path", legacy.requestUri());
        assertEquals("", legacy.clientIp());
        assertNull(legacy.queryParam("a"));
        legacy.setRequestHeader("X-Test", "1");
        legacy.addRequestHeader("X-Test", "2");
        legacy.removeRequestHeader("X-Test");
        legacy.setRequestUri("/v2/path");
        legacy.addResponseHeaderOp(ResponseHeaderOp.set("X-Out", "ok"));

        legacy.writeResponse(403, "application/json", Map.of("X-A", "1"), "forbidden");
        assertEquals(403, rejectedStatus.get());
        assertEquals("forbidden", rejectedBody.get());

        assertEquals("/_manage/plugins", ManageApiPaths.PLUGINS);
        assertEquals("/_manage/routes/plugins", ManageApiPaths.ROUTES_PLUGINS);
        assertEquals("/_manage/plugin-configs", ManageApiPaths.PLUGIN_CONFIGS);
        assertTrue(RoutePluginConstants.DEFAULT_PRIORITY == 500);
    }

    private static RequestContext minimalContext(String path, AtomicReference<Object> slot) {
        return new RequestContext() {
            @Override
            public Object getAttribute(String key) {
                return slot.get();
            }

            @Override
            public void setAttribute(String key, Object value) {
                slot.set(value);
            }

            @Override
            public String getRequestPath() {
                return path;
            }

            @Override
            public boolean isCompleted() {
                return false;
            }

            @Override
            public void markCompleted() {
            }
        };
    }
}
