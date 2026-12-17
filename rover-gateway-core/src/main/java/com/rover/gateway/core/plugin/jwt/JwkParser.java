package com.rover.gateway.core.plugin.jwt;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.ObjectReader;
import com.rover.common.util.Checks;
import java.io.IOException;
import java.math.BigInteger;
import java.net.URI;
import java.security.GeneralSecurityException;
import java.security.KeyFactory;
import java.security.PublicKey;
import java.security.interfaces.ECPublicKey;
import java.security.interfaces.RSAPublicKey;
import java.security.spec.ECFieldFp;
import java.security.spec.ECParameterSpec;
import java.security.spec.ECPoint;
import java.security.spec.ECPublicKeySpec;
import java.security.spec.EllipticCurve;
import java.security.spec.InvalidKeySpecException;
import java.security.spec.RSAPublicKeySpec;
import java.security.spec.X509EncodedKeySpec;
import java.util.ArrayList;
import java.util.Base64;
import java.util.Collection;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * 纯 JDK 公钥与 JWK/JWKS/OIDC 发现文档解析器：
 * 支持 X.509 PEM 公钥（RSA/EC）、RFC 7517 JWKS（{@code kty=RSA/EC}）以及 OIDC {@code jwks_uri} 提取。
 */
public final class JwkParser {

    private static final String PEM_PUBLIC_BEGIN = "-----BEGIN PUBLIC KEY-----";
    private static final String PEM_PUBLIC_END = "-----END PUBLIC KEY-----";
    private static final int MIN_RSA_MODULUS_BITS = 1024;
    private static final int EC_CUBE_EXPONENT = 3;

    private static final ObjectMapper MAPPER = new ObjectMapper();
    private static final ObjectReader MAP_READER = MAPPER.readerFor(new TypeReference<Map<String, Object>>() {
    });
    private static final Base64.Decoder STD_DECODER = Base64.getDecoder();
    private static final Base64.Decoder URL_DECODER = Base64.getUrlDecoder();

    private JwkParser() {
    }

    /** 解析 X.509 SubjectPublicKeyInfo PEM 公钥（支持 RSA 与 NIST P-256/P-384/P-521 EC 公钥）。 */
    public static JwkKey parsePublicKeyPem(String pem) {
        String trimmed = Checks.isNotBlank(pem, () -> new IllegalArgumentException("配置项 'publicKey' 不能为空"));
        int beginIdx = trimmed.indexOf(PEM_PUBLIC_BEGIN);
        int endIdx = trimmed.indexOf(PEM_PUBLIC_END);
        if (beginIdx < 0 || endIdx < 0 || endIdx <= beginIdx) {
            throw new IllegalArgumentException(
                    "配置项 'publicKey' 必须为标准 X.509 PEM 公钥（-----BEGIN PUBLIC KEY-----）");
        }
        String body = stripWhitespace(trimmed.substring(beginIdx + PEM_PUBLIC_BEGIN.length(), endIdx));
        Checks.isTrue(!body.isEmpty(), () -> new IllegalArgumentException("配置项 'publicKey' PEM 内容为空"));

        byte[] derBytes;
        try {
            derBytes = STD_DECODER.decode(body);
        } catch (IllegalArgumentException ex) {
            throw new IllegalArgumentException("配置项 'publicKey' PEM Base64 解码失败", ex);
        }

        X509EncodedKeySpec keySpec = new X509EncodedKeySpec(derBytes);
        PublicKey rsaCandidate = tryGeneratePublicKey("RSA", keySpec);
        if (rsaCandidate instanceof RSAPublicKey rsaKey) {
            validateRsaPublicKey(rsaKey);
            return new JwkKey(null, JwtAlgorithm.KeyFamily.RSA, null, null, rsaKey);
        }

        PublicKey ecCandidate = tryGeneratePublicKey("EC", keySpec);
        if (ecCandidate instanceof ECPublicKey ecKey) {
            JwtAlgorithm.EcCurve curve = JwtAlgorithm.EcCurve.fromParameterSpec(ecKey.getParams());
            if (curve == null) {
                throw new IllegalArgumentException("配置项 'publicKey' 使用了不受支持的 EC 曲线，仅支持 P-256/P-384/P-521");
            }
            validateEcPointOnCurve(ecKey.getW(), curve.parameterSpec());
            return new JwkKey(null, JwtAlgorithm.KeyFamily.EC, null, curve, ecKey);
        }

        throw new IllegalArgumentException("无法解析配置项 'publicKey'，仅支持 RSA 或 EC（P-256/P-384/P-521）X.509 公钥");
    }

    /** 解析 JWKS JSON 字符串（{@code {"keys": [...]}}）为不可变密钥列表。 */
    public static List<JwkKey> parseJwksJson(String json) {
        String text = Checks.isNotBlank(json, () -> new IllegalArgumentException("JWKS JSON 内容不能为空"));
        Map<String, Object> root;
        try {
            root = MAP_READER.readValue(text);
        } catch (IOException ex) {
            throw new IllegalArgumentException("JWKS JSON 解析失败: " + ex.getMessage(), ex);
        }
        return parseJwksMap(root);
    }

    /** 解析已反序列化的 JWKS Map 对象（{@code {"keys": [...]}}）为不可变密钥列表。 */
    public static List<JwkKey> parseJwksMap(Map<?, ?> root) {
        Checks.isNotNull(root, () -> new IllegalArgumentException("JWKS 对象不能为空"));
        Object keysObj = root.get("keys");
        if (!(keysObj instanceof Collection<?> rawKeys)) {
            throw new IllegalArgumentException("JWKS 缺少合法的 'keys' 数组字段");
        }
        List<JwkKey> parsed = new ArrayList<>(rawKeys.size());
        for (Object item : rawKeys) {
            if (!(item instanceof Map<?, ?> jwkMap)) {
                continue;
            }
            JwkKey key = parseSingleJwkOrNull(jwkMap);
            if (key != null) {
                parsed.add(key);
            }
        }
        return List.copyOf(parsed);
    }

    /** 从 OIDC Discovery 响应 JSON 中解析并校验 {@code jwks_uri}。 */
    public static URI parseOidcJwksUri(String discoveryJson) {
        String text = Checks.isNotBlank(discoveryJson, () -> new IllegalArgumentException("OIDC 发现文档内容不能为空"));
        Map<String, Object> root;
        try {
            root = MAP_READER.readValue(text);
        } catch (IOException ex) {
            throw new IllegalArgumentException("OIDC 发现文档 JSON 解析失败: " + ex.getMessage(), ex);
        }
        Object rawUri = root == null ? null : root.get("jwks_uri");
        if (!(rawUri instanceof String uriText) || uriText.isBlank()) {
            throw new IllegalArgumentException("OIDC 发现文档缺少有效的 'jwks_uri' 字段");
        }
        return validateHttpUri(uriText.strip(), "jwks_uri");
    }

    /** 校验远程端点 URI 必须为带合法主机名的 HTTP/HTTPS 地址。 */
    public static URI validateHttpUri(String rawUri, String fieldName) {
        String trimmed = Checks.isNotBlank(rawUri, () -> new IllegalArgumentException("配置项 '" + fieldName + "' 不能为空"));
        URI uri;
        try {
            uri = URI.create(trimmed);
        } catch (IllegalArgumentException ex) {
            throw new IllegalArgumentException("配置项 '" + fieldName + "' 不是合法 URI: " + trimmed, ex);
        }
        String scheme = uri.getScheme() == null ? "" : uri.getScheme().toLowerCase(Locale.ROOT);
        if (!"http".equals(scheme) && !"https".equals(scheme)) {
            throw new IllegalArgumentException("配置项 '" + fieldName + "' 仅支持 http/https 协议: " + trimmed);
        }
        if (uri.getHost() == null || uri.getHost().isBlank()) {
            throw new IllegalArgumentException("配置项 '" + fieldName + "' 缺少主机名: " + trimmed);
        }
        return uri;
    }

    /** 根据 {@code oidcIssuer} 构造标准 {@code /.well-known/openid-configuration} 发现端点 URI。 */
    public static URI buildOidcDiscoveryUri(String oidcIssuer) {
        URI base = validateHttpUri(oidcIssuer, "oidcIssuer");
        String text = base.toString();
        if (text.endsWith("/.well-known/openid-configuration")) {
            return base;
        }
        while (text.endsWith("/")) {
            text = text.substring(0, text.length() - 1);
        }
        return validateHttpUri(text + "/.well-known/openid-configuration", "oidcIssuer");
    }

    private static JwkKey parseSingleJwkOrNull(Map<?, ?> jwk) {
        // 忽略非验签用途密钥（如 enc 加密公钥）
        Object useRaw = jwk.get("use");
        if (useRaw != null) {
            if (!(useRaw instanceof String use) || !"sig".equals(use)) {
                return null;
            }
        }
        Object opsRaw = jwk.get("key_ops");
        if (opsRaw != null) {
            if (!(opsRaw instanceof Collection<?> ops) || !ops.contains("verify")) {
                return null;
            }
        }

        String kid = null;
        Object kidRaw = jwk.get("kid");
        if (kidRaw != null) {
            if (!(kidRaw instanceof String kidStr)) {
                return null;
            }
            if (!kidStr.isBlank()) {
                kid = kidStr;
            }
        }

        JwtAlgorithm pinnedAlg = null;
        Object algRaw = jwk.get("alg");
        if (algRaw != null) {
            if (!(algRaw instanceof String algStr)) {
                return null;
            }
            pinnedAlg = JwtAlgorithm.fromExactJwtName(algStr);
            // JWKS 仅允许非对称验签算法，拒绝 none 与任何 HMAC 对称算法。
            if (pinnedAlg == null || !pinnedAlg.isAsymmetric()) {
                return null;
            }
        }

        Object ktyRaw = jwk.get("kty");
        if (!(ktyRaw instanceof String kty)) {
            return null;
        }
        return switch (kty) {
            case "RSA" -> parseRsaJwk(jwk, kid, pinnedAlg);
            case "EC" -> parseEcJwk(jwk, kid, pinnedAlg);
            default -> null;
        };
    }

    private static JwkKey parseRsaJwk(Map<?, ?> jwk, String kid, JwtAlgorithm pinnedAlg) {
        if (pinnedAlg != null && pinnedAlg.family() != JwtAlgorithm.KeyFamily.RSA) {
            return null;
        }
        byte[] nBytes = decodeBase64UrlField(jwk, "n");
        byte[] eBytes = decodeBase64UrlField(jwk, "e");
        if (nBytes == null || eBytes == null) {
            return null;
        }
        BigInteger modulus = new BigInteger(1, nBytes);
        BigInteger exponent = new BigInteger(1, eBytes);
        if (modulus.bitLength() < MIN_RSA_MODULUS_BITS || exponent.compareTo(BigInteger.ONE) <= 0) {
            return null;
        }
        try {
            KeyFactory factory = KeyFactory.getInstance("RSA");
            PublicKey key = factory.generatePublic(new RSAPublicKeySpec(modulus, exponent));
            return new JwkKey(kid, JwtAlgorithm.KeyFamily.RSA, pinnedAlg, null, key);
        } catch (GeneralSecurityException ex) {
            return null;
        }
    }

    private static JwkKey parseEcJwk(Map<?, ?> jwk, String kid, JwtAlgorithm pinnedAlg) {
        Object crvRaw = jwk.get("crv");
        if (!(crvRaw instanceof String crvName)) {
            return null;
        }
        JwtAlgorithm.EcCurve curve = JwtAlgorithm.EcCurve.fromJwkName(crvName);
        if (curve == null) {
            return null;
        }
        if (pinnedAlg != null && pinnedAlg != curve.expectedAlgorithm()) {
            return null;
        }
        byte[] xBytes = decodeBase64UrlField(jwk, "x");
        byte[] yBytes = decodeBase64UrlField(jwk, "y");
        if (xBytes == null || yBytes == null) {
            return null;
        }
        if (xBytes.length > curve.coordinateSizeBytes() || yBytes.length > curve.coordinateSizeBytes()) {
            return null;
        }
        BigInteger x = new BigInteger(1, xBytes);
        BigInteger y = new BigInteger(1, yBytes);
        ECPoint point = new ECPoint(x, y);
        if (!isEcPointOnCurve(point, curve.parameterSpec())) {
            return null;
        }
        try {
            KeyFactory factory = KeyFactory.getInstance("EC");
            PublicKey key = factory.generatePublic(new ECPublicKeySpec(point, curve.parameterSpec()));
            return new JwkKey(kid, JwtAlgorithm.KeyFamily.EC, pinnedAlg, curve, key);
        } catch (GeneralSecurityException ex) {
            return null;
        }
    }

    private static byte[] decodeBase64UrlField(Map<?, ?> jwk, String field) {
        Object raw = jwk.get(field);
        if (!(raw instanceof String text) || text.isBlank()) {
            return null;
        }
        try {
            byte[] decoded = URL_DECODER.decode(text.strip());
            return decoded.length == 0 ? null : decoded;
        } catch (IllegalArgumentException ex) {
            return null;
        }
    }

    private static PublicKey tryGeneratePublicKey(String algorithm, X509EncodedKeySpec keySpec) {
        try {
            return KeyFactory.getInstance(algorithm).generatePublic(keySpec);
        } catch (InvalidKeySpecException ex) {
            return null;
        } catch (GeneralSecurityException ex) {
            throw new IllegalStateException("初始化公钥工厂失败: " + algorithm, ex);
        }
    }

    private static void validateRsaPublicKey(RSAPublicKey rsaKey) {
        Checks.isTrue(
                rsaKey.getModulus().bitLength() >= MIN_RSA_MODULUS_BITS,
                () -> new IllegalArgumentException(
                        "RSA 公钥长度过短（至少 " + MIN_RSA_MODULUS_BITS + " bit）"));
        Checks.isTrue(
                rsaKey.getPublicExponent().compareTo(BigInteger.ONE) > 0,
                () -> new IllegalArgumentException("RSA 公钥指数非法"));
    }

    private static void validateEcPointOnCurve(ECPoint point, ECParameterSpec spec) {
        Checks.isTrue(
                isEcPointOnCurve(point, spec),
                () -> new IllegalArgumentException("EC 公钥坐标不在目标椭圆曲线上"));
    }

    private static boolean isEcPointOnCurve(ECPoint point, ECParameterSpec spec) {
        if (point == null || ECPoint.POINT_INFINITY.equals(point)) {
            return false;
        }
        EllipticCurve curve = spec.getCurve();
        if (!(curve.getField() instanceof ECFieldFp field)) {
            return false;
        }
        BigInteger p = field.getP();
        BigInteger x = point.getAffineX();
        BigInteger y = point.getAffineY();
        if (x.signum() < 0 || x.compareTo(p) >= 0 || y.signum() < 0 || y.compareTo(p) >= 0) {
            return false;
        }
        BigInteger lhs = y.multiply(y).mod(p);
        BigInteger rhs = x.pow(EC_CUBE_EXPONENT).add(curve.getA().multiply(x)).add(curve.getB()).mod(p);
        return lhs.equals(rhs);
    }

    private static String stripWhitespace(String input) {
        StringBuilder sb = new StringBuilder(input.length());
        for (int i = 0; i < input.length(); i++) {
            char ch = input.charAt(i);
            if (ch != ' ' && ch != '\t' && ch != '\r' && ch != '\n') {
                sb.append(ch);
            }
        }
        return sb.toString();
    }
}
