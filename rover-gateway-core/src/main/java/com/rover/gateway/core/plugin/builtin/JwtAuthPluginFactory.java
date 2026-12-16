package com.rover.gateway.core.plugin.builtin;

import com.rover.common.json.JsonCodec;
import com.rover.common.spi.filter.FilterChain;
import com.rover.common.spi.filter.RequestContext;
import com.rover.common.spi.plugin.PluginConfigReader;
import com.rover.common.spi.plugin.PluginMetadata;
import com.rover.common.spi.plugin.RoutePlugin;
import com.rover.common.spi.plugin.RoutePluginConstants;
import com.rover.common.spi.plugin.RoutePluginFactory;
import com.rover.common.util.Checks;
import java.math.BigInteger;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.Base64;
import java.util.Collection;
import java.util.Collections;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;

/**
 * 内置 JWT 鉴权插件（{@code jwt-auth}）：基于 JDK 原生 {@link Mac} 零依赖校验 HS256/HS384/HS512 签名、
 * 算法白名单（严格拒绝 {@code alg:none}）、{@code exp}/{@code nbf}/{@code iss}/{@code aud} 声明。
 */
public final class JwtAuthPluginFactory implements RoutePluginFactory {

    public static final String NAME = "jwt-auth";
    public static final int DEFAULT_PRIORITY = 210;
    public static final String ATTR_CLAIMS = "rover.plugin.jwt.claims";
    public static final String ATTR_SUBJECT = "rover.plugin.jwt.subject";

    private static final String DEFAULT_ALGORITHM = "HS256";
    private static final String DEFAULT_HEADER = "Authorization";
    private static final String DEFAULT_PREFIX = "Bearer ";
    private static final long DEFAULT_CLOCK_SKEW_SECONDS = 30L;
    private static final int DEFAULT_STATUS = 401;
    private static final String DEFAULT_MESSAGE = "Unauthorized";

    private static final double DOUBLE_LONG_MIN = -9223372036854775808.0d;
    private static final double DOUBLE_LONG_MAX_EXCLUSIVE = 9223372036854775808.0d;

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
                message);
    }

    private enum JwtAlgorithm {
        HS256("HS256", "HmacSHA256"),
        HS384("HS384", "HmacSHA384"),
        HS512("HS512", "HmacSHA512");

        private final String jwtName;
        private final String jcaName;
        private final ThreadLocal<Mac> macHolder;

        JwtAlgorithm(String jwtName, String jcaName) {
            this.jwtName = jwtName;
            this.jcaName = jcaName;
            this.macHolder = ThreadLocal.withInitial(() -> newMac(jcaName));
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

        byte[] sign(SecretKeySpec key, byte[] signingInput) {
            try {
                Mac mac = macHolder.get();
                mac.init(key);
                return mac.doFinal(signingInput);
            } catch (GeneralSecurityException ex) {
                throw new IllegalStateException("JWT HMAC 验签初始化失败: " + jcaName, ex);
            }
        }

        private static Mac newMac(String jcaName) {
            try {
                return Mac.getInstance(jcaName);
            } catch (NoSuchAlgorithmException ex) {
                throw new IllegalStateException("当前 JVM 不支持 HMAC 算法: " + jcaName, ex);
            }
        }
    }

    private static final class JwtAuthPlugin implements RoutePlugin {

        private static final Base64.Decoder URL_DECODER = Base64.getUrlDecoder();

        private final JwtAlgorithm algorithm;
        private final SecretKeySpec secretKey;
        private final String header;
        private final String prefix;
        private final String issuer;
        private final String audience;
        private final long clockSkewSeconds;
        private final boolean requireExp;
        private final String subjectHeader;
        private final boolean hideCredentials;
        private final int status;
        private final String message;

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
                String message) {
            this.algorithm = algorithm;
            this.secretKey = secretKey;
            this.header = header;
            this.prefix = prefix;
            this.issuer = issuer;
            this.audience = audience;
            this.clockSkewSeconds = clockSkewSeconds;
            this.requireExp = requireExp;
            this.subjectHeader = subjectHeader;
            this.hideCredentials = hideCredentials;
            this.status = status;
            this.message = message;
        }

        @Override
        public CompletableFuture<Void> execute(RequestContext context, FilterChain chain) {
            String token = extractToken(context.requestHeader(header));
            if (token == null) {
                return reject(context);
            }
            Map<String, Object> claims = verifyAndParseClaims(token);
            if (claims == null) {
                return reject(context);
            }
            String subject = extractSubject(claims);
            if (subjectHeader != null && subject != null && BuiltinPluginSupport.containsLineBreakOrNull(subject)) {
                return reject(context);
            }
            if (hideCredentials) {
                context.removeRequestHeader(header);
            }
            context.setAttribute(ATTR_CLAIMS, Collections.unmodifiableMap(claims));
            if (subject != null) {
                context.setAttribute(ATTR_SUBJECT, subject);
                if (subjectHeader != null) {
                    context.setRequestHeader(subjectHeader, subject);
                }
            }
            return chain.doFilter(context);
        }

        private CompletableFuture<Void> reject(RequestContext context) {
            context.reject(status, message);
            return CompletableFuture.completedFuture(null);
        }

        private String extractToken(String rawHeader) {
            if (rawHeader == null || rawHeader.isEmpty()) {
                return null;
            }
            String token = rawHeader;
            if (!prefix.isEmpty()) {
                if (!rawHeader.startsWith(prefix)) {
                    return null;
                }
                token = rawHeader.substring(prefix.length());
            }
            return token.isEmpty() ? null : token;
        }

        private Map<String, Object> verifyAndParseClaims(String token) {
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
            byte[] signingInput = token.substring(0, dot2).getBytes(StandardCharsets.US_ASCII);
            byte[] expectedSig = algorithm.sign(secretKey, signingInput);
            if (!MessageDigest.isEqual(expectedSig, providedSig)) {
                return null;
            }
            Map<String, Object> headerMap = decodeJsonObject(token.substring(0, dot1));
            if (headerMap == null) {
                return null;
            }
            Object tokenAlg = headerMap.get("alg");
            if (!(tokenAlg instanceof String algStr) || !algorithm.jwtName.equals(algStr)) {
                return null;
            }
            Map<String, Object> claims = decodeJsonObject(token.substring(dot1 + 1, dot2));
            if (claims == null || !validateClaims(claims)) {
                return null;
            }
            return claims;
        }

        private boolean validateClaims(Map<String, Object> claims) {
            long nowSeconds = System.currentTimeMillis() / 1000L;
            Object expRaw = claims.get("exp");
            if (expRaw != null) {
                Long exp = toEpochSeconds(expRaw);
                if (exp == null || nowSeconds >= exp + clockSkewSeconds) {
                    return false;
                }
            } else if (requireExp) {
                return false;
            }
            Object nbfRaw = claims.get("nbf");
            if (nbfRaw != null) {
                Long nbf = toEpochSeconds(nbfRaw);
                if (nbf == null || nowSeconds + clockSkewSeconds < nbf) {
                    return false;
                }
            }
            if (issuer != null) {
                Object issRaw = claims.get("iss");
                if (!(issRaw instanceof String iss) || !issuer.equals(iss)) {
                    return false;
                }
            }
            if (audience != null && !matchesAudience(claims.get("aud"), audience)) {
                return false;
            }
            return true;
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

        private static Map<String, Object> decodeJsonObject(String base64UrlPart) {
            byte[] decoded = decodeBase64Url(base64UrlPart);
            if (decoded == null || decoded.length == 0) {
                return null;
            }
            String json = new String(decoded, StandardCharsets.UTF_8).stripLeading();
            if (json.isEmpty() || json.charAt(0) != '{') {
                return null;
            }
            try {
                return JsonCodec.parseObjectMap(json);
            } catch (IllegalArgumentException ex) {
                return null;
            }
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
}
