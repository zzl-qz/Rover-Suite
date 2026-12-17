package com.rover.gateway.core.plugin.waf;

import com.rover.common.spi.filter.FilterChain;
import com.rover.common.spi.filter.RequestContext;
import com.rover.common.spi.plugin.RoutePlugin;
import com.rover.common.util.Checks;
import com.rover.gateway.core.filter.GatewayRequestContext;
import com.rover.gateway.core.proxy.InboundBodyPipe;
import io.netty.buffer.ByteBuf;
import io.netty.handler.codec.http.FullHttpRequest;
import io.netty.handler.codec.http.HttpHeaderNames;
import io.netty.handler.codec.http.HttpHeaders;
import io.netty.handler.codec.http.HttpRequest;
import io.netty.handler.codec.http.HttpUtil;
import io.netty.util.AsciiString;
import java.nio.charset.StandardCharsets;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * 线性时间抗 ReDoS WAF 路由插件运行时实现：
 * 使用预编译的 {@link AhoCorasickMatcher} 与预编译 Netty {@link AsciiString} 头名数组在热路径上零分配扫描路径、Query、目标请求头
 * 以及可选的有界小 Body（仅当 {@code inspectBody=true} 且入站为 {@link FullHttpRequest} 且长度不超过 {@code maxBodyInspectBytes}）。
 */
public final class WafPlugin implements RoutePlugin {

    /** 命中 WAF 规则后写入 {@link RequestContext} 的共享属性键。 */
    public static final String ATTR_WAF_HIT = "rover.plugin.waf.hit";
    /** 命中热加载自定义规则时写入 {@link RequestContext} 的规则 ID 属性键。 */
    public static final String ATTR_WAF_RULE_ID = "rover.plugin.waf.ruleId";

    private static final Logger log = LoggerFactory.getLogger(WafPlugin.class);
    private static final String FIELD_PATH = "path";
    private static final String FIELD_QUERY = "query";
    private static final String FIELD_BODY = "body";
    private static final String FIELD_HEADER_PREFIX = "header:";
    private static final String FORM_URLENCODED = "application/x-www-form-urlencoded";

    private final AhoCorasickMatcher matcher;
    private final WafMode mode;
    private final boolean inspectPath;
    private final boolean inspectQuery;
    private final boolean inspectBody;
    private final int maxBodyInspectBytes;
    private final String[] inspectHeaders;
    private final AsciiString[] inspectHeadersAscii;
    private final String[] headerHitFields;
    private final int maxInspectChars;
    private final int status;
    private final String message;
    private final Map<String, String> customRuleIds;

    public WafPlugin(WafConfig config, AhoCorasickMatcher matcher) {
        Checks.isNotNull(config, () -> new IllegalArgumentException("WAF 配置不能为空"));
        this.matcher = Checks.isNotNull(matcher, () -> new IllegalArgumentException("WAF 自动机不能为空"));
        this.mode = config.mode();
        this.inspectPath = config.inspectPath();
        this.inspectQuery = config.inspectQuery();
        this.inspectBody = config.inspectBody();
        this.maxBodyInspectBytes = config.maxBodyInspectBytes();
        List<String> headers = config.inspectHeaders();
        int headerCount = headers.size();
        this.inspectHeaders = new String[headerCount];
        this.inspectHeadersAscii = new AsciiString[headerCount];
        this.headerHitFields = new String[headerCount];
        for (int i = 0; i < headerCount; i++) {
            String name = headers.get(i);
            this.inspectHeaders[i] = name;
            this.inspectHeadersAscii[i] = AsciiString.cached(name);
            this.headerHitFields[i] = FIELD_HEADER_PREFIX + name;
        }
        this.maxInspectChars = config.maxInspectChars();
        this.status = config.status();
        this.message = config.message();
        this.customRuleIds = buildCustomRuleIdIndex(config.customRules());
    }

    /** 暴露底层预编译自动机，供测试与诊断读取状态数和规则数。 */
    public AhoCorasickMatcher matcher() {
        return matcher;
    }

    @Override
    public CompletableFuture<Void> execute(RequestContext context, FilterChain chain) {
        if (inspectPath || inspectQuery) {
            String uri = context.requestUri();
            int queryIdx = (uri == null || uri.isEmpty()) ? -1 : uri.indexOf('?');

            if (inspectPath) {
                WafRule pathHit = scanPath(context, uri, queryIdx);
                if (pathHit != null) {
                    return handleHit(context, chain, pathHit, FIELD_PATH);
                }
            }

            if (inspectQuery && queryIdx >= 0 && queryIdx + 1 < uri.length()) {
                WafRule queryHit = matcher.findFirst(
                        uri,
                        queryIdx + 1,
                        uri.length(),
                        maxInspectChars,
                        true,
                        true);
                if (queryHit != null) {
                    return handleHit(context, chain, queryHit, FIELD_QUERY);
                }
            }
        }

        if (inspectHeadersAscii.length > 0) {
            if (context instanceof GatewayRequestContext gatewayContext && gatewayContext.getRequest() != null) {
                HttpHeaders httpHeaders = gatewayContext.getRequest().headers();
                if (!httpHeaders.isEmpty()) {
                    for (int i = 0; i < inspectHeadersAscii.length; i++) {
                        String headerValue = httpHeaders.get(inspectHeadersAscii[i]);
                        if (headerValue != null && !headerValue.isEmpty()) {
                            WafRule headerHit = matcher.findFirst(
                                    headerValue,
                                    0,
                                    headerValue.length(),
                                    maxInspectChars,
                                    true,
                                    false);
                            if (headerHit != null) {
                                return handleHit(context, chain, headerHit, headerHitFields[i]);
                            }
                        }
                    }
                }
            } else {
                for (int i = 0; i < inspectHeaders.length; i++) {
                    String headerValue = context.requestHeader(inspectHeaders[i]);
                    if (headerValue != null && !headerValue.isEmpty()) {
                        WafRule headerHit = matcher.findFirst(
                                headerValue,
                                0,
                                headerValue.length(),
                                maxInspectChars,
                                true,
                                false);
                        if (headerHit != null) {
                            return handleHit(context, chain, headerHit, headerHitFields[i]);
                        }
                    }
                }
            }
        }

        if (inspectBody && context instanceof GatewayRequestContext gatewayContext) {
            HttpRequest request = gatewayContext.getRequest();
            if (request instanceof FullHttpRequest fullRequest) {
                WafRule bodyHit = scanBoundedFullBody(fullRequest);
                if (bodyHit != null) {
                    return handleHit(context, chain, bodyHit, FIELD_BODY);
                }
            } else if (request != null) {
                long declaredLength = HttpUtil.getContentLength(request, -1L);
                boolean hasBody = declaredLength > 0L
                        || request.headers().contains(HttpHeaderNames.TRANSFER_ENCODING);
                InboundBodyPipe bodyPipe = gatewayContext.getBodyPipe();
                if (hasBody && declaredLength <= maxBodyInspectBytes && bodyPipe != null) {
                    String contentType = request.headers().get(HttpHeaderNames.CONTENT_TYPE);
                    return inspectStreamingBody(context, chain, bodyPipe, contentType);
                }
            }
        }

        return chain.doFilter(context);
    }

    private WafRule scanPath(RequestContext context, String uri, int queryIdx) {
        if (uri != null && !uri.isEmpty()) {
            int pathEnd = queryIdx >= 0 ? queryIdx : uri.length();
            return matcher.findFirst(uri, 0, pathEnd, maxInspectChars, true, false);
        }
        String path = context.requestPath();
        if (path == null || path.isEmpty()) {
            return null;
        }
        return matcher.findFirst(path, 0, path.length(), maxInspectChars, true, false);
    }

    /**
     * 有界小 Body 零拷贝扫描：仅当 {@link FullHttpRequest} 正文长度 {@code <= maxBodyInspectBytes} 时执行，
     * 纯 ASCII 负载直接通过 {@link ByteBufAsciiCharSequence} 零拷贝扫过，绝不修改 {@code readerIndex}，绝不缓冲大流式上传。
     */
    private WafRule scanBoundedFullBody(FullHttpRequest fullRequest) {
        ByteBuf content = fullRequest.content();
        if (content == null) {
            return null;
        }
        int readable = content.readableBytes();
        if (readable <= 0 || readable > maxBodyInspectBytes) {
            return null;
        }
        int readerIdx = content.readerIndex();
        String contentType = fullRequest.headers().get(HttpHeaderNames.CONTENT_TYPE);
        boolean plusAsSpace = contentType != null
                && contentType.toLowerCase(Locale.ROOT).startsWith(FORM_URLENCODED);

        if (isAllAscii(content, readerIdx, readable)) {
            CharSequence view = new ByteBufAsciiCharSequence(content, readerIdx, readable);
            return matcher.findFirst(view, 0, readable, maxBodyInspectBytes, true, plusAsSpace);
        }
        String decoded = content.toString(readerIdx, readable, StandardCharsets.UTF_8);
        return matcher.findFirst(decoded, 0, decoded.length(), maxBodyInspectBytes, true, plusAsSpace);
    }

    private CompletableFuture<Void> inspectStreamingBody(
            RequestContext context, FilterChain chain, InboundBodyPipe bodyPipe, String contentType) {
        return bodyPipe.inspectBytes(maxBodyInspectBytes).handle((rawBytes, error) -> {
            if (error != null) {
                Throwable cause = error instanceof CompletionException && error.getCause() != null
                        ? error.getCause() : error;
                if (cause instanceof InboundBodyPipe.BodyLimitExceededException) {
                    // 超出有界检查上限的大分块上传跳过正文扫描，避免阻断合法大文件传输。
                    return chain.doFilter(context);
                }
                return CompletableFuture.<Void>completedFuture(null);
            }
            if (rawBytes != null && rawBytes.length > 0) {
                boolean plusAsSpace = contentType != null
                        && contentType.toLowerCase(Locale.ROOT).startsWith(FORM_URLENCODED);
                String decoded = new String(rawBytes, StandardCharsets.UTF_8);
                WafRule bodyHit = matcher.findFirst(
                        decoded, 0, decoded.length(), maxBodyInspectBytes, true, plusAsSpace);
                if (bodyHit != null) {
                    return handleHit(context, chain, bodyHit, FIELD_BODY);
                }
            }
            return chain.doFilter(context);
        }).thenCompose(stage -> stage);
    }

    private static boolean isAllAscii(ByteBuf buf, int offset, int length) {
        int end = offset + length;
        for (int i = offset; i < end; i++) {
            if (buf.getByte(i) < 0) {
                return false;
            }
        }
        return true;
    }

    private CompletableFuture<Void> handleHit(
            RequestContext context,
            FilterChain chain,
            WafRule rule,
            String field) {
        String customRuleId = resolveCustomRuleId(rule);
        String hitLabel = customRuleId == null
                ? rule.hitLabel()
                : rule.category() + ":" + customRuleId + ":" + rule.pattern();
        context.setAttribute(ATTR_WAF_HIT, hitLabel);
        if (customRuleId != null) {
            context.setAttribute(ATTR_WAF_RULE_ID, customRuleId);
        }
        if (mode == WafMode.LOG) {
            log.warn(
                    "WAF 观测命中: rule={}, field={}, method={}, path={}, clientIp={}",
                    hitLabel,
                    field,
                    context.requestMethod(),
                    context.requestPath(),
                    context.clientIp());
            return chain.doFilter(context);
        }
        log.warn(
                "WAF 拦截请求: rule={}, field={}, status={}, method={}, path={}, clientIp={}",
                hitLabel,
                field,
                status,
                context.requestMethod(),
                context.requestPath(),
                context.clientIp());
        context.reject(status, message);
        return CompletableFuture.completedFuture(null);
    }

    private String resolveCustomRuleId(WafRule rule) {
        if (customRuleIds == null) {
            return null;
        }
        return customRuleIds.get(rule.category() + "\0" + rule.pattern());
    }

    private static Map<String, String> buildCustomRuleIdIndex(List<WafConfig.CustomRule> customRules) {
        if (customRules == null || customRules.isEmpty()) {
            return null;
        }
        Map<String, String> index = new HashMap<>(customRules.size() * 2);
        for (WafConfig.CustomRule custom : customRules) {
            String key = custom.category() + "\0" + WafRuleSets.normalizePattern(custom.pattern());
            index.putIfAbsent(key, custom.id());
        }
        return index;
    }

    /** 面向纯 ASCII {@link ByteBuf} 切片的零拷贝 {@link CharSequence} 视图，不移动 {@code readerIndex}。 */
    private static final class ByteBufAsciiCharSequence implements CharSequence {

        private final ByteBuf buf;
        private final int offset;
        private final int length;

        ByteBufAsciiCharSequence(ByteBuf buf, int offset, int length) {
            this.buf = buf;
            this.offset = offset;
            this.length = length;
        }

        @Override
        public int length() {
            return length;
        }

        @Override
        public char charAt(int index) {
            return (char) (buf.getByte(offset + index) & 0x7F);
        }

        @Override
        public CharSequence subSequence(int start, int end) {
            return new ByteBufAsciiCharSequence(buf, offset + start, end - start);
        }

        @Override
        public String toString() {
            return buf.toString(offset, length, StandardCharsets.US_ASCII);
        }
    }
}
