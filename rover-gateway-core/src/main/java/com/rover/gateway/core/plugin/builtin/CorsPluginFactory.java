package com.rover.gateway.core.plugin.builtin;

import com.rover.common.constants.HttpConstants;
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
import io.netty.handler.codec.http.HttpHeaders;
import io.netty.handler.codec.http.HttpMethod;
import io.netty.handler.codec.http.HttpRequest;
import io.netty.util.AsciiString;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CompletableFuture;

/**
 * 内置 CORS 跨域插件（{@code cors}）：自动处理 {@code OPTIONS} 预检请求并在常规响应上登记预编译 CORS 响应头。
 *
 * <p>热路径零分配设计：预编译 Netty {@link AsciiString} 请求头名、静态响应头操作与显式白名单 Origin 的
 * {@link ResponseHeaderOp} 及预检头表，常规与预检请求均避免每请求重复构造临时集合与对象。
 */
public final class CorsPluginFactory implements RoutePluginFactory {

    public static final String NAME = "cors";
    public static final int DEFAULT_PRIORITY = 150;

    private static final String WILDCARD = "*";
    private static final String TRUE_VALUE = "true";
    private static final String DEFAULT_METHODS = "GET,POST,PUT,PATCH,DELETE,OPTIONS";
    private static final long DEFAULT_MAX_AGE = 3600L;
    private static final int PREFLIGHT_STATUS = 204;
    private static final int DYNAMIC_ORIGIN_CACHE_SIZE = 64;
    private static final int DYNAMIC_ORIGIN_CACHE_MASK = DYNAMIC_ORIGIN_CACHE_SIZE - 1;
    private static final int MAX_CACHED_ORIGIN_LENGTH = 256;

    private static final String HDR_ORIGIN = "Origin";
    private static final String HDR_REQ_METHOD = "Access-Control-Request-Method";
    private static final String HDR_REQ_HEADERS = "Access-Control-Request-Headers";
    private static final String HDR_ALLOW_ORIGIN = "Access-Control-Allow-Origin";
    private static final String HDR_ALLOW_METHODS = "Access-Control-Allow-Methods";
    private static final String HDR_ALLOW_HEADERS = "Access-Control-Allow-Headers";
    private static final String HDR_EXPOSE_HEADERS = "Access-Control-Expose-Headers";
    private static final String HDR_ALLOW_CREDENTIALS = "Access-Control-Allow-Credentials";
    private static final String HDR_MAX_AGE = "Access-Control-Max-Age";
    private static final String HDR_VARY = "Vary";

    static final AsciiString ASCII_ORIGIN = AsciiString.cached(HDR_ORIGIN);
    static final AsciiString ASCII_REQ_METHOD = AsciiString.cached(HDR_REQ_METHOD);
    static final AsciiString ASCII_REQ_HEADERS = AsciiString.cached(HDR_REQ_HEADERS);
    static final AsciiString ASCII_ALLOW_ORIGIN = AsciiString.cached(HDR_ALLOW_ORIGIN);
    static final AsciiString ASCII_ALLOW_METHODS = AsciiString.cached(HDR_ALLOW_METHODS);
    static final AsciiString ASCII_ALLOW_HEADERS = AsciiString.cached(HDR_ALLOW_HEADERS);
    static final AsciiString ASCII_EXPOSE_HEADERS = AsciiString.cached(HDR_EXPOSE_HEADERS);
    static final AsciiString ASCII_ALLOW_CREDENTIALS = AsciiString.cached(HDR_ALLOW_CREDENTIALS);
    static final AsciiString ASCII_MAX_AGE = AsciiString.cached(HDR_MAX_AGE);
    static final AsciiString ASCII_VARY = AsciiString.cached(HDR_VARY);
    static final AsciiString ASCII_WILDCARD = AsciiString.cached(WILDCARD);
    static final AsciiString ASCII_TRUE = AsciiString.cached(TRUE_VALUE);
    static final AsciiString ASCII_ORIGIN_VALUE = AsciiString.cached(HDR_ORIGIN);

    private static final ResponseHeaderOp OP_ALLOW_ORIGIN_WILDCARD = ResponseHeaderOp.set(HDR_ALLOW_ORIGIN, WILDCARD);
    private static final ResponseHeaderOp OP_ADD_VARY_ORIGIN = ResponseHeaderOp.add(HDR_VARY, HDR_ORIGIN);
    private static final ResponseHeaderOp OP_ALLOW_CREDENTIALS_TRUE =
            ResponseHeaderOp.set(HDR_ALLOW_CREDENTIALS, TRUE_VALUE);
    private static final Map<String, String> REJECTED_PREFLIGHT_HEADERS = Map.of(HDR_VARY, HDR_ORIGIN);

    private static final PluginMetadata METADATA = PluginMetadata.of(
            NAME,
            DEFAULT_PRIORITY,
            "自动响应浏览器 CORS 预检并为合法跨域请求附加标准 CORS 响应头",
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
        List<String> origins = BuiltinPluginSupport.stringOrList(config, "allowOrigins");
        if (origins.isEmpty()) {
            boolean explicitlyEmpty = config != null && config.containsKey("allowOrigins")
                    && config.get("allowOrigins") != null;
            Checks.isTrue(!explicitlyEmpty, () -> new IllegalArgumentException("配置项 'allowOrigins' 不能为空"));
            origins = List.of(WILDCARD);
        }
        boolean allowAllOrigins = false;
        Set<String> allowedOriginSet = new HashSet<>(origins.size());
        for (String origin : origins) {
            BuiltinPluginSupport.validateHeaderValue(origin, "allowOrigins");
            if (WILDCARD.equals(origin)) {
                allowAllOrigins = true;
            } else {
                allowedOriginSet.add(origin);
            }
        }
        String allowMethods = BuiltinPluginSupport.joinedHeaderList(config, "allowMethods", DEFAULT_METHODS);
        String allowHeaders = BuiltinPluginSupport.joinedHeaderList(config, "allowHeaders", WILDCARD);
        String exposeHeaders = parseOptionalExposeHeaders(config);
        boolean allowCredentials = PluginConfigReader.boolValue(config, "allowCredentials", false);
        long maxAgeSeconds = PluginConfigReader.longValue(config, "maxAgeSeconds", DEFAULT_MAX_AGE);
        Checks.isTrue(maxAgeSeconds >= 0, () -> new IllegalArgumentException("配置项 'maxAgeSeconds' 不能为负数"));

        return new CorsPlugin(
                allowAllOrigins,
                Set.copyOf(allowedOriginSet),
                allowMethods,
                allowHeaders,
                exposeHeaders,
                allowCredentials,
                Long.toString(maxAgeSeconds));
    }

    private static String parseOptionalExposeHeaders(Map<String, Object> config) {
        if (config == null || !config.containsKey("exposeHeaders") || config.get("exposeHeaders") == null) {
            return null;
        }
        List<String> items = BuiltinPluginSupport.stringOrList(config, "exposeHeaders");
        if (items.isEmpty()) {
            return null;
        }
        return BuiltinPluginSupport.validateHeaderValue(String.join(",", items), "exposeHeaders");
    }

    /** 预编译 ASCII 响应头名与头值对（纯 ASCII 为 {@link AsciiString}，非 ASCII 保留原 {@link String}）。 */
    record AsciiHeaderPair(AsciiString name, CharSequence value) {

        void applySetTo(HttpHeaders headers) {
            headers.set(name, value);
        }
    }

    static final class CorsPlugin implements RoutePlugin {

        private final boolean allowAllOrigins;
        private final String singleAllowedOrigin;
        private final ResponseHeaderOp singleAllowedOriginOp;
        private final Map<String, ResponseHeaderOp> precompiledOriginOps;
        private final Map<String, Map<String, String>> precompiledOriginPreflights;
        private final String allowMethods;
        private final String allowHeaders;
        private final String exposeHeaders;
        private final CharSequence allowMethodsCompiled;
        private final CharSequence allowHeadersCompiled;
        private final CharSequence exposeHeadersCompiled;
        private final AsciiString maxAgeCompiled;
        private final boolean allowCredentials;
        private final boolean echoRequestedHeaders;
        private final String maxAgeValue;
        private final boolean wildcardStatic;
        private final Map<String, String> staticPreflightHeaders;
        private final AsciiHeaderPair[] staticPreflightAsciiHeaders;
        private final ResponseHeaderOp singleStaticNormalOp;
        private final ResponseHeaderOp[] staticNormalOps;
        private final AsciiHeaderPair[] staticNormalAsciiHeaders;
        private final ResponseHeaderOp[] dynamicNormalExtraOps;
        private final AsciiHeaderPair[] dynamicNormalExtraAsciiHeaders;
        private final DynamicOriginEntry[] dynamicOriginCache;

        private CorsPlugin(
                boolean allowAllOrigins,
                Set<String> allowedOrigins,
                String allowMethods,
                String allowHeaders,
                String exposeHeaders,
                boolean allowCredentials,
                String maxAgeValue) {
            this.allowAllOrigins = allowAllOrigins;
            this.allowMethods = allowMethods;
            this.allowHeaders = allowHeaders;
            this.exposeHeaders = exposeHeaders;
            this.allowMethodsCompiled = HeaderRewritePluginFactory.compileHeaderValue(allowMethods);
            this.allowHeadersCompiled = HeaderRewritePluginFactory.compileHeaderValue(allowHeaders);
            this.exposeHeadersCompiled = exposeHeaders == null
                    ? null
                    : HeaderRewritePluginFactory.compileHeaderValue(exposeHeaders);
            this.maxAgeCompiled = AsciiString.cached(maxAgeValue);
            this.allowCredentials = allowCredentials;
            this.echoRequestedHeaders = allowCredentials && WILDCARD.equals(allowHeaders);
            this.maxAgeValue = maxAgeValue;
            this.wildcardStatic = allowAllOrigins && !allowCredentials;
            this.staticPreflightHeaders = wildcardStatic ? buildStaticPreflightHeaders() : Map.of();
            this.staticPreflightAsciiHeaders = wildcardStatic
                    ? buildStaticPreflightAsciiHeaders()
                    : new AsciiHeaderPair[0];
            this.staticNormalOps = wildcardStatic ? buildStaticNormalOps() : new ResponseHeaderOp[0];
            this.staticNormalAsciiHeaders = wildcardStatic
                    ? buildStaticNormalAsciiHeaders()
                    : new AsciiHeaderPair[0];
            this.singleStaticNormalOp = staticNormalOps.length == 1 ? staticNormalOps[0] : null;
            this.dynamicNormalExtraOps = wildcardStatic ? new ResponseHeaderOp[0] : buildDynamicNormalExtraOps();
            this.dynamicNormalExtraAsciiHeaders = wildcardStatic
                    ? new AsciiHeaderPair[0]
                    : buildDynamicNormalExtraAsciiHeaders();
            this.dynamicOriginCache = (allowAllOrigins && allowCredentials)
                    ? new DynamicOriginEntry[DYNAMIC_ORIGIN_CACHE_SIZE]
                    : null;

            if (!allowAllOrigins && allowedOrigins.size() == 1) {
                String sole = allowedOrigins.iterator().next();
                this.singleAllowedOrigin = sole;
                this.singleAllowedOriginOp = ResponseHeaderOp.set(HDR_ALLOW_ORIGIN, sole);
                this.precompiledOriginOps = Map.of();
            } else if (!allowAllOrigins && !allowedOrigins.isEmpty()) {
                this.singleAllowedOrigin = null;
                this.singleAllowedOriginOp = null;
                Map<String, ResponseHeaderOp> ops = new HashMap<>(allowedOrigins.size() * 2);
                for (String origin : allowedOrigins) {
                    ops.put(origin, ResponseHeaderOp.set(HDR_ALLOW_ORIGIN, origin));
                }
                this.precompiledOriginOps = ops;
            } else {
                this.singleAllowedOrigin = null;
                this.singleAllowedOriginOp = null;
                this.precompiledOriginOps = Map.of();
            }

            if (!allowAllOrigins && !echoRequestedHeaders && !allowedOrigins.isEmpty()) {
                Map<String, Map<String, String>> preflights = new HashMap<>(allowedOrigins.size() * 2);
                for (String origin : allowedOrigins) {
                    preflights.put(origin, Collections.unmodifiableMap(buildDynamicPreflightHeaders(origin, null)));
                }
                this.precompiledOriginPreflights = preflights;
            } else {
                this.precompiledOriginPreflights = Map.of();
            }
        }

        @Override
        public CompletableFuture<Void> execute(RequestContext context, FilterChain chain) {
            HttpRequest nettyRequest = (context instanceof GatewayRequestContext gatewayContext)
                    ? gatewayContext.getRequest()
                    : null;
            HttpHeaders nettyHeaders = nettyRequest != null ? nettyRequest.headers() : null;

            String origin = nettyHeaders != null
                    ? nettyHeaders.get(ASCII_ORIGIN)
                    : context.requestHeader(HDR_ORIGIN);
            if (origin == null || origin.isEmpty()) {
                return chain.doFilter(context);
            }

            ResponseHeaderOp matchedOriginOp = null;
            boolean originAllowed = allowAllOrigins;
            if (!allowAllOrigins) {
                if (singleAllowedOrigin != null) {
                    if (singleAllowedOrigin.equals(origin)) {
                        originAllowed = true;
                        matchedOriginOp = singleAllowedOriginOp;
                    }
                } else {
                    matchedOriginOp = precompiledOriginOps.get(origin);
                    originAllowed = matchedOriginOp != null;
                }
            } else if (dynamicOriginCache != null) {
                matchedOriginOp = lookupCachedDynamicOriginOp(origin);
            }

            // 命中编译期已校验的显式白名单或已校验动态 Origin 缓存时可跳过 CRLF 扫描；其余路径严格检查安全边界。
            if (matchedOriginOp == null && BuiltinPluginSupport.containsLineBreakOrNull(origin)) {
                return chain.doFilter(context);
            }

            boolean isOptions = nettyRequest != null
                    ? HttpMethod.OPTIONS.equals(nettyRequest.method())
                    : HttpConstants.METHOD_OPTIONS.equalsIgnoreCase(context.requestMethod());
            boolean preflight = isOptions && ((nettyHeaders != null
                    ? nettyHeaders.get(ASCII_REQ_METHOD)
                    : context.requestHeader(HDR_REQ_METHOD)) != null);

            if (!originAllowed) {
                if (preflight) {
                    context.writeResponse(PREFLIGHT_STATUS, null, REJECTED_PREFLIGHT_HEADERS, "");
                    return CompletableFuture.completedFuture(null);
                }
                return chain.doFilter(context);
            }

            if (preflight) {
                Map<String, String> headers;
                if (wildcardStatic) {
                    headers = staticPreflightHeaders;
                } else {
                    Map<String, String> precompiled = precompiledOriginPreflights.get(origin);
                    if (precompiled != null) {
                        headers = precompiled;
                    } else {
                        String requestedHeaders = nettyHeaders != null
                                ? nettyHeaders.get(ASCII_REQ_HEADERS)
                                : context.requestHeader(HDR_REQ_HEADERS);
                        headers = buildDynamicPreflightHeaders(origin, requestedHeaders);
                    }
                }
                context.writeResponse(PREFLIGHT_STATUS, null, headers, "");
                return CompletableFuture.completedFuture(null);
            }

            if (wildcardStatic) {
                if (singleStaticNormalOp != null) {
                    context.addResponseHeaderOp(singleStaticNormalOp);
                } else {
                    for (int i = 0; i < staticNormalOps.length; i++) {
                        context.addResponseHeaderOp(staticNormalOps[i]);
                    }
                }
            } else {
                ResponseHeaderOp originOp = matchedOriginOp != null
                        ? matchedOriginOp
                        : resolveDynamicOriginOp(origin);
                context.addResponseHeaderOp(originOp);
                for (int i = 0; i < dynamicNormalExtraOps.length; i++) {
                    context.addResponseHeaderOp(dynamicNormalExtraOps[i]);
                }
            }
            return chain.doFilter(context);
        }

        AsciiHeaderPair[] staticPreflightAsciiHeaders() {
            return staticPreflightAsciiHeaders;
        }

        AsciiHeaderPair[] staticNormalAsciiHeaders() {
            return staticNormalAsciiHeaders;
        }

        AsciiHeaderPair[] dynamicNormalExtraAsciiHeaders() {
            return dynamicNormalExtraAsciiHeaders;
        }

        private ResponseHeaderOp lookupCachedDynamicOriginOp(String origin) {
            int hash = origin.hashCode();
            int slot = (hash ^ (hash >>> 16)) & DYNAMIC_ORIGIN_CACHE_MASK;
            DynamicOriginEntry cached = dynamicOriginCache[slot];
            if (cached != null && (cached.origin == origin || cached.origin.equals(origin))) {
                return cached.op;
            }
            return null;
        }

        private ResponseHeaderOp resolveDynamicOriginOp(String origin) {
            ResponseHeaderOp op = ResponseHeaderOp.set(HDR_ALLOW_ORIGIN, origin);
            if (dynamicOriginCache != null && origin.length() <= MAX_CACHED_ORIGIN_LENGTH) {
                int hash = origin.hashCode();
                int slot = (hash ^ (hash >>> 16)) & DYNAMIC_ORIGIN_CACHE_MASK;
                dynamicOriginCache[slot] = new DynamicOriginEntry(origin, op);
            }
            return op;
        }

        private Map<String, String> buildStaticPreflightHeaders() {
            Map<String, String> headers = new LinkedHashMap<>(6);
            headers.put(HDR_ALLOW_ORIGIN, WILDCARD);
            headers.put(HDR_ALLOW_METHODS, allowMethods);
            headers.put(HDR_ALLOW_HEADERS, allowHeaders);
            headers.put(HDR_MAX_AGE, maxAgeValue);
            if (exposeHeaders != null) {
                headers.put(HDR_EXPOSE_HEADERS, exposeHeaders);
            }
            return Collections.unmodifiableMap(headers);
        }

        private AsciiHeaderPair[] buildStaticPreflightAsciiHeaders() {
            List<AsciiHeaderPair> pairs = new ArrayList<>(5);
            pairs.add(new AsciiHeaderPair(ASCII_ALLOW_ORIGIN, ASCII_WILDCARD));
            pairs.add(new AsciiHeaderPair(ASCII_ALLOW_METHODS, allowMethodsCompiled));
            pairs.add(new AsciiHeaderPair(ASCII_ALLOW_HEADERS, allowHeadersCompiled));
            pairs.add(new AsciiHeaderPair(ASCII_MAX_AGE, maxAgeCompiled));
            if (exposeHeadersCompiled != null) {
                pairs.add(new AsciiHeaderPair(ASCII_EXPOSE_HEADERS, exposeHeadersCompiled));
            }
            return pairs.toArray(new AsciiHeaderPair[0]);
        }

        private Map<String, String> buildDynamicPreflightHeaders(String origin, String requestedHeaders) {
            Map<String, String> headers = new LinkedHashMap<>(8);
            headers.put(HDR_ALLOW_ORIGIN, origin);
            headers.put(HDR_VARY, HDR_ORIGIN);
            headers.put(HDR_ALLOW_METHODS, allowMethods);
            String effectiveAllowHeaders = allowHeaders;
            if (echoRequestedHeaders
                    && requestedHeaders != null
                    && !requestedHeaders.isBlank()
                    && !BuiltinPluginSupport.containsLineBreakOrNull(requestedHeaders)) {
                effectiveAllowHeaders = requestedHeaders;
            }
            headers.put(HDR_ALLOW_HEADERS, effectiveAllowHeaders);
            headers.put(HDR_MAX_AGE, maxAgeValue);
            if (allowCredentials) {
                headers.put(HDR_ALLOW_CREDENTIALS, TRUE_VALUE);
            }
            if (exposeHeaders != null) {
                headers.put(HDR_EXPOSE_HEADERS, exposeHeaders);
            }
            return headers;
        }

        private ResponseHeaderOp[] buildStaticNormalOps() {
            List<ResponseHeaderOp> ops = new ArrayList<>(2);
            ops.add(OP_ALLOW_ORIGIN_WILDCARD);
            if (exposeHeaders != null) {
                ops.add(ResponseHeaderOp.set(HDR_EXPOSE_HEADERS, exposeHeaders));
            }
            return ops.toArray(new ResponseHeaderOp[0]);
        }

        private AsciiHeaderPair[] buildStaticNormalAsciiHeaders() {
            List<AsciiHeaderPair> pairs = new ArrayList<>(2);
            pairs.add(new AsciiHeaderPair(ASCII_ALLOW_ORIGIN, ASCII_WILDCARD));
            if (exposeHeadersCompiled != null) {
                pairs.add(new AsciiHeaderPair(ASCII_EXPOSE_HEADERS, exposeHeadersCompiled));
            }
            return pairs.toArray(new AsciiHeaderPair[0]);
        }

        private ResponseHeaderOp[] buildDynamicNormalExtraOps() {
            List<ResponseHeaderOp> ops = new ArrayList<>(3);
            ops.add(OP_ADD_VARY_ORIGIN);
            if (allowCredentials) {
                ops.add(OP_ALLOW_CREDENTIALS_TRUE);
            }
            if (exposeHeaders != null) {
                ops.add(ResponseHeaderOp.set(HDR_EXPOSE_HEADERS, exposeHeaders));
            }
            return ops.toArray(new ResponseHeaderOp[0]);
        }

        private AsciiHeaderPair[] buildDynamicNormalExtraAsciiHeaders() {
            List<AsciiHeaderPair> pairs = new ArrayList<>(3);
            pairs.add(new AsciiHeaderPair(ASCII_VARY, ASCII_ORIGIN_VALUE));
            if (allowCredentials) {
                pairs.add(new AsciiHeaderPair(ASCII_ALLOW_CREDENTIALS, ASCII_TRUE));
            }
            if (exposeHeadersCompiled != null) {
                pairs.add(new AsciiHeaderPair(ASCII_EXPOSE_HEADERS, exposeHeadersCompiled));
            }
            return pairs.toArray(new AsciiHeaderPair[0]);
        }
    }

    private record DynamicOriginEntry(String origin, ResponseHeaderOp op) {
    }
}
