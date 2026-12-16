package com.rover.gateway.core.plugin.builtin;

import com.rover.common.constants.HttpConstants;
import com.rover.common.spi.plugin.PluginConfigReader;
import com.rover.common.spi.plugin.PluginMetadata;
import com.rover.common.spi.plugin.RoutePlugin;
import com.rover.common.spi.plugin.RoutePluginConstants;
import com.rover.common.spi.plugin.RoutePluginFactory;
import com.rover.common.util.Checks;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.concurrent.CompletableFuture;

/**
 * 内置 Mock 响应插件（{@code mock-response}）：直接短路写回预编译状态码、响应头与正文，不访问上游。
 */
public final class MockResponsePluginFactory implements RoutePluginFactory {

    public static final String NAME = "mock-response";
    public static final int DEFAULT_PRIORITY = 50;

    private static final int DEFAULT_STATUS = 200;
    private static final PluginMetadata METADATA = PluginMetadata.of(
            NAME,
            DEFAULT_PRIORITY,
            "直接返回预置 HTTP 状态码、响应头与正文并短路后续链路",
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
        int status = BuiltinPluginSupport.validateStatus(
                PluginConfigReader.intValue(config, "status", DEFAULT_STATUS),
                "status");
        String contentType = PluginConfigReader.string(config, "contentType", HttpConstants.MEDIA_TYPE_JSON_UTF8);
        String validatedContentType = BuiltinPluginSupport.validateHeaderValue(
                Checks.isNotBlank(contentType, () -> new IllegalArgumentException("配置项 'contentType' 不能为空")),
                "contentType");
        String body = PluginConfigReader.string(config, "body", "");
        Map<String, String> rawHeaders = PluginConfigReader.stringMap(config, "headers");
        Map<String, String> compiledHeaders = compileHeaders(rawHeaders);
        return (context, chain) -> {
            context.writeResponse(status, validatedContentType, compiledHeaders, body);
            return CompletableFuture.completedFuture(null);
        };
    }

    private static Map<String, String> compileHeaders(Map<String, String> rawHeaders) {
        if (rawHeaders.isEmpty()) {
            return Map.of();
        }
        Map<String, String> validated = new LinkedHashMap<>(rawHeaders.size());
        for (Map.Entry<String, String> entry : rawHeaders.entrySet()) {
            String headerName = BuiltinPluginSupport.validateHeaderName(entry.getKey(), "headers");
            String headerValue = BuiltinPluginSupport.validateHeaderValue(entry.getValue(), "headers");
            validated.put(headerName, headerValue);
        }
        return Collections.unmodifiableMap(validated);
    }
}
