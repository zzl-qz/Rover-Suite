package com.rover.gateway.core.plugin.jwt;

import com.rover.common.util.Checks;
import java.math.BigInteger;
import java.security.AlgorithmParameters;
import java.security.GeneralSecurityException;
import java.security.spec.ECFieldFp;
import java.security.spec.ECGenParameterSpec;
import java.security.spec.ECParameterSpec;
import java.security.spec.EllipticCurve;
import java.util.EnumSet;
import java.util.Locale;
import java.util.Set;

/**
 * 支持的 JWT 签名算法枚举（RFC 7518）：涵盖 HMAC 对称、RSA 非对称与 ECDSA 非对称算法，
 * 严格拒绝 {@code alg:none} 并携带曲线与签名长度元数据。
 */
public enum JwtAlgorithm {

    HS256("HS256", "HmacSHA256", KeyFamily.HMAC, null),
    HS384("HS384", "HmacSHA384", KeyFamily.HMAC, null),
    HS512("HS512", "HmacSHA512", KeyFamily.HMAC, null),
    RS256("RS256", "SHA256withRSA", KeyFamily.RSA, null),
    RS384("RS384", "SHA384withRSA", KeyFamily.RSA, null),
    RS512("RS512", "SHA512withRSA", KeyFamily.RSA, null),
    ES256("ES256", "SHA256withECDSA", KeyFamily.EC, EcCurve.P256),
    ES384("ES384", "SHA384withECDSA", KeyFamily.EC, EcCurve.P384),
    ES512("ES512", "SHA512withECDSA", KeyFamily.EC, EcCurve.P521);

    private static final Set<JwtAlgorithm> ALL_ASYMMETRIC = Set.copyOf(
            EnumSet.of(RS256, RS384, RS512, ES256, ES384, ES512));
    private static final Set<JwtAlgorithm> ALL_RSA = Set.copyOf(
            EnumSet.of(RS256, RS384, RS512));

    private final String jwtName;
    private final String jcaName;
    private final KeyFamily family;
    private final EcCurve ecCurve;

    JwtAlgorithm(String jwtName, String jcaName, KeyFamily family, EcCurve ecCurve) {
        this.jwtName = jwtName;
        this.jcaName = jcaName;
        this.family = family;
        this.ecCurve = ecCurve;
    }

    public String jwtName() {
        return jwtName;
    }

    public String jcaName() {
        return jcaName;
    }

    public KeyFamily family() {
        return family;
    }

    public EcCurve ecCurve() {
        return ecCurve;
    }

    public boolean isSymmetric() {
        return family == KeyFamily.HMAC;
    }

    public boolean isAsymmetric() {
        return family != KeyFamily.HMAC;
    }

    public static Set<JwtAlgorithm> allAsymmetric() {
        return ALL_ASYMMETRIC;
    }

    public static Set<JwtAlgorithm> allRsa() {
        return ALL_RSA;
    }

    /** 解析配置项中的算法名（忽略大小写），拒绝 {@code none} 与未知算法。 */
    public static JwtAlgorithm parseConfig(String raw) {
        String normalized = Checks.isNotBlank(raw, () -> new IllegalArgumentException("配置项 'algorithm' 不能为空"))
                .toUpperCase(Locale.ROOT);
        JwtAlgorithm parsed = fromExactJwtName(normalized);
        if (parsed == null) {
            throw new IllegalArgumentException(
                    "不支持的 JWT 签名算法: " + raw
                            + "，仅允许 HS256/HS384/HS512/RS256/RS384/RS512/ES256/ES384/ES512");
        }
        return parsed;
    }

    /** 按 RFC 7515 大小写敏感规则解析 Token Header 或 JWK 中的 {@code alg}，不支持时返回 {@code null}。 */
    public static JwtAlgorithm fromExactJwtName(String raw) {
        if (raw == null) {
            return null;
        }
        return switch (raw) {
            case "HS256" -> HS256;
            case "HS384" -> HS384;
            case "HS512" -> HS512;
            case "RS256" -> RS256;
            case "RS384" -> RS384;
            case "RS512" -> RS512;
            case "ES256" -> ES256;
            case "ES384" -> ES384;
            case "ES512" -> ES512;
            default -> null;
        };
    }

    /** JWT 签名密钥族。 */
    public enum KeyFamily {
        HMAC,
        RSA,
        EC
    }

    /** NIST ECDSA 椭圆曲线元数据（RFC 7518 Section 3.4 & 6.2.1.1）。 */
    public enum EcCurve {

        P256("P-256", "secp256r1", 32, 64),
        P384("P-384", "secp384r1", 48, 96),
        P521("P-521", "secp521r1", 66, 132);

        private final String jwkName;
        private final String stdName;
        private final int coordinateSizeBytes;
        private final int p1363SignatureLength;
        private final ECParameterSpec parameterSpec;

        EcCurve(String jwkName, String stdName, int coordinateSizeBytes, int p1363SignatureLength) {
            this.jwkName = jwkName;
            this.stdName = stdName;
            this.coordinateSizeBytes = coordinateSizeBytes;
            this.p1363SignatureLength = p1363SignatureLength;
            this.parameterSpec = resolveParameterSpec(stdName);
        }

        public String jwkName() {
            return jwkName;
        }

        public String stdName() {
            return stdName;
        }

        public int coordinateSizeBytes() {
            return coordinateSizeBytes;
        }

        public int p1363SignatureLength() {
            return p1363SignatureLength;
        }

        public ECParameterSpec parameterSpec() {
            return parameterSpec;
        }

        public JwtAlgorithm expectedAlgorithm() {
            return switch (this) {
                case P256 -> ES256;
                case P384 -> ES384;
                case P521 -> ES512;
            };
        }

        /** 按 JWK {@code crv} 字段解析曲线，不支持时返回 {@code null}。 */
        public static EcCurve fromJwkName(String crv) {
            if (crv == null) {
                return null;
            }
            return switch (crv) {
                case "P-256" -> P256;
                case "P-384" -> P384;
                case "P-521" -> P521;
                default -> null;
            };
        }

        /** 根据 JDK {@link ECParameterSpec} 精确匹配受支持的 NIST 曲线（校对素域、曲线系数与基点阶）。 */
        public static EcCurve fromParameterSpec(ECParameterSpec spec) {
            if (spec == null) {
                return null;
            }
            EllipticCurve curve = spec.getCurve();
            if (!(curve.getField() instanceof ECFieldFp field)) {
                return null;
            }
            BigInteger p = field.getP();
            BigInteger a = curve.getA();
            BigInteger b = curve.getB();
            BigInteger order = spec.getOrder();
            for (EcCurve candidate : values()) {
                ECParameterSpec expected = candidate.parameterSpec;
                EllipticCurve expectedCurve = expected.getCurve();
                ECFieldFp expectedField = (ECFieldFp) expectedCurve.getField();
                if (expectedField.getP().equals(p)
                        && expectedCurve.getA().equals(a)
                        && expectedCurve.getB().equals(b)
                        && expected.getOrder().equals(order)
                        && expected.getGenerator().equals(spec.getGenerator())
                        && expected.getCofactor() == spec.getCofactor()) {
                    return candidate;
                }
            }
            return null;
        }

        private static ECParameterSpec resolveParameterSpec(String stdName) {
            try {
                AlgorithmParameters params = AlgorithmParameters.getInstance("EC");
                params.init(new ECGenParameterSpec(stdName));
                return params.getParameterSpec(ECParameterSpec.class);
            } catch (GeneralSecurityException ex) {
                throw new IllegalStateException("初始化 EC 曲线参数失败: " + stdName, ex);
            }
        }
    }
}
