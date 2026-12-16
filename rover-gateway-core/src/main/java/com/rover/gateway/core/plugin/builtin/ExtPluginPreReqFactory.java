package com.rover.gateway.core.plugin.builtin;

import com.rover.common.spi.filter.FilterChain;
import com.rover.common.spi.filter.RequestContext;
import com.rover.common.spi.plugin.PluginConfigReader;
import com.rover.common.spi.plugin.PluginMetadata;
import com.rover.common.spi.plugin.ResponseHeaderOp;
import com.rover.common.spi.plugin.RoutePlugin;
import com.rover.common.spi.plugin.RoutePluginConstants;
import com.rover.common.spi.plugin.RoutePluginFactory;
import com.rover.common.util.Checks;
import com.rover.gateway.core.filter.GatewayRequestContext;
import com.rover.gateway.core.plugin.ext.ExtPluginClient;
import com.rover.gateway.core.plugin.ext.ExtPluginConf;
import com.rover.gateway.core.plugin.ext.ExtPluginEndpoint;
import com.rover.gateway.core.plugin.ext.ExtPluginRequest;
import com.rover.gateway.core.plugin.ext.ExtPluginResponse;
import io.netty.handler.codec.http.HttpHeaders;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.function.Function;
import lombok.extern.slf4j.Slf4j;

/**
 * 内置外部多语言插件前置执行工厂（{@code ext-plugin-pre-req}）：
 * 通过 RVRP v1 二进制帧 RPC 协议调用外部 Rust / Python / Go / C++ Runner，
 * 支持请求头改写、URI 改写、响应头改写、短路拦截以及故障降级策略。
 */
@Slf4j
public final class ExtPluginPreReqFactory implements RoutePluginFactory {

    public static final String NAME = "ext-plugin-pre-req";
    public static final int DEFAULT_PRIORITY = 250;

    public static final int DEFAULT_TIMEOUT_MILLIS = 500;
    public static final int MIN_TIMEOUT_MILLIS = 10;
    public static final int MAX_TIMEOUT_MILLIS = 30_000;

    public static final int DEFAULT_POOL_SIZE = 8;
    public static final int MIN_POOL_SIZE = 1;
    public static final int MAX_POOL_SIZE = 128;

    public static final int BAD_GATEWAY_STATUS = 502;
    public static final String UNAVAILABLE_MESSAGE = "External plugin unavailable";

    private static final PluginMetadata METADATA = PluginMetadata.of(
            NAME,
            DEFAULT_PRIORITY,
            "通过 RVRP v1 二进制帧 RPC 调用外部多语言插件 Runner（支持 Unix Socket / TCP、连接池复用与降级控制）",
            RoutePluginConstants.SOURCE_BUILTIN);

    @Override
    public String name() {
        return NAME;
    }

    @Override
    public int defaultPriority() {
        return DEFAULT_PRIORITY;
    }

    @Override
    public PluginMetadata metadata() {
        return METADATA;
    }

    @Override
    public RoutePlugin create(Map<String, Object> config) {
        String socketRaw = PluginConfigReader.requiredString(config, "socket");
        ExtPluginEndpoint endpoint = ExtPluginEndpoint.parse(socketRaw);

        List<ExtPluginConf> compiledConf = compileConf(config);

        int timeoutMillis = Checks.inRange(
                PluginConfigReader.intValue(config, "timeoutMillis", DEFAULT_TIMEOUT_MILLIS),
                MIN_TIMEOUT_MILLIS,
                MAX_TIMEOUT_MILLIS,
                () -> new IllegalArgumentException(
                        "配置项 'timeoutMillis' 必须在 " + MIN_TIMEOUT_MILLIS + ".." + MAX_TIMEOUT_MILLIS + " 之间"));

        int poolSize = Checks.inRange(
                PluginConfigReader.intValue(config, "poolSize", DEFAULT_POOL_SIZE),
                MIN_POOL_SIZE,
                MAX_POOL_SIZE,
                () -> new IllegalArgumentException(
                        "配置项 'poolSize' 必须在 " + MIN_POOL_SIZE + ".." + MAX_POOL_SIZE + " 之间"));

        boolean allowDegradation = PluginConfigReader.boolValue(config, "allowDegradation", false);

        ExtPluginClient client = new ExtPluginClient(endpoint, timeoutMillis, poolSize);
        return new ExtPluginPreReqPlugin(client, compiledConf, allowDegradation);
    }

    private static List<ExtPluginConf> compileConf(Map<String, Object> config) {
        Object rawConf = config == null ? null : config.get("conf");
        Checks.isNotNull(rawConf, () -> new IllegalArgumentException("缺少必填配置项 'conf'"));
        if (!(rawConf instanceof Collection<?> items) || items.isEmpty()) {
            throw new IllegalArgumentException("配置项 'conf' 必须为非空列表");
        }
        List<ExtPluginConf> result = new ArrayList<>(items.size());
        int index = 0;
        for (Object item : items) {
            if (!(item instanceof Map<?, ?> map)) {
                throw new IllegalArgumentException("配置项 'conf[" + index + "]' 必须为对象（包含 name 与可选 value）");
            }
            Object nameObj = map.get("name");
            if (!(nameObj instanceof String nameText) || nameText.isBlank()) {
                throw new IllegalArgumentException("配置项 'conf[" + index + "].name' 必须为非空字符串");
            }
            Object rawValue = map.get("value");
            result.add(new ExtPluginConf(nameText.strip(), copyValue(rawValue)));
            index++;
        }
        return List.copyOf(result);
    }

    private static Object copyValue(Object value) {
        if (value == null) {
            return Map.of();
        }
        if (value instanceof Map<?, ?> map) {
            if (map.isEmpty()) {
                return Map.of();
            }
            Map<String, Object> copy = new LinkedHashMap<>(map.size());
            for (Map.Entry<?, ?> entry : map.entrySet()) {
                copy.put(String.valueOf(entry.getKey()), copyValue(entry.getValue()));
            }
            return Collections.unmodifiableMap(copy);
        }
        if (value instanceof Collection<?> items) {
            if (items.isEmpty()) {
                return List.of();
            }
            List<Object> copy = new ArrayList<>(items.size());
            for (Object item : items) {
                copy.add(copyValue(item));
            }
            return Collections.unmodifiableList(copy);
        }
        return value;
    }

    private static final class ExtPluginPreReqPlugin implements RoutePlugin {

        private final ExtPluginClient client;
        private final List<ExtPluginConf> conf;
        private final boolean allowDegradation;

        private ExtPluginPreReqPlugin(
                ExtPluginClient client,
                List<ExtPluginConf> conf,
                boolean allowDegradation) {
            this.client = client;
            this.conf = conf;
            this.allowDegradation = allowDegradation;
        }

        @Override
        public CompletableFuture<Void> execute(RequestContext context, FilterChain chain) {
            if (context.isCompleted()) {
                return CompletableFuture.completedFuture(null);
            }
            ExtPluginRequest request = new ExtPluginRequest(
                    conf,
                    context.requestMethod(),
                    context.requestPath(),
                    context.requestUri(),
                    context.clientIp(),
                    extractHeaders(context));

            return client.callAsync(request)
                    .handle((response, error) -> {
                        if (error != null) {
                            return handleFailure(context, chain, error);
                        }
                        return applyResponse(context, chain, response);
                    })
                    .thenCompose(Function.identity());
        }

        @Override
        public void close() {
            client.close();
        }

        private CompletableFuture<Void> handleFailure(
                RequestContext context,
                FilterChain chain,
                Throwable error) {
            Throwable cause = unwrap(error);
            if (allowDegradation) {
                log.warn(
                        "外部插件调用失败，按 allowDegradation=true 降级放行（socket={}）: {}",
                        client.endpoint(),
                        cause.getMessage());
                return chain.doFilter(context);
            }
            log.warn(
                    "外部插件调用失败，按 fail-closed 返回 502（socket={}）: {}",
                    client.endpoint(),
                    cause.getMessage());
            context.reject(BAD_GATEWAY_STATUS, UNAVAILABLE_MESSAGE);
            return CompletableFuture.completedFuture(null);
        }

        private CompletableFuture<Void> applyResponse(
                RequestContext context,
                FilterChain chain,
                ExtPluginResponse response) {
            if (response.isStop()) {
                context.writeResponse(
                        response.status(),
                        response.contentType(),
                        response.headers(),
                        response.body());
                return CompletableFuture.completedFuture(null);
            }
            for (Map.Entry<String, String> entry : response.setHeaders().entrySet()) {
                context.setRequestHeader(entry.getKey(), entry.getValue());
            }
            for (Map.Entry<String, String> entry : response.addHeaders().entrySet()) {
                context.addRequestHeader(entry.getKey(), entry.getValue());
            }
            for (String removeName : response.removeHeaders()) {
                context.removeRequestHeader(removeName);
            }
            if (response.rewriteUri() != null) {
                context.setRequestUri(response.rewriteUri());
            }
            for (Map.Entry<String, String> entry : response.setRespHeaders().entrySet()) {
                context.addResponseHeaderOp(ResponseHeaderOp.set(entry.getKey(), entry.getValue()));
            }
            for (Map.Entry<String, String> entry : response.addRespHeaders().entrySet()) {
                context.addResponseHeaderOp(ResponseHeaderOp.add(entry.getKey(), entry.getValue()));
            }
            for (String removeRespName : response.removeRespHeaders()) {
                context.addResponseHeaderOp(ResponseHeaderOp.remove(removeRespName));
            }
            return chain.doFilter(context);
        }

        private static Map<String, String> extractHeaders(RequestContext context) {
            if (context instanceof GatewayRequestContext gatewayContext && gatewayContext.getRequest() != null) {
                HttpHeaders httpHeaders = gatewayContext.getRequest().headers();
                if (httpHeaders.isEmpty()) {
                    return Map.of();
                }
                Map<String, String> headers = new LinkedHashMap<>(httpHeaders.size());
                for (Map.Entry<String, String> entry : httpHeaders) {
                    headers.merge(entry.getKey(), entry.getValue(), (existing, added) -> existing + ", " + added);
                }
                return headers;
            }
            return Map.of();
        }

        private static Throwable unwrap(Throwable error) {
            Throwable current = error;
            while (current instanceof CompletionException && current.getCause() != null) {
                current = current.getCause();
            }
            return current;
        }
    }
}
