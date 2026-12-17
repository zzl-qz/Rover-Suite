package com.rover.gateway.core.plugin.builtin;

import com.rover.common.spi.filter.FilterChain;
import com.rover.common.spi.filter.RequestContext;
import com.rover.common.spi.plugin.PluginConfigReader;
import com.rover.common.spi.plugin.PluginMetadata;
import com.rover.common.spi.plugin.RoutePlugin;
import com.rover.common.spi.plugin.RoutePluginConstants;
import com.rover.common.spi.plugin.RoutePluginFactory;
import com.rover.common.util.Checks;
import com.rover.gateway.core.filter.GatewayRequestContext;
import com.rover.gateway.core.plugin.builtin.StreamingResponseCompressor.ContentTypeMatcher;
import com.rover.gateway.core.plugin.builtin.StreamingResponseCompressor.Encoding;
import io.netty.channel.ChannelHandlerContext;
import io.netty.channel.ChannelPipeline;
import io.netty.handler.codec.http.HttpHeaderNames;
import io.netty.handler.codec.http.HttpMethod;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.NoSuchElementException;
import java.util.Set;
import java.util.concurrent.CompletableFuture;

/**
 * 内置流式透明响应压缩路由插件（{@code response-compress}）：
 * 请求阶段按 RFC 9110 权重协商 {@code Accept-Encoding}（默认优先 {@code gzip} > {@code deflate}），
 * 未命中时零开销透传；命中后向客户端 {@link ChannelPipeline} 挂载一次性请求级
 * {@link StreamingResponseCompressor}，零全量缓冲透明压缩响应流。
 */
public final class ResponseCompressPluginFactory implements RoutePluginFactory {

    public static final String NAME = "response-compress";
    public static final int DEFAULT_PRIORITY = 460;

    public static final int DEFAULT_LEVEL = 6;
    public static final int MIN_LEVEL = 1;
    public static final int MAX_LEVEL = 9;
    public static final int DEFAULT_MIN_LENGTH = 1024;

    public static final List<String> DEFAULT_CONTENT_TYPES = List.of(
            "application/json",
            "text/*",
            "application/javascript",
            "application/xml",
            "image/svg+xml");

    public static final List<Encoding> DEFAULT_ENCODINGS = List.of(
            Encoding.GZIP,
            Encoding.DEFLATE);

    private static final String KEY_LEVEL = "level";
    private static final String KEY_MIN_LENGTH = "minLength";
    private static final String KEY_CONTENT_TYPES = "contentTypes";
    private static final String KEY_ENCODINGS = "encodings";

    private static final double UNSET_Q = -1.0d;
    private static final double MIN_Q = 0.0d;
    private static final double MAX_Q = 1.0d;
    private static final String ACCEPT_ENCODING_HEADER = HttpHeaderNames.ACCEPT_ENCODING.toString();
    private static final String METHOD_HEAD = HttpMethod.HEAD.name();

    private static final PluginMetadata METADATA = PluginMetadata.of(
            NAME,
            DEFAULT_PRIORITY,
            "流式透明响应压缩插件，支持 Accept-Encoding 权重协商 gzip/deflate 与 Keep-Alive/HTTP2 零全量缓冲",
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
        Map<String, Object> safeConfig = config == null ? Map.of() : config;
        int level = Checks.inRange(
                PluginConfigReader.intValue(safeConfig, KEY_LEVEL, DEFAULT_LEVEL),
                MIN_LEVEL,
                MAX_LEVEL,
                () -> new IllegalArgumentException(
                        "配置项 'level' 必须在 " + MIN_LEVEL + ".." + MAX_LEVEL + " 范围内"));
        int minLength = PluginConfigReader.intValue(safeConfig, KEY_MIN_LENGTH, DEFAULT_MIN_LENGTH);
        Checks.isTrue(
                minLength >= 0,
                () -> new IllegalArgumentException("配置项 'minLength' 不能为负数: " + minLength));

        List<String> rawContentTypes = safeConfig.containsKey(KEY_CONTENT_TYPES)
                && safeConfig.get(KEY_CONTENT_TYPES) != null
                ? BuiltinPluginSupport.stringOrList(safeConfig, KEY_CONTENT_TYPES)
                : DEFAULT_CONTENT_TYPES;
        ContentTypeMatcher contentTypeMatcher = new ContentTypeMatcher(rawContentTypes);

        List<Encoding> encodings = parseEncodings(safeConfig);
        return new ResponseCompressPlugin(level, minLength, contentTypeMatcher, encodings);
    }

    /**
     * 按 RFC 9110 §12.5.3 权重协商客户端 {@code Accept-Encoding}。
     * 同权重下按 {@code allowed} 优先级（默认 {@code gzip > deflate}）；
     * 无头、不支持或客户端显式要求 {@code identity} 时返回 {@code null}。
     */
    static Encoding negotiateEncoding(String acceptEncodingHeader, List<Encoding> allowed) {
        if (acceptEncodingHeader == null || acceptEncodingHeader.isBlank() || allowed == null || allowed.isEmpty()) {
            return null;
        }
        double gzipQ = UNSET_Q;
        double deflateQ = UNSET_Q;
        double wildcardQ = UNSET_Q;
        double identityQ = UNSET_Q;

        for (String item : acceptEncodingHeader.split(",")) {
            String trimmed = item.strip();
            if (trimmed.isEmpty()) {
                continue;
            }
            int semicolon = trimmed.indexOf(';');
            String coding = (semicolon < 0 ? trimmed : trimmed.substring(0, semicolon))
                    .strip()
                    .toLowerCase(Locale.ROOT);
            if (coding.isEmpty()) {
                continue;
            }
            double q = semicolon < 0 ? MAX_Q : parseQualityValue(trimmed.substring(semicolon + 1));
            if (q < MIN_Q) {
                continue;
            }
            switch (coding) {
                case "gzip", "x-gzip" -> gzipQ = Math.max(gzipQ, q);
                case "deflate" -> deflateQ = Math.max(deflateQ, q);
                case "*" -> wildcardQ = Math.max(wildcardQ, q);
                case "identity" -> identityQ = Math.max(identityQ, q);
                default -> {
                    // 忽略不支持的压缩编码（如 br / zstd）。
                }
            }
        }

        Encoding best = null;
        double bestQ = MIN_Q;
        for (int i = 0; i < allowed.size(); i++) {
            Encoding candidate = allowed.get(i);
            double explicitQ = candidate == Encoding.GZIP ? gzipQ : deflateQ;
            double effectiveQ = explicitQ >= MIN_Q
                    ? explicitQ
                    : (wildcardQ >= MIN_Q ? wildcardQ : MIN_Q);
            if (effectiveQ > bestQ) {
                bestQ = effectiveQ;
                best = candidate;
            }
        }
        if (best == null) {
            return null;
        }
        if (identityQ > bestQ) {
            return null;
        }
        return best;
    }

    private static double parseQualityValue(String params) {
        for (String param : params.split(";")) {
            String trimmed = param.strip();
            int eq = trimmed.indexOf('=');
            if (eq <= 0) {
                continue;
            }
            String key = trimmed.substring(0, eq).strip();
            if (!"q".equalsIgnoreCase(key)) {
                continue;
            }
            String valueText = trimmed.substring(eq + 1).strip();
            try {
                double q = Double.parseDouble(valueText);
                if (!Double.isFinite(q) || q < MIN_Q || q > MAX_Q) {
                    return UNSET_Q;
                }
                return q;
            } catch (NumberFormatException ignored) {
                return UNSET_Q;
            }
        }
        return MAX_Q;
    }

    private static List<Encoding> parseEncodings(Map<String, Object> config) {
        if (!config.containsKey(KEY_ENCODINGS) || config.get(KEY_ENCODINGS) == null) {
            return DEFAULT_ENCODINGS;
        }
        List<String> rawList = BuiltinPluginSupport.stringOrList(config, KEY_ENCODINGS);
        Checks.isTrue(!rawList.isEmpty(), () -> new IllegalArgumentException("配置项 'encodings' 不能为空"));
        Set<Encoding> deduped = new LinkedHashSet<>(rawList.size());
        for (String raw : rawList) {
            deduped.add(Encoding.parse(raw));
        }
        return List.copyOf(new ArrayList<>(deduped));
    }

    static final class ResponseCompressPlugin implements RoutePlugin {

        private final int level;
        private final int minLength;
        private final ContentTypeMatcher contentTypeMatcher;
        private final List<Encoding> encodings;

        ResponseCompressPlugin(
                int level,
                int minLength,
                ContentTypeMatcher contentTypeMatcher,
                List<Encoding> encodings) {
            this.level = level;
            this.minLength = minLength;
            this.contentTypeMatcher = contentTypeMatcher;
            this.encodings = encodings;
        }

        @Override
        public CompletableFuture<Void> execute(RequestContext context, FilterChain chain) {
            if (METHOD_HEAD.equalsIgnoreCase(context.requestMethod())) {
                return chain.doFilter(context);
            }
            Encoding chosen = negotiateEncoding(context.requestHeader(ACCEPT_ENCODING_HEADER), encodings);
            if (chosen == null) {
                return chain.doFilter(context);
            }
            if (context instanceof GatewayRequestContext gatewayContext) {
                installCompressor(gatewayContext, chosen);
            }
            return chain.doFilter(context);
        }

        private void installCompressor(GatewayRequestContext gatewayContext, Encoding chosen) {
            ChannelHandlerContext channelCtx = gatewayContext.getChannelContext();
            if (channelCtx == null || channelCtx.isRemoved()
                    || channelCtx.channel() == null || !channelCtx.channel().isActive()) {
                return;
            }
            ChannelPipeline pipeline = channelCtx.pipeline();
            StreamingResponseCompressor compressor = new StreamingResponseCompressor(
                    chosen,
                    level,
                    minLength,
                    contentTypeMatcher,
                    false);
            try {
                if (pipeline.get(StreamingResponseCompressor.HANDLER_NAME) != null) {
                    pipeline.remove(StreamingResponseCompressor.HANDLER_NAME);
                }
                pipeline.addBefore(channelCtx.name(), StreamingResponseCompressor.HANDLER_NAME, compressor);
            } catch (NoSuchElementException ignored) {
                // 通道在并发关闭时跳过挂载，不影响后续链路。
            }
        }
    }
}
