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
import com.rover.gateway.core.plugin.jwt.JwkKey;
import com.rover.gateway.core.plugin.jwt.JwkParser;
import com.rover.gateway.core.plugin.jwt.JwksKeyProvider;
import com.rover.gateway.core.plugin.jwt.JwksKeySet;
import com.rover.gateway.core.plugin.jwt.JwtAlgorithm;
import com.rover.gateway.core.plugin.jwt.JwtSignatureVerifier;
import com.rover.gateway.core.plugin.jwt.JwtTokenCodec;
import io.netty.channel.ChannelHandlerContext;
import io.netty.channel.EventLoop;
import io.netty.handler.codec.http.HttpHeaders;
import io.netty.util.AsciiString;
import java.net.URI;
import java.util.Collections;
import java.util.EnumSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReferenceArray;
import java.util.function.LongSupplier;
import java.util.function.Supplier;

/**
 * 内置 JWT 鉴权插件（{@code jwt-auth}）：基于纯 JDK 17 零新增依赖校验 HS256/HS384/HS512、
 * RS256/RS384/RS512、ES256/ES384/ES512 签名，支持静态密钥、内联 JWKS、远程 {@code jwksUri}
 * 与 OIDC {@code /.well-known/openid-configuration} 自动发现及平滑轮转。
 *
 * <p>安全与性能设计：
 * <ul>
 *   <li>严格算法白名单（禁止 {@code alg:none}，且在结构上彻底隔离对称与非对称验签路径，防算法混淆攻击）；</li>
 *   <li>单插件实例持有 4,096 槽有界已验签 Token 缓存，覆盖 HS/RS/ES 全部算法，命中时零加密/JSON 分配且重验
 *       {@code exp}/{@code nbf} 与密钥集版本号；</li>
 *   <li>未命中路径对 {@code kid} 走 O(1) 不可变快照无锁查找，未知 {@code kid} 走单飞异步刷新与冷却防击穿限频。</li>
 * </ul>
 */
public final class JwtAuthPluginFactory implements RoutePluginFactory {

    public static final String NAME = "jwt-auth";
    public static final int DEFAULT_PRIORITY = 210;
    public static final String ATTR_CLAIMS = "rover.plugin.jwt.claims";
    public static final String ATTR_SUBJECT = "rover.plugin.jwt.subject";

    /** 单个插件实例缓存的合法已验签 Token 上限（2 的幂便于无分支环形淘汰）。 */
    static final int VERIFIED_TOKEN_CACHE_MAX_SIZE = 4096;
    private static final int CACHE_RING_MASK = VERIFIED_TOKEN_CACHE_MAX_SIZE - 1;
    private static final int MAX_CACHED_HEADER_LENGTH = 8192;

    private static final String DEFAULT_HEADER = "Authorization";
    private static final String DEFAULT_PREFIX = "Bearer ";
    private static final long DEFAULT_CLOCK_SKEW_SECONDS = 30L;
    private static final int DEFAULT_STATUS = 401;
    private static final String DEFAULT_MESSAGE = "Unauthorized";
    private static final long DEFAULT_JWKS_REFRESH_SECONDS = 300L;
    private static final long DEFAULT_JWKS_TIMEOUT_MS = 3000L;
    private static final long DEFAULT_JWKS_MIN_UNKNOWN_KID_REFRESH_SECONDS = 15L;

    private static final LongSupplier SYSTEM_EPOCH_SECONDS = () -> System.currentTimeMillis() / 1000L;

    private static final PluginMetadata METADATA = PluginMetadata.of(
            NAME,
            DEFAULT_PRIORITY,
            "零依赖校验 HS/RS/ES 系列 JWT 签名、标准声明，支持 PEM/JWKS/OIDC 自动发现与密钥平滑轮转",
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
        return create(config, SYSTEM_EPOCH_SECONDS, System::nanoTime);
    }

    /** 供单元测试注入可控时钟（秒级），以便确定性验证缓存命中与过期剔除行为。 */
    RoutePlugin create(Map<String, Object> config, LongSupplier epochSecondsClock) {
        return create(config, epochSecondsClock, System::nanoTime);
    }

    /** 供单元测试同时注入可控秒级时钟与单调纳秒时钟（用于验证 JWKS 未知 kid 刷新冷却窗口）。 */
    RoutePlugin create(Map<String, Object> config, LongSupplier epochSecondsClock, LongSupplier nanoClock) {
        String header = BuiltinPluginSupport.validateHeaderName(
                PluginConfigReader.string(config, "header", DEFAULT_HEADER),
                "header");
        String prefix = PluginConfigReader.string(config, "prefix", DEFAULT_PREFIX);
        String issuerRaw = PluginConfigReader.string(config, "issuer");
        String issuer = (issuerRaw == null || issuerRaw.isBlank()) ? null : issuerRaw.strip();
        String audienceRaw = PluginConfigReader.string(config, "audience");
        String audience = (audienceRaw == null || audienceRaw.isBlank()) ? null : audienceRaw.strip();
        long clockSkewSeconds = PluginConfigReader.longValue(config, "clockSkewSeconds", DEFAULT_CLOCK_SKEW_SECONDS);
        Checks.isTrue(clockSkewSeconds >= 0, () -> new IllegalArgumentException("配置项 'clockSkewSeconds' 不能为负数"));
        boolean requireExp = PluginConfigReader.boolValue(config, "requireExp", true);
        String subjectHeaderRaw = PluginConfigReader.string(config, "subjectHeader");
        String subjectHeader = (subjectHeaderRaw == null || subjectHeaderRaw.isBlank())
                ? null
                : BuiltinPluginSupport.validateHeaderName(subjectHeaderRaw, "subjectHeader");
        boolean hideCredentials = PluginConfigReader.boolValue(config, "hideCredentials", false);
        int status = BuiltinPluginSupport.validateStatus(
                PluginConfigReader.intValue(config, "status", DEFAULT_STATUS),
                "status");
        String message = PluginConfigReader.string(config, "message", DEFAULT_MESSAGE);

        JwtSignatureVerifier verifier = buildVerifier(config, nanoClock);
        LongSupplier clock = epochSecondsClock == null ? SYSTEM_EPOCH_SECONDS : epochSecondsClock;
        return new JwtAuthPlugin(
                verifier,
                header,
                prefix,
                issuer,
                audience,
                clockSkewSeconds,
                requireExp,
                subjectHeader,
                hideCredentials,
                status,
                message,
                clock);
    }

    private static JwtSignatureVerifier buildVerifier(Map<String, Object> config, LongSupplier nanoClock) {
        KeySource source = detectKeySource(config);
        Set<JwtAlgorithm> configuredAlgorithms = parseConfiguredAlgorithms(config);

        return switch (source) {
            case SECRET -> {
                String secret = PluginConfigReader.requiredString(config, "secret");
                Set<JwtAlgorithm> allowed = configuredAlgorithms != null
                        ? configuredAlgorithms
                        : EnumSet.of(JwtAlgorithm.HS256);
                yield JwtSignatureVerifier.forHmac(secret, allowed);
            }
            case PUBLIC_KEY -> {
                String pem = PluginConfigReader.requiredString(config, "publicKey");
                JwkKey key = JwkParser.parsePublicKeyPem(pem);
                Set<JwtAlgorithm> allowed = configuredAlgorithms != null
                        ? configuredAlgorithms
                        : defaultAlgorithmsForPublicKey(key);
                validatePublicKeyAlgorithms(key, allowed);
                yield JwtSignatureVerifier.forAsymmetric(JwksKeyProvider.staticKeys(List.of(key)), allowed);
            }
            case INLINE_JWKS -> {
                List<JwkKey> keys = parseInlineJwks(config.get("jwks"));
                Checks.isTrue(
                        !keys.isEmpty(),
                        () -> new IllegalArgumentException("配置项 'jwks' 未包含任何合法的 RSA/EC 验签公钥"));
                Set<JwtAlgorithm> allowed = configuredAlgorithms != null
                        ? configuredAlgorithms
                        : JwtAlgorithm.allAsymmetric();
                yield JwtSignatureVerifier.forAsymmetric(JwksKeyProvider.staticKeys(keys), allowed);
            }
            case JWKS_URI -> {
                URI jwksUri = JwkParser.validateHttpUri(
                        PluginConfigReader.requiredString(config, "jwksUri"),
                        "jwksUri");
                Set<JwtAlgorithm> allowed = configuredAlgorithms != null
                        ? configuredAlgorithms
                        : JwtAlgorithm.allAsymmetric();
                validateAsymmetricOnly(allowed);
                RemoteJwksTiming timing = parseRemoteTimings(config);
                JwksKeyProvider provider = JwksKeyProvider.remoteJwks(
                        jwksUri, timing.refreshSeconds, timing.timeoutMs, timing.minUnknownKidRefreshSeconds, nanoClock);
                yield JwtSignatureVerifier.forAsymmetric(provider, allowed);
            }
            case OIDC_ISSUER -> {
                URI discoveryUri = JwkParser.buildOidcDiscoveryUri(
                        PluginConfigReader.requiredString(config, "oidcIssuer"));
                Set<JwtAlgorithm> allowed = configuredAlgorithms != null
                        ? configuredAlgorithms
                        : JwtAlgorithm.allAsymmetric();
                validateAsymmetricOnly(allowed);
                RemoteJwksTiming timing = parseRemoteTimings(config);
                JwksKeyProvider provider = JwksKeyProvider.oidcDiscovery(
                        discoveryUri,
                        timing.refreshSeconds,
                        timing.timeoutMs,
                        timing.minUnknownKidRefreshSeconds,
                        nanoClock);
                yield JwtSignatureVerifier.forAsymmetric(provider, allowed);
            }
        };
    }

    private static KeySource detectKeySource(Map<String, Object> config) {
        boolean hasSecret = hasNonNull(config, "secret");
        boolean hasPublicKey = hasNonNull(config, "publicKey");
        boolean hasJwks = hasNonNull(config, "jwks");
        boolean hasJwksUri = hasNonNull(config, "jwksUri");
        boolean hasOidcIssuer = hasNonNull(config, "oidcIssuer");

        int count = (hasSecret ? 1 : 0)
                + (hasPublicKey ? 1 : 0)
                + (hasJwks ? 1 : 0)
                + (hasJwksUri ? 1 : 0)
                + (hasOidcIssuer ? 1 : 0);
        if (count == 0) {
            throw new IllegalArgumentException(
                    "缺少密钥配置：必须指定 secret/publicKey/jwks/jwksUri/oidcIssuer 之一");
        }
        if (count > 1) {
            throw new IllegalArgumentException(
                    "密钥来源配置冲突：secret/publicKey/jwks/jwksUri/oidcIssuer 仅允许指定一项");
        }
        if (hasSecret) {
            return KeySource.SECRET;
        }
        if (hasPublicKey) {
            return KeySource.PUBLIC_KEY;
        }
        if (hasJwks) {
            return KeySource.INLINE_JWKS;
        }
        return hasJwksUri ? KeySource.JWKS_URI : KeySource.OIDC_ISSUER;
    }

    private static Set<JwtAlgorithm> parseConfiguredAlgorithms(Map<String, Object> config) {
        boolean hasSingle = hasNonNull(config, "algorithm");
        boolean hasMulti = hasNonNull(config, "algorithms");
        if (hasSingle && hasMulti) {
            throw new IllegalArgumentException("配置项 'algorithm' 与 'algorithms' 不能同时指定");
        }
        if (hasSingle) {
            return EnumSet.of(JwtAlgorithm.parseConfig(PluginConfigReader.string(config, "algorithm")));
        }
        if (hasMulti) {
            List<String> rawList = BuiltinPluginSupport.stringOrList(config, "algorithms");
            Checks.isTrue(!rawList.isEmpty(), () -> new IllegalArgumentException("配置项 'algorithms' 不能为空"));
            EnumSet<JwtAlgorithm> result = EnumSet.noneOf(JwtAlgorithm.class);
            for (String item : rawList) {
                result.add(JwtAlgorithm.parseConfig(item));
            }
            return result;
        }
        return null;
    }

    private static Set<JwtAlgorithm> defaultAlgorithmsForPublicKey(JwkKey key) {
        if (key.family() == JwtAlgorithm.KeyFamily.RSA) {
            return JwtAlgorithm.allRsa();
        }
        return EnumSet.of(key.ecCurve().expectedAlgorithm());
    }

    private static void validatePublicKeyAlgorithms(JwkKey key, Set<JwtAlgorithm> allowed) {
        validateAsymmetricOnly(allowed);
        for (JwtAlgorithm alg : allowed) {
            if (!key.supports(alg)) {
                throw new IllegalArgumentException(
                        "配置项 'publicKey' 的密钥类型/曲线与允许算法不匹配: " + alg.jwtName());
            }
        }
    }

    private static void validateAsymmetricOnly(Set<JwtAlgorithm> allowed) {
        for (JwtAlgorithm alg : allowed) {
            if (!alg.isAsymmetric()) {
                throw new IllegalArgumentException(
                        "非对称密钥源（publicKey/jwks/jwksUri/oidcIssuer）禁止启用对称算法: " + alg.jwtName());
            }
        }
    }

    private static List<JwkKey> parseInlineJwks(Object raw) {
        if (raw instanceof String json) {
            return JwkParser.parseJwksJson(json);
        }
        if (raw instanceof Map<?, ?> map) {
            return JwkParser.parseJwksMap(map);
        }
        throw new IllegalArgumentException("配置项 'jwks' 必须为 JWKS JSON 字符串或对象 Map");
    }

    private static RemoteJwksTiming parseRemoteTimings(Map<String, Object> config) {
        long refreshSeconds = PluginConfigReader.longValue(
                config, "jwksRefreshSeconds", DEFAULT_JWKS_REFRESH_SECONDS);
        long timeoutMs = PluginConfigReader.longValue(
                config, "jwksTimeoutMs", DEFAULT_JWKS_TIMEOUT_MS);
        long minUnknownKidRefreshSeconds = PluginConfigReader.longValue(
                config, "jwksMinUnknownKidRefreshSeconds", DEFAULT_JWKS_MIN_UNKNOWN_KID_REFRESH_SECONDS);
        Checks.isTrue(refreshSeconds > 0L, () -> new IllegalArgumentException("配置项 'jwksRefreshSeconds' 必须大于 0"));
        Checks.isTrue(timeoutMs > 0L, () -> new IllegalArgumentException("配置项 'jwksTimeoutMs' 必须大于 0"));
        Checks.isTrue(
                minUnknownKidRefreshSeconds >= 0L,
                () -> new IllegalArgumentException("配置项 'jwksMinUnknownKidRefreshSeconds' 不能为负数"));
        return new RemoteJwksTiming(refreshSeconds, timeoutMs, minUnknownKidRefreshSeconds);
    }

    private static boolean hasNonNull(Map<String, Object> config, String key) {
        return config != null && config.get(key) != null;
    }

    private enum KeySource {
        SECRET,
        PUBLIC_KEY,
        INLINE_JWKS,
        JWKS_URI,
        OIDC_ISSUER
    }

    private record RemoteJwksTiming(long refreshSeconds, long timeoutMs, long minUnknownKidRefreshSeconds) {
    }

    /** 完整验签通过后的不可变令牌快照，热路径命中时仅需重验时间边界与密钥集版本号。 */
    private record VerifiedToken(
            Map<String, Object> claims,
            String subject,
            boolean hasExp,
            long expEpochSec,
            boolean hasNbf,
            long nbfEpochSec,
            long keySetVersion) {

        boolean isTimeValid(long nowSeconds, long clockSkewSeconds) {
            if (hasExp && nowSeconds >= JwtTokenCodec.saturatedAdd(expEpochSec, clockSkewSeconds)) {
                return false;
            }
            if (hasNbf && JwtTokenCodec.saturatedAdd(nowSeconds, clockSkewSeconds) < nbfEpochSec) {
                return false;
            }
            return true;
        }
    }

    static final class JwtAuthPlugin implements RoutePlugin {

        private final JwtSignatureVerifier verifier;
        private final String header;
        private final AsciiString headerAscii;
        private final String prefix;
        private final String issuer;
        private final String audience;
        private final long clockSkewSeconds;
        private final boolean requireExp;
        private final String subjectHeader;
        private final AsciiString subjectHeaderAscii;
        private final boolean hideCredentials;
        private final int status;
        private final String message;
        private final LongSupplier epochSecondsClock;
        private final ConcurrentHashMap<String, VerifiedToken> verifiedCache = new ConcurrentHashMap<>(256);
        private final AtomicReferenceArray<String> evictionRing =
                new AtomicReferenceArray<>(VERIFIED_TOKEN_CACHE_MAX_SIZE);
        private final AtomicInteger evictionCursor = new AtomicInteger();

        private JwtAuthPlugin(
                JwtSignatureVerifier verifier,
                String header,
                String prefix,
                String issuer,
                String audience,
                long clockSkewSeconds,
                boolean requireExp,
                String subjectHeader,
                boolean hideCredentials,
                int status,
                String message,
                LongSupplier epochSecondsClock) {
            this.verifier = verifier;
            this.header = header;
            this.headerAscii = AsciiString.cached(header);
            this.prefix = prefix;
            this.issuer = issuer;
            this.audience = audience;
            this.clockSkewSeconds = clockSkewSeconds;
            this.requireExp = requireExp;
            this.subjectHeader = subjectHeader;
            this.subjectHeaderAscii = subjectHeader == null ? null : AsciiString.cached(subjectHeader);
            this.hideCredentials = hideCredentials;
            this.status = status;
            this.message = message;
            this.epochSecondsClock = epochSecondsClock;
        }

        /** 暴露当前缓存条目数供单测验证有界淘汰与过期即时剔除。 */
        int cachedTokenCount() {
            return verifiedCache.size();
        }

        @Override
        public void close() {
            verifier.close();
            verifiedCache.clear();
        }

        @Override
        public CompletableFuture<Void> execute(RequestContext context, FilterChain chain) {
            HttpHeaders nettyHeaders = (context instanceof GatewayRequestContext gatewayContext
                    && gatewayContext.getRequest() != null)
                    ? gatewayContext.getRequest().headers()
                    : null;
            String rawHeader = nettyHeaders != null
                    ? nettyHeaders.get(headerAscii)
                    : context.requestHeader(header);
            if (rawHeader == null || rawHeader.isEmpty()) {
                return reject(context);
            }

            long nowSeconds = epochSecondsClock.getAsLong();
            VerifiedToken verified = verifiedCache.get(rawHeader);
            if (verified != null) {
                if (!verified.isTimeValid(nowSeconds, clockSkewSeconds)) {
                    verifiedCache.remove(rawHeader, verified);
                    return reject(context);
                }
                if (verified.keySetVersion() == verifier.keySetVersion()) {
                    return completeVerified(context, nettyHeaders, chain, verified);
                }
                // 远程 JWKS 发生轮转变更时剔除旧版本缓存并重新验签，确保已撤销密钥即时失效。
                verifiedCache.remove(rawHeader, verified);
            }

            String token = extractToken(rawHeader);
            if (token == null) {
                return reject(context);
            }
            return verifyUncachedToken(context, nettyHeaders, chain, rawHeader, token, nowSeconds);
        }

        private CompletableFuture<Void> verifyUncachedToken(
                RequestContext context,
                HttpHeaders nettyHeaders,
                FilterChain chain,
                String rawHeader,
                String token,
                long nowSeconds) {
            JwtTokenCodec.ParsedJwt parsed = JwtTokenCodec.parseStructureAndHeader(token, verifier);
            if (parsed == null) {
                return reject(context);
            }

            JwtSignatureVerifier.VerifyResult result = verifier.verifyCurrent(
                    parsed.algorithm(), parsed.kid(), token, parsed.dot2(), parsed.providedSignature());
            if (result.status() == JwtSignatureVerifier.VerifyStatus.VALID) {
                return finishAfterSignatureVerified(
                        context, nettyHeaders, chain, rawHeader, token, parsed, nowSeconds, result.keySetVersion());
            }
            if (result.status() == JwtSignatureVerifier.VerifyStatus.NEEDS_REFRESH) {
                CompletableFuture<JwksKeySet> refreshFuture = verifier.refreshOnUnknownKid();
                if (refreshFuture == null) {
                    return reject(context);
                }
                return refreshFuture.thenCompose(refreshedKeys ->
                        dispatchOnEventLoopIfNeeded(context, () -> {
                            if (context.isCompleted()) {
                                return CompletableFuture.completedFuture(null);
                            }
                            JwtSignatureVerifier.VerifyResult retry = verifier.verifyWithKeySet(
                                    refreshedKeys,
                                    parsed.algorithm(),
                                    parsed.kid(),
                                    token,
                                    parsed.dot2(),
                                    parsed.providedSignature());
                            if (retry.status() != JwtSignatureVerifier.VerifyStatus.VALID) {
                                return reject(context);
                            }
                            return finishAfterSignatureVerified(
                                    context,
                                    nettyHeaders,
                                    chain,
                                    rawHeader,
                                    token,
                                    parsed,
                                    epochSecondsClock.getAsLong(),
                                    retry.keySetVersion());
                        }));
            }
            return reject(context);
        }

        private CompletableFuture<Void> finishAfterSignatureVerified(
                RequestContext context,
                HttpHeaders nettyHeaders,
                FilterChain chain,
                String rawHeader,
                String token,
                JwtTokenCodec.ParsedJwt parsed,
                long nowSeconds,
                long keySetVersion) {
            Map<String, Object> claims = JwtTokenCodec.decodeClaims(token, parsed.dot1(), parsed.dot2());
            if (claims == null) {
                return reject(context);
            }
            VerifiedToken verified = validateAndBuildVerifiedToken(claims, nowSeconds, keySetVersion);
            if (verified == null) {
                return reject(context);
            }
            if (rawHeader.length() <= MAX_CACHED_HEADER_LENGTH) {
                cacheVerifiedToken(rawHeader, verified);
            }
            return completeVerified(context, nettyHeaders, chain, verified);
        }

        private CompletableFuture<Void> completeVerified(
                RequestContext context,
                HttpHeaders nettyHeaders,
                FilterChain chain,
                VerifiedToken verified) {
            if (hideCredentials) {
                if (nettyHeaders != null) {
                    nettyHeaders.remove(headerAscii);
                } else {
                    context.removeRequestHeader(header);
                }
            }
            context.setAttribute(ATTR_CLAIMS, verified.claims());
            String subject = verified.subject();
            if (subject != null) {
                context.setAttribute(ATTR_SUBJECT, subject);
                if (subjectHeader != null) {
                    if (nettyHeaders != null) {
                        nettyHeaders.set(subjectHeaderAscii, subject);
                    } else {
                        context.setRequestHeader(subjectHeader, subject);
                    }
                }
            }
            return chain.doFilter(context);
        }

        private CompletableFuture<Void> dispatchOnEventLoopIfNeeded(
                RequestContext context,
                Supplier<CompletableFuture<Void>> action) {
            EventLoop eventLoop = resolveEventLoop(context);
            if (eventLoop == null || eventLoop.inEventLoop()) {
                return action.get();
            }
            CompletableFuture<Void> result = new CompletableFuture<>();
            try {
                eventLoop.execute(() -> {
                    try {
                        CompletableFuture<Void> next = action.get();
                        if (next == null || (next.isDone() && !next.isCompletedExceptionally())) {
                            result.complete(null);
                            return;
                        }
                        next.whenComplete((ignored, err) -> {
                            if (err != null) {
                                result.completeExceptionally(err);
                            } else {
                                result.complete(null);
                            }
                        });
                    } catch (Throwable ex) {
                        result.completeExceptionally(ex);
                    }
                });
            } catch (RejectedExecutionException ex) {
                result.completeExceptionally(ex);
            }
            return result;
        }

        private static EventLoop resolveEventLoop(RequestContext context) {
            if (context instanceof GatewayRequestContext gatewayContext) {
                ChannelHandlerContext chc = gatewayContext.getChannelContext();
                if (chc != null && chc.channel() != null) {
                    return chc.channel().eventLoop();
                }
            }
            return null;
        }

        private void cacheVerifiedToken(String cacheKey, VerifiedToken verified) {
            if (verifiedCache.putIfAbsent(cacheKey, verified) != null) {
                return;
            }
            int slot = evictionCursor.getAndIncrement() & CACHE_RING_MASK;
            String evicted = evictionRing.getAndSet(slot, cacheKey);
            if (evicted != null && !evicted.equals(cacheKey)) {
                verifiedCache.remove(evicted);
            }
        }

        private CompletableFuture<Void> reject(RequestContext context) {
            context.reject(status, message);
            return CompletableFuture.completedFuture(null);
        }

        private String extractToken(String rawHeader) {
            String token = rawHeader;
            if (!prefix.isEmpty()) {
                if (!rawHeader.startsWith(prefix)) {
                    return null;
                }
                token = rawHeader.substring(prefix.length());
            }
            return token.isEmpty() ? null : token;
        }

        private VerifiedToken validateAndBuildVerifiedToken(
                Map<String, Object> claims,
                long nowSeconds,
                long keySetVersion) {
            boolean hasExp = false;
            long expEpochSec = 0L;
            Object expRaw = claims.get("exp");
            if (expRaw != null) {
                Long exp = JwtTokenCodec.toEpochSeconds(expRaw);
                if (exp == null || nowSeconds >= JwtTokenCodec.saturatedAdd(exp, clockSkewSeconds)) {
                    return null;
                }
                hasExp = true;
                expEpochSec = exp;
            } else if (requireExp) {
                return null;
            }

            boolean hasNbf = false;
            long nbfEpochSec = 0L;
            Object nbfRaw = claims.get("nbf");
            if (nbfRaw != null) {
                Long nbf = JwtTokenCodec.toEpochSeconds(nbfRaw);
                if (nbf == null || JwtTokenCodec.saturatedAdd(nowSeconds, clockSkewSeconds) < nbf) {
                    return null;
                }
                hasNbf = true;
                nbfEpochSec = nbf;
            }

            if (issuer != null) {
                Object issRaw = claims.get("iss");
                if (!(issRaw instanceof String iss) || !issuer.equals(iss)) {
                    return null;
                }
            }
            if (audience != null && !JwtTokenCodec.matchesAudience(claims.get("aud"), audience)) {
                return null;
            }

            String subject = JwtTokenCodec.extractSubject(claims);
            if (subjectHeader != null && subject != null && BuiltinPluginSupport.containsLineBreakOrNull(subject)) {
                return null;
            }
            return new VerifiedToken(
                    Collections.unmodifiableMap(claims),
                    subject,
                    hasExp,
                    expEpochSec,
                    hasNbf,
                    nbfEpochSec,
                    keySetVersion);
        }
    }
}
