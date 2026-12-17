package com.rover.gateway.core.plugin.jwt;

import com.fasterxml.jackson.core.JsonFactory;
import com.fasterxml.jackson.core.JsonParser;
import com.fasterxml.jackson.core.JsonToken;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.ObjectReader;
import java.io.IOException;
import java.math.BigInteger;
import java.util.Base64;
import java.util.Collection;
import java.util.Map;

/**
 * JWT 紧凑格式（JWS Compact Serialization）解析与声明提取工具：
 * 负责流式解析 Header（零 Map 分配校验 {@code alg}/{@code kid} 并防重复字段）、Payload 解码与时间声明饱和运算。
 */
public final class JwtTokenCodec {

    private static final double DOUBLE_LONG_MIN = -9223372036854775808.0d;
    private static final double DOUBLE_LONG_MAX_EXCLUSIVE = 9223372036854775808.0d;

    private static final ObjectMapper MAPPER = new ObjectMapper();
    private static final JsonFactory JSON_FACTORY = MAPPER.getFactory();
    private static final ObjectReader CLAIMS_MAP_READER =
            MAPPER.readerFor(new TypeReference<Map<String, Object>>() {
            });
    private static final Base64.Decoder URL_DECODER = Base64.getUrlDecoder();

    private JwtTokenCodec() {
    }

    /** 拆分紧凑格式 JWT 为三段位置索引与解码后的 Header/签名；格式非法或算法不在白名单时返回 {@code null}。 */
    public static ParsedJwt parseStructureAndHeader(String token, JwtSignatureVerifier verifier) {
        if (token == null || token.isEmpty()) {
            return null;
        }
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

        byte[] headerBytes = decodeBase64Url(token.substring(0, dot1));
        JwtHeader header = parseAndValidateHeader(headerBytes, verifier);
        if (header == null) {
            return null;
        }
        byte[] providedSig = decodeBase64Url(token.substring(dot2 + 1));
        if (providedSig == null || providedSig.length == 0) {
            return null;
        }
        return new ParsedJwt(dot1, dot2, header.algorithm(), header.kid(), providedSig);
    }

    /** 解码 JWT Payload 为不可信原始声明 Map；非法 Base64URL 或非 JSON 对象返回 {@code null}。 */
    public static Map<String, Object> decodeClaims(String token, int dot1, int dot2) {
        byte[] decoded = decodeBase64Url(token.substring(dot1 + 1, dot2));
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

    /** 将 JWT {@code exp}/{@code nbf} 数值声明转换为秒级时间戳，溢出或非数值返回 {@code null}。 */
    public static Long toEpochSeconds(Object raw) {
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

    /** 校验 {@code aud} 声明是否匹配预期受众（支持单字符串或字符串数组）。 */
    public static boolean matchesAudience(Object audRaw, String expected) {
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

    /** 提取非空白 {@code sub} 声明，缺失或空白返回 {@code null}。 */
    public static String extractSubject(Map<String, Object> claims) {
        Object subRaw = claims.get("sub");
        if (subRaw instanceof String sub && !sub.isBlank()) {
            return sub;
        }
        return null;
    }

    /** 饱和加法，防止时钟偏移叠加超大 {@code exp}/{@code nbf} 时发生 {@code long} 溢出回绕。 */
    public static long saturatedAdd(long a, long b) {
        long sum = a + b;
        if (((a ^ sum) & (b ^ sum)) < 0L) {
            return a >= 0L ? Long.MAX_VALUE : Long.MIN_VALUE;
        }
        return sum;
    }

    private static JwtHeader parseAndValidateHeader(byte[] decoded, JwtSignatureVerifier verifier) {
        if (decoded == null || decoded.length == 0) {
            return null;
        }
        int start = skipAsciiWhitespace(decoded);
        if (start < 0 || decoded[start] != '{') {
            return null;
        }
        try (JsonParser parser = JSON_FACTORY.createParser(decoded, start, decoded.length - start)) {
            if (parser.nextToken() != JsonToken.START_OBJECT) {
                return null;
            }
            boolean seenAlg = false;
            boolean seenKid = false;
            JwtAlgorithm algorithm = null;
            String kid = null;
            while (parser.nextToken() == JsonToken.FIELD_NAME) {
                String fieldName = parser.currentName();
                JsonToken valueToken = parser.nextToken();
                if ("alg".equals(fieldName)) {
                    if (seenAlg || valueToken != JsonToken.VALUE_STRING) {
                        return null;
                    }
                    seenAlg = true;
                    algorithm = JwtAlgorithm.fromExactJwtName(parser.getText());
                    if (!verifier.isAlgorithmAllowed(algorithm)) {
                        return null;
                    }
                } else if ("kid".equals(fieldName)) {
                    if (seenKid) {
                        return null;
                    }
                    seenKid = true;
                    if (valueToken == JsonToken.VALUE_STRING) {
                        String rawKid = parser.getText();
                        if (!rawKid.isBlank()) {
                            kid = rawKid;
                        }
                    } else if (valueToken != JsonToken.VALUE_NULL) {
                        return null;
                    }
                } else {
                    // 显式跳过 jku/x5u/jwk 等不可信头字段，杜绝 SSRF 与自签名密钥注入。
                    parser.skipChildren();
                }
            }
            if (parser.currentToken() != JsonToken.END_OBJECT || parser.nextToken() != null || !seenAlg) {
                return null;
            }
            return new JwtHeader(algorithm, kid);
        } catch (IOException ex) {
            return null;
        }
    }

    private static byte[] decodeBase64Url(String part) {
        if (!hasCanonicalBase64UrlTrailingBits(part)) {
            return null;
        }
        try {
            return URL_DECODER.decode(part);
        } catch (IllegalArgumentException ex) {
            return null;
        }
    }

    /** 校验 RFC 4648 §3.5 规范 Base64URL 尾随填充位全零，防止签名延展与多等价串污染缓存。 */
    private static boolean hasCanonicalBase64UrlTrailingBits(String part) {
        if (part == null || part.isEmpty()) {
            return false;
        }
        int len = part.length();
        int rem = len & 3;
        if (rem == 0) {
            return true;
        }
        if (rem == 1) {
            return false;
        }
        int lastVal = base64UrlCharValue(part.charAt(len - 1));
        if (lastVal < 0) {
            return false;
        }
        int unusedMask = rem == 2 ? 0x0F : 0x03;
        return (lastVal & unusedMask) == 0;
    }

    private static int base64UrlCharValue(char ch) {
        if (ch >= 'A' && ch <= 'Z') {
            return ch - 'A';
        }
        if (ch >= 'a' && ch <= 'z') {
            return ch - 'a' + 26;
        }
        if (ch >= '0' && ch <= '9') {
            return ch - '0' + 52;
        }
        if (ch == '-') {
            return 62;
        }
        if (ch == '_') {
            return 63;
        }
        return -1;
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

    private record JwtHeader(JwtAlgorithm algorithm, String kid) {
    }

    /** 已完成三段切分与 Header 算法白名单初筛的待验签 JWT 视图。 */
    public record ParsedJwt(
            int dot1,
            int dot2,
            JwtAlgorithm algorithm,
            String kid,
            byte[] providedSignature) {
    }
}
