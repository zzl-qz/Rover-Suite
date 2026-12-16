package com.rover.gateway.core.filter;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.rover.common.spi.filter.Filter;
import com.rover.common.spi.filter.FilterChain;
import com.rover.common.spi.filter.RequestContext;
import com.rover.gateway.core.discovery.DiscoveryType;
import com.rover.gateway.core.loadbalance.RoundRobinLoadBalancer;
import com.rover.gateway.core.loadbalance.StaticUpstreamCluster;
import com.rover.gateway.core.proxy.HttpProxyClient;
import com.rover.gateway.core.proxy.InboundBodyPipe;
import com.rover.gateway.core.proxy.ProxyOptions;
import com.rover.gateway.core.route.RouteConfig;
import com.rover.gateway.core.route.RouteMatcher;
import io.netty.channel.ChannelHandlerContext;
import io.netty.channel.ChannelInboundHandlerAdapter;
import io.netty.channel.embedded.EmbeddedChannel;
import io.netty.handler.codec.http.DefaultFullHttpRequest;
import io.netty.handler.codec.http.FullHttpResponse;
import io.netty.handler.codec.http.HttpMethod;
import io.netty.handler.codec.http.HttpRequest;
import io.netty.handler.codec.http.HttpVersion;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Test;

/** 验证四段式数据面流水线：路由匹配前置 → 插件可感知路由 → 选上游 → 转发。 */
class GatewayFilterPipelineTest {

    @Test
    void routeMatchRunsBeforeBusinessPluginsAndExposesMatchedRoute() {
        RouteConfig route = staticRoute("orders", "/api/orders", "http://127.0.0.1:19001", "/api");
        StaticUpstreamCluster.rebuild(List.of(route));
        RouteMatcher matcher = new RouteMatcher(List.of(route));

        AtomicReference<String> seenRouteId = new AtomicReference<>();
        AtomicReference<String> forwardedUrl = new AtomicReference<>();

        Filter customPlugin = new Filter() {
            @Override
            public String getName() {
                return "inspect-route";
            }

            @Override
            public CompletableFuture<Void> doFilter(RequestContext context, FilterChain chain) {
                GatewayRequestContext gw = (GatewayRequestContext) context;
                seenRouteId.set(gw.getRoute() == null ? null : gw.getRoute().getId());
                return chain.doFilter(context);
            }
        };

        StubProxyClient stubProxy = new StubProxyClient(forwardedUrl);
        UpstreamSelector selector = new UpstreamSelector(
                DiscoveryType.STATIC, null, new RoundRobinLoadBalancer(), null, null);
        List<Filter> chain = List.of(
                new RouteMatchFilter(matcher),
                customPlugin,
                new UpstreamSelectFilter(selector, null),
                new ProxyForwardFilter(stubProxy, selector, new RoundRobinLoadBalancer(), null, null, null));

        ChannelContextHolder holder = ChannelContextHolder.open();
        try {
            DefaultFullHttpRequest req = new DefaultFullHttpRequest(
                    HttpVersion.HTTP_1_1, HttpMethod.GET, "/api/orders/list?page=1");
            GatewayRequestContext ctx = new GatewayRequestContext(holder.ctx, req, "/api/orders/list");
            new DefaultFilterChain(chain).doFilter(ctx).join();

            assertEquals("orders", seenRouteId.get(), "业务插件应能直接读取前置匹配的路由");
            assertEquals("http://127.0.0.1:19001/orders/list?page=1", forwardedUrl.get());
            assertEquals(200, ctx.getStatusCode());
            assertTrue(ctx.isCompleted());
        } finally {
            holder.close();
        }
    }

    @Test
    void unmatchedPathShortCircuitsBeforePluginsWith404() {
        RouteMatcher matcher = new RouteMatcher(List.of());
        AtomicBoolean pluginRan = new AtomicBoolean(false);
        Filter plugin = (context, chain) -> {
            pluginRan.set(true);
            return chain.doFilter(context);
        };

        ChannelContextHolder holder = ChannelContextHolder.open();
        try {
            DefaultFullHttpRequest req = new DefaultFullHttpRequest(
                    HttpVersion.HTTP_1_1, HttpMethod.GET, "/missing");
            GatewayRequestContext ctx = new GatewayRequestContext(holder.ctx, req, "/missing");
            new DefaultFilterChain(List.of(new RouteMatchFilter(matcher), plugin)).doFilter(ctx).join();

            assertFalse(pluginRan.get(), "未命中路由应提前短路，不进入业务插件");
            assertEquals(404, ctx.getStatusCode());
            assertEquals("ROUTE_UNMATCHED", ctx.getRejectReason());
            FullHttpResponse response = holder.channel.readOutbound();
            assertNotNull(response);
            response.release();
        } finally {
            holder.close();
        }
    }

    @Test
    void assemblerOrdersFourPipelineStagesPredictably() {
        FilterSettings settings = new FilterSettings();
        settings.setEnabled(false);
        settings.getRateLimit().setEnabled(true);

        GatewayFilterAssembler assembler = new GatewayFilterAssembler();
        List<Filter> filters = assembler.assemble(settings, new GatewayFilterAssembler.Dependencies(
                new RouteMatcher(), new StubProxyClient(new AtomicReference<>()),
                DiscoveryType.STATIC, null, new RoundRobinLoadBalancer(), null, null, null));

        List<String> names = filters.stream().map(Filter::getName).toList();
        assertEquals(
                List.of("access-log", "route-match", "rate-limit", "upstream-select", "proxy-forward"),
                names);
    }

    private static RouteConfig staticRoute(String id, String prefix, String targetUrl, String stripPrefix) {
        RouteConfig route = new RouteConfig();
        route.setId(id);
        route.setBusinessPrefix(prefix);
        route.setTargetUrl(targetUrl);
        route.setStripPrefix(stripPrefix);
        return route;
    }

    private static final class StubProxyClient extends HttpProxyClient {
        private final AtomicReference<String> capturedUrl;

        private StubProxyClient(AtomicReference<String> capturedUrl) {
            super((Void) null);
            this.capturedUrl = capturedUrl;
        }

        @Override
        public CompletableFuture<ProxyResult> forwardAsync(
                ChannelHandlerContext clientCtx,
                HttpRequest request,
                String targetUrl,
                InboundBodyPipe body,
                boolean writeClientError,
                ProxyOptions options) {
            capturedUrl.set(targetUrl);
            return CompletableFuture.completedFuture(ProxyResult.upstream(200, 3L));
        }
    }

    private static final class ChannelContextHolder {
        final EmbeddedChannel channel;
        final ChannelHandlerContext ctx;

        private ChannelContextHolder(EmbeddedChannel channel, ChannelHandlerContext ctx) {
            this.channel = channel;
            this.ctx = ctx;
        }

        static ChannelContextHolder open() {
            AtomicReference<ChannelHandlerContext> ref = new AtomicReference<>();
            EmbeddedChannel ch = new EmbeddedChannel(new ChannelInboundHandlerAdapter() {
                @Override
                public void handlerAdded(ChannelHandlerContext ctx) {
                    ref.set(ctx);
                }
            });
            return new ChannelContextHolder(ch, ref.get());
        }

        void close() {
            channel.finishAndReleaseAll();
        }
    }
}
