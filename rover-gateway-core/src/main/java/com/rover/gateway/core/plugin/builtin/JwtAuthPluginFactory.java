package com.rover.gateway.core.plugin.builtin;

import com.fasterxml.jackson.core.JsonFactory;
import com.fasterxml.jackson.core.JsonParser;
import com.fasterxml.jackson.core.JsonToken;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.ObjectReader;
import com.rover.common.spi.filter.FilterChain;
import com.rover.common.spi.filter.RequestContext;
import com.rover.common.spi.plugin.PluginConfigReader;
import com.rover.common.spi.plugin.PluginMetadata;
import com.rover.common.spi.plugin.RoutePlugin;
import com.rover.common.spi.plugin.RoutePluginConstants;
import com.rover.common.spi.plugin.RoutePluginFactory;
import com.rover.common.util.Checks;
import com.rover.gateway.core.filter.GatewayRequestContext;
import io.netty.handler.codec.http.HttpHeaders;
import io.netty.util.AsciiString;
import java.io.IOException;
import java.math.BigInteger;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.MessageDigest;
import java.util.Base64;
import java.util.Collection;
import java.util.Collections;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReferenceArray;
import java.util.function.LongSupplier;
import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;

/**
 * 内置 JWT 鉴权插件（{@code jwt-auth}）：基于 JDK 原生 {@link Mac} 零依赖校验 HS256/HS384/HS512 签名、
 * 算法白名单（严格拒绝 {@code alg:none}）、{@code exp}/{@code nbf}/{@code iss}/{@code aud} 声明。
 *
 * <p>热路径性能设计：
 * <ul>
 *   <li>每个插件实例持有有界并发已验签 Token 缓存（最多 4,096 条，仅缓存完整验签通过的合法 Token），
 *       命中时零 Base64/HMAC/JSON 分配且每次严格重验 {@code exp}/{@code nbf}，过期立即剔除并拒绝；</li>
 *   <li>未命中路径采用插件实例绑定的预初始化 {@link Mac} 与线程本地 ASCII 缓冲，避免每请求重复密钥调度与大数组分配，
 *       并用流式 {@link JsonParser} 校验 Header {@code alg} 消除冗余 Map 分配。</li>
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
    private static final int SCRATCH_INITIAL_CAPACITY = 1024;
    private static final int SCRATCH_MAX_RETAINED_CAPACITY = 16384;

    private static final String DEFAULT_ALGORITHM = "HS256";
    private static final String DEFAULT_HEADER = "Authorization";
    private static final String DEFAULT_PREFIX = "Bearer ";
    private static final long DEFAULT_CLOCK_SKEW_SECONDS = 30L;
    private static final int DEFAULT_STATUS = 401;
    private static final String DEFAULT_MESSAGE = "Unauthorized";

    private static final double DOUBLE_LONG_MIN = -9223372036854775808.0d;
    private static final double DOUBLE_LONG_MAX_EXCLUSIVE = 9223372036854775808.0d;

    private static final ObjectMapper MAPPER = new ObjectMapper();
    private static final JsonFactory JSON_FACTORY = MAPPER.getFactory();
    private static final ObjectReader CLAIMS_MAP_READER =
            MAPPER.readerFor(new TypeReference<Map<String, Object>>() {
            });
    private static final LongSupplier SYSTEM_EPOCH_SECONDS = () -> System.currentTimeMillis() / 1000L;

    private static final PluginMetadata METADATA = PluginMetadata.of(
            NAME,
            DEFAULT_PRIORITY,
            "零依赖校验 HS256/HS384/HS512 JWT 签名与标准声明并透传用户主体",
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
        return create(config, SYSTEM_EPOCH_SECONDS);
    }

    /** 供单元测试注入可控时钟（秒级），以便确定性验证缓存命中与过期剔除行为。 */
    RoutePlugin create(Map<String, Object> config, LongSupplier epochSecondsClock) {
        String secret = PluginConfigReader.requiredString(config, "secret");
        JwtAlgorithm algorithm = JwtAlgorithm.parse(
                PluginConfigReader.string(config, "algorithm", DEFAULT_ALGORITHM));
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

        SecretKeySpec secretKey = new SecretKeySpec(secret.getBytes(StandardCharsets.UTF_8), algorithm.jcaName);
        LongSupplier clock = epochSecondsClock == null ? SYSTEM_EPOCH_SECONDS : epochSecondsClock;
        return new JwtAuthPlugin(
                algorithm,
                secretKey,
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

    private enum JwtAlgorithm {
        HS256("HS256", "HmacSHA256"),
        HS384("HS384", "HmacSHA384"),
        HS512("HS512", "HmacSHA512");

        private final String jwtName;
        private final String jcaName;

        JwtAlgorithm(String jwtName, String jcaName) {
            this.jwtName = jwtName;
            this.jcaName = jcaName;
        }

        static JwtAlgorithm parse(String raw) {
            String normalized = Checks.isNotBlank(raw, () -> new IllegalArgumentException("配置项 'algorithm' 不能为空"))
                    .toUpperCase(Locale.ROOT);
            return switch (normalized) {
                case "HS256" -> HS256;
                case "HS384" -> HS384;
                case "HS512" -> HS512;
                default -> throw new IllegalArgumentException(
                        "不支持的 JWT 签名算法: " + raw + "，仅允许 HS256/HS384/HS512");
            };
        }
    }

    /** 完整验签通过后的不可变令牌快照，热路径命中时仅需重验时间边界。 */
    private record VerifiedToken(
            Map<String, Object> claims,
            String subject,
            boolean hasExp,
            long expEpochSec,
            boolean hasNbf,
            long nbfEpochSec) {

        boolean isTimeValid(long nowSeconds, long clockSkewSeconds) {
            if (hasExp && nowSeconds >= saturatedAdd(expEpochSec, clockSkewSeconds)) {
                return false;
            }
            if (hasNbf && saturatedAdd(nowSeconds, clockSkewSeconds) < nbfEpochSec) {
                return false;
            }
            return true;
        }
    }

    static final class JwtAuthPlugin implements RoutePlugin {

        private static final Base64.Decoder URL_DECODER = Base64.getUrlDecoder();
        private static final ThreadLocal<byte[]> SCRATCH_BUFFER =
                ThreadLocal.withInitial(() -> new byte[SCRATCH_INITIAL_CAPACITY]);

        private final JwtAlgorithm algorithm;
        private final ThreadLocal<Mac> macHolder;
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
                JwtAlgorithm algorithm,
                SecretKeySpec secretKey,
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
            this.algorithm = algorithm;
            this.macHolder = ThreadLocal.withInitial(() -> initMac(algorithm.jcaName, secretKey));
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
            } else {
                String token = extractToken(rawHeader);
                if (token == null) {
                    return reject(context);
                }
                verified = verifyAndParse(token, nowSeconds);
                if (verified == null) {
                    return reject(context);
                }
                if (rawHeader.length() <= MAX_CACHED_HEADER_LENGTH) {
                    cacheVerifiedToken(rawHeader, verified);
                }
            }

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

        private VerifiedToken verifyAndParse(String token, long nowSeconds) {
            int dot1 = token.indexOf('.');
            if (dot1 <= 0) {
                return null;
            }
            int dot2 = token.indexOf('.', dot1 + 1);
            if (dot2 <= dot1 + 1 || dot2 >= token.length() - 1) {
                return null;
            }
            if (token.indexOf('.', dot2 + 1) >= 0) {
                return null;
            }
            byte[] providedSig = decodeBase64Url(token.substring(dot2 + 1));
            if (providedSig == null || providedSig.length == 0) {
                return null;
            }
            byte[] expectedSig = computeSignature(token, dot2);
            if (expectedSig == null || !MessageDigest.isEqual(expectedSig, providedSig)) {
                return null;
            }
            byte[] headerBytes = decodeBase64Url(token.substring(0, dot1));
            if (headerBytes == null || !verifyHeaderAlgorithm(headerBytes)) {
                return null;
            }
            byte[] payloadBytes = decodeBase64Url(token.substring(dot1 + 1, dot2));
            Map<String, Object> claims = decodeClaimsObject(payloadBytes);
            if (claims == null) {
                return null;
            }
            return validateAndBuildVerifiedToken(claims, nowSeconds);
        }

        private byte[] computeSignature(String token, int signingInputLength) {
            byte[] scratch = acquireScratch(signingInputLength);
            for (int i = 0; i < signingInputLength; i++) {
                char ch = token.charAt(i);
                if (ch >= 0x80) {
                    // 合法 Base64URL Header/Payload 仅含 ASCII 字符；含非 ASCII 字符直接拒绝。
                    return null;
                }
                scratch[i] = (byte) ch;
            }
            Mac mac = macHolder.get();
            try {
                mac.update(scratch, 0, signingInputLength);
                return mac.doFinal();
            } catch (RuntimeException ex) {
                mac.reset();
                throw ex;
            }
        }

        private boolean verifyHeaderAlgorithm(byte[] decoded) {
            int start = skipAsciiWhitespace(decoded);
            if (start < 0 || decoded[start] != '{') {
                return false;
            }
            try (JsonParser parser = JSON_FACTORY.createParser(decoded, start, decoded.length - start)) {
                if (parser.nextToken() != JsonToken.START_OBJECT) {
                    return false;
                }
                boolean algMatched = false;
                while (parser.nextToken() == JsonToken.FIELD_NAME) {
                    String fieldName = parser.currentName();
                    JsonToken valueToken = parser.nextToken();
                    if ("alg".equals(fieldName)) {
                        if (valueToken == JsonToken.VALUE_STRING) {
                            algMatched = algorithm.jwtName.equals(parser.getText());
                        } else {
                            algMatched = false;
                            parser.skipChildren();
                        }
                    } else {
                        parser.skipChildren();
                    }
                }
                return parser.currentToken() == JsonToken.END_OBJECT
                        && parser.nextToken() == null
                        && algMatched;
            } catch (IOException ex) {
                return false;
            }
        }

        private VerifiedToken validateAndBuildVerifiedToken(Map<String, Object> claims, long nowSeconds) {
            boolean hasExp = false;
            long expEpochSec = 0L;
            Object expRaw = claims.get("exp");
            if (expRaw != null) {
                Long exp = toEpochSeconds(expRaw);
                if (exp == null || nowSeconds >= saturatedAdd(exp, clockSkewSeconds)) {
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
                Long nbf = toEpochSeconds(nbfRaw);
                if (nbf == null || saturatedAdd(nowSeconds, clockSkewSeconds) < nbf) {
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
            if (audience != null && !matchesAudience(claims.get("aud"), audience)) {
                return null;
            }

            String subject = extractSubject(claims);
            if (subjectHeader != null && subject != null && BuiltinPluginSupport.containsLineBreakOrNull(subject)) {
                return null;
            }
            return new VerifiedToken(
                    Collections.unmodifiableMap(claims),
                    subject,
                    hasExp,
                    expEpochSec,
                    hasNbf,
                    nbfEpochSec);
        }

        private static Mac initMac(String jcaName, SecretKeySpec secretKey) {
            try {
                Mac mac = Mac.getInstance(jcaName);
                mac.init(secretKey);
                return mac;
            } catch (GeneralSecurityException ex) {
                throw new IllegalStateException("JWT HMAC 验签初始化失败: " + jcaName, ex);
            }
        }

        private static byte[] acquireScratch(int minLength) {
            byte[] buf = SCRATCH_BUFFER.get();
            if (buf.length >= minLength) {
                return buf;
            }
            byte[] grown = new byte[Math.max(minLength, buf.length << 1)];
            if (grown.length <= SCRATCH_MAX_RETAINED_CAPACITY) {
                SCRATCH_BUFFER.set(grown);
            }
            return grown;
        }

        private static boolean matchesAudience(Object audRaw, String expected) {
            if (audRaw instanceof String single) {
                return expected.equals(single);
            }
            if (audRaw instanceof Collection<?> list) {
                for (Object item : list) {
                    if (item instanceof String candidate && expected.equals(candidate)) {
                        return true;
                    }
                }
            }
            return false;
        }

        private static String extractSubject(Map<String, Object> claims) {
            Object subRaw = claims.get("sub");
            if (subRaw instanceof String sub && !sub.isBlank()) {
                return sub;
            }
            return null;
        }

        private static byte[] decodeBase64Url(String part) {
            try {
                return URL_DECODER.decode(part);
            } catch (IllegalArgumentException ex) {
                return null;
            }
        }

        private static Map<String, Object> decodeClaimsObject(byte[] decoded) {
            if (decoded == null || decoded.length == 0) {
                return null;
            }
            int start = skipAsciiWhitespace(decoded);
            if (start < 0 || decoded[start] != '{') {
                return null;
            }
            try {
                Map<String, Object> parsed = CLAIMS_MAP_READER.readValue(decoded, start, decoded.length - start);
                return parsed == null ? Map.of() : parsed;
            } catch (IOException ex) {
                return null;
            }
        }

        private static int skipAsciiWhitespace(byte[] bytes) {
            for (int i = 0; i < bytes.length; i++) {
                byte b = bytes[i];
                if (b != ' ' && b != '\t' && b != '\r' && b != '\n') {
                    return i;
                }
            }
            return -1;
        }

        private static Long toEpochSeconds(Object raw) {
            if (raw instanceof Long || raw instanceof Integer || raw instanceof Short || raw instanceof Byte) {
                return ((Number) raw).longValue();
            }
            if (raw instanceof BigInteger value) {
                try {
                    return value.longValueExact();
                } catch (ArithmeticException ex) {
                    return null;
                }
            }
            if (raw instanceof Number number) {
                double value = number.doubleValue();
                if (!Double.isFinite(value) || value < DOUBLE_LONG_MIN || value >= DOUBLE_LONG_MAX_EXCLUSIVE) {
                    return null;
                }
                return (long) Math.floor(value);
            }
            return null;
        }
    }

    private static long saturatedAdd(long a, long b) {
        long sum = a + b;
        if (((a ^ sum) & (b ^ sum)) < 0L) {
            return a >= 0L ? Long.MAX_VALUE : Long.MIN_VALUE;
        }
        return sum;
    }
}
