package com.rover.gateway.core.plugin.builtin;

import com.rover.common.spi.filter.FilterChain;
import com.rover.common.spi.filter.RequestContext;
import com.rover.common.spi.plugin.PluginConfigReader;
import com.rover.common.spi.plugin.PluginMetadata;
import com.rover.common.spi.plugin.RoutePlugin;
import com.rover.common.spi.plugin.RoutePluginConstants;
import com.rover.common.spi.plugin.RoutePluginFactory;
import com.rover.common.util.Checks;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.Collection;
import java.util.Map;
import java.util.concurrent.CompletableFuture;

/**
 * 内置 API Key 鉴权插件（{@code key-auth}）：编译期预编码密钥字节数组，
 * 热路径全量恒定时间比对（防时序侧信道泄露），支持请求头/Query 读取与隐藏凭据。
 */
public final class KeyAuthPluginFactory implements RoutePluginFactory {

    public static final String NAME = "key-auth";
    public static final int DEFAULT_PRIORITY = 200;
    public static final String ATTR_CONSUMER = "rover.plugin.consumer";

    private static final String DEFAULT_HEADER = "X-API-Key";
    private static final String DEFAULT_CONSUMER_HEADER = "X-Consumer-Id";
    private static final int DEFAULT_STATUS = 401;
    private static final String DEFAULT_MESSAGE = "Unauthorized";
    private static final PluginMetadata METADATA = PluginMetadata.of(
            NAME,
            DEFAULT_PRIORITY,
            "基于恒定时间比对校验 API Key，支持密钥到 Consumer 身份映射与凭据剥离",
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
        String header = BuiltinPluginSupport.validateHeaderName(
                PluginConfigReader.string(config, "header", DEFAULT_HEADER),
                "header");
        String queryRaw = PluginConfigReader.string(config, "query");
        String queryParam = (queryRaw == null || queryRaw.isBlank()) ? null : queryRaw.strip();
        boolean hideCredentials = PluginConfigReader.boolValue(config, "hideCredentials", true);
        int status = BuiltinPluginSupport.validateStatus(
                PluginConfigReader.intValue(config, "status", DEFAULT_STATUS),
                "status");
        String message = PluginConfigReader.string(config, "message", DEFAULT_MESSAGE);

        CompiledKeys compiledKeys = compileKeys(config);
        String consumerHeader = resolveConsumerHeader(config, compiledKeys.hasConsumerMapping);
        return new KeyAuthPlugin(
                header,
                queryParam,
                compiledKeys.keyBytes,
                compiledKeys.consumerIds,
                hideCredentials,
                consumerHeader,
                status,
                message);
    }

    private static String resolveConsumerHeader(Map<String, Object> config, boolean hasConsumerMapping) {
        String raw = PluginConfigReader.string(config, "consumerHeader");
        if (raw == null) {
            return hasConsumerMapping ? DEFAULT_CONSUMER_HEADER : null;
        }
        if (raw.isBlank()) {
            return null;
        }
        return BuiltinPluginSupport.validateHeaderName(raw, "consumerHeader");
    }

    private static CompiledKeys compileKeys(Map<String, Object> config) {
        Object raw = config == null ? null : config.get("keys");
        Checks.isNotNull(raw, () -> new IllegalArgumentException("key-auth 插件缺少必填配置项 'keys'"));
        if (raw instanceof Collection<?> items) {
            Checks.isTrue(!items.isEmpty(), () -> new IllegalArgumentException("配置项 'keys' 不能为空"));
            byte[][] bytes = new byte[items.size()][];
            String[] consumers = new String[items.size()];
            int idx = 0;
            for (Object item : items) {
                if (!(item instanceof String key) || key.isBlank()) {
                    throw new IllegalArgumentException("配置项 'keys' 中的密钥必须全部为非空白字符串");
                }
                bytes[idx++] = key.getBytes(StandardCharsets.UTF_8);
            }
            return new CompiledKeys(bytes, consumers, false);
        }
        if (raw instanceof Map<?, ?> map) {
            Checks.isTrue(!map.isEmpty(), () -> new IllegalArgumentException("配置项 'keys' 不能为空"));
            byte[][] bytes = new byte[map.size()][];
            String[] consumers = new String[map.size()];
            int idx = 0;
            for (Map.Entry<?, ?> entry : map.entrySet()) {
                if (!(entry.getKey() instanceof String key) || key.isBlank()) {
                    throw new IllegalArgumentException("配置项 'keys' 映射中的密钥必须为非空白字符串");
                }
                if (!(entry.getValue() instanceof String consumer) || consumer.isBlank()) {
                    throw new IllegalArgumentException("配置项 'keys' 映射中的消费者标识必须为非空白字符串");
                }
                String validatedConsumer = BuiltinPluginSupport.validateHeaderValue(consumer.strip(), "keys");
                bytes[idx] = key.getBytes(StandardCharsets.UTF_8);
                consumers[idx] = validatedConsumer;
                idx++;
            }
            return new CompiledKeys(bytes, consumers, true);
        }
        throw new IllegalArgumentException("配置项 'keys' 必须为非空字符串列表或密钥到消费者的键值映射");
    }

    private record CompiledKeys(byte[][] keyBytes, String[] consumerIds, boolean hasConsumerMapping) {
    }

    private static final class KeyAuthPlugin implements RoutePlugin {

        private final String header;
        private final String queryParam;
        private final byte[][] keyBytes;
        private final String[] consumerIds;
        private final boolean hideCredentials;
        private final String consumerHeader;
        private final int status;
        private final String message;

        private KeyAuthPlugin(
                String header,
                String queryParam,
                byte[][] keyBytes,
                String[] consumerIds,
                boolean hideCredentials,
                String consumerHeader,
                int status,
                String message) {
            this.header = header;
            this.queryParam = queryParam;
            this.keyBytes = keyBytes;
            this.consumerIds = consumerIds;
            this.hideCredentials = hideCredentials;
            this.consumerHeader = consumerHeader;
            this.status = status;
            this.message = message;
        }

        @Override
        public CompletableFuture<Void> execute(RequestContext context, FilterChain chain) {
            String presented = context.requestHeader(header);
            if ((presented == null || presented.isEmpty()) && queryParam != null) {
                presented = context.queryParam(queryParam);
            }
            if (presented == null || presented.isEmpty()) {
                context.reject(status, message);
                return CompletableFuture.completedFuture(null);
            }
            byte[] candidate = presented.getBytes(StandardCharsets.UTF_8);
            int matchedIndex = -1;
            for (int i = 0; i < keyBytes.length; i++) {
                if (MessageDigest.isEqual(candidate, keyBytes[i])) {
                    matchedIndex = i;
                }
            }
            if (matchedIndex < 0) {
                context.reject(status, message);
                return CompletableFuture.completedFuture(null);
            }
            if (hideCredentials) {
                context.removeRequestHeader(header);
            }
            String consumer = consumerIds[matchedIndex];
            if (consumer != null) {
                context.setAttribute(ATTR_CONSUMER, consumer);
                if (consumerHeader != null) {
                    context.setRequestHeader(consumerHeader, consumer);
                }
            }
            return chain.doFilter(context);
        }
    }
}
