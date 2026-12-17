package com.rover.gateway.core.plugin.waf;

import com.rover.common.spi.filter.FilterChain;
import com.rover.common.spi.filter.RequestContext;
import com.rover.common.spi.plugin.RoutePlugin;
import com.rover.common.util.Checks;
import com.rover.gateway.core.filter.GatewayRequestContext;
import io.netty.handler.codec.http.HttpHeaders;
import io.netty.util.AsciiString;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * 线性时间抗 ReDoS WAF 路由插件运行时实现：
 * 使用预编译的 {@link AhoCorasickMatcher} 与预编译 Netty {@link AsciiString} 头名数组在热路径上零分配扫描路径、Query 与目标请求头。
 */
public final class WafPlugin implements RoutePlugin {

    /** 命中 WAF 规则后写入 {@link RequestContext} 的共享属性键。 */
    public static final String ATTR_WAF_HIT = "rover.plugin.waf.hit";

    private static final Logger log = LoggerFactory.getLogger(WafPlugin.class);
    private static final String FIELD_PATH = "path";
    private static final String FIELD_QUERY = "query";
    private static final String FIELD_HEADER_PREFIX = "header:";

    private final AhoCorasickMatcher matcher;
    private final WafMode mode;
    private final boolean inspectPath;
    private final boolean inspectQuery;
    private final String[] inspectHeaders;
    private final AsciiString[] inspectHeadersAscii;
    private final String[] headerHitFields;
    private final int maxInspectChars;
    private final int status;
    private final String message;

    public WafPlugin(WafConfig config, AhoCorasickMatcher matcher) {
        Checks.isNotNull(config, () -> new IllegalArgumentException("WAF 配置不能为空"));
        this.matcher = Checks.isNotNull(matcher, () -> new IllegalArgumentException("WAF 自动机不能为空"));
        this.mode = config.mode();
        this.inspectPath = config.inspectPath();
        this.inspectQuery = config.inspectQuery();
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

    private CompletableFuture<Void> handleHit(
            RequestContext context,
            FilterChain chain,
            WafRule rule,
            String field) {
        context.setAttribute(ATTR_WAF_HIT, rule.hitLabel());
        if (mode == WafMode.LOG) {
            log.warn(
                    "WAF 观测命中: rule={}, field={}, method={}, path={}, clientIp={}",
                    rule.hitLabel(),
                    field,
                    context.requestMethod(),
                    context.requestPath(),
                    context.clientIp());
            return chain.doFilter(context);
        }
        log.warn(
                "WAF 拦截请求: rule={}, field={}, status={}, method={}, path={}, clientIp={}",
                rule.hitLabel(),
                field,
                status,
                context.requestMethod(),
                context.requestPath(),
                context.clientIp());
        context.reject(status, message);
        return CompletableFuture.completedFuture(null);
    }
}
