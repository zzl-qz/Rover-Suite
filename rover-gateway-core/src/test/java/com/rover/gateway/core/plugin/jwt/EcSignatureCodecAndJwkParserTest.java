package com.rover.gateway.core.plugin.jwt;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.math.BigInteger;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.security.Signature;
import java.security.interfaces.ECPublicKey;
import java.security.interfaces.RSAPublicKey;
import java.security.spec.ECGenParameterSpec;
import java.security.spec.ECPoint;
import java.util.Arrays;
import java.util.Base64;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

/** 验证 {@link EcSignatureCodec} 双向编解码边界与 {@link JwkParser} 公钥/JWKS/OIDC 解析安全约束。 */
class EcSignatureCodecAndJwkParserTest {

    @Test
    void ecSignatureCodecRoundTripsAllNistCurvesAndHandlesHighBitAndLongDerLength() throws Exception {
        for (JwtAlgorithm alg : List.of(JwtAlgorithm.ES256, JwtAlgorithm.ES384, JwtAlgorithm.ES512)) {
            int expectedLen = alg.ecCurve().p1363SignatureLength();
            int half = expectedLen / 2;

            // 1. 最高位为 1 的满宽度 r/s（ES512 下 DER SEQUENCE 内容长度达 138 字节，必须触发 0x81 长长度编码）
            byte[] maxP1363 = new byte[expectedLen];
            Arrays.fill(maxP1363, (byte) 0xFF);
            if (alg == JwtAlgorithm.ES512) {
                // 保持最高字节 0x80 以确保两个分量均需前导 0x00 符号填充，总长达到 138 字节
                maxP1363[0] = (byte) 0x80;
                maxP1363[half] = (byte) 0x80;
            }
            byte[] der = EcSignatureCodec.ieeeP1363ToDer(maxP1363, alg);
            if (alg == JwtAlgorithm.ES512) {
                assertEquals(0x30, der[0] & 0xFF);
                assertEquals(0x81, der[1] & 0xFF, "ES512 满长度签名必须使用 ASN.1 0x81 长长度编码");
                assertEquals(138, der[2] & 0xFF);
            }
            assertArrayEquals(maxP1363, EcSignatureCodec.derToIeeeP1363(der, alg));

            // 2. 带大量前导零的小整数 r=1, s=2
            byte[] smallP1363 = new byte[expectedLen];
            smallP1363[half - 1] = 1;
            smallP1363[expectedLen - 1] = 2;
            byte[] smallDer = EcSignatureCodec.ieeeP1363ToDer(smallP1363, alg);
            assertArrayEquals(new byte[]{0x30, 0x06, 0x02, 0x01, 0x01, 0x02, 0x01, 0x02}, smallDer);
            assertArrayEquals(smallP1363, EcSignatureCodec.derToIeeeP1363(smallDer, alg));

            // 3. 真实 JDK ECDSA 多次签发双向转换校验
            KeyPairGenerator kpg = KeyPairGenerator.getInstance("EC");
            kpg.initialize(new ECGenParameterSpec(alg.ecCurve().stdName()));
            KeyPair kp = kpg.generateKeyPair();
            byte[] msg = ("rover-ec-roundtrip-" + alg.jwtName()).getBytes(StandardCharsets.UTF_8);
            Signature signer = Signature.getInstance(alg.jcaName());
            Signature verifier = Signature.getInstance(alg.jcaName());
            for (int i = 0; i < 12; i++) {
                signer.initSign(kp.getPrivate());
                signer.update(msg);
                byte[] jdkDer = signer.sign();
                byte[] p1363 = EcSignatureCodec.derToIeeeP1363(jdkDer, alg);
                assertEquals(expectedLen, p1363.length);
                byte[] canonicalDer = EcSignatureCodec.ieeeP1363ToDer(p1363, alg);
                verifier.initVerify(kp.getPublic());
                verifier.update(msg);
                assertTrue(verifier.verify(canonicalDer));
            }
        }
    }

    @Test
    void ecSignatureCodecRejectsMalformedP1363AndNonCanonicalDer() {
        // P1363 长度错误与全零分量
        assertThrows(IllegalArgumentException.class, () -> EcSignatureCodec.ieeeP1363ToDer(null, JwtAlgorithm.ES256));
        assertThrows(IllegalArgumentException.class,
                () -> EcSignatureCodec.ieeeP1363ToDer(new byte[63], JwtAlgorithm.ES256));
        assertThrows(IllegalArgumentException.class,
                () -> EcSignatureCodec.ieeeP1363ToDer(new byte[65], JwtAlgorithm.ES256));
        byte[] zeroR = new byte[64];
        zeroR[63] = 1;
        assertThrows(IllegalArgumentException.class, () -> EcSignatureCodec.ieeeP1363ToDer(zeroR, JwtAlgorithm.ES256));
        byte[] zeroS = new byte[64];
        zeroS[31] = 1;
        assertThrows(IllegalArgumentException.class, () -> EcSignatureCodec.ieeeP1363ToDer(zeroS, JwtAlgorithm.ES256));

        // 畸形与非规范 DER（防签名延展攻击）
        // 1. 尾随垃圾字节
        byte[] trailingGarbage = new byte[]{0x30, 0x06, 0x02, 0x01, 0x01, 0x02, 0x01, 0x02, 0x00};
        assertThrows(IllegalArgumentException.class,
                () -> EcSignatureCodec.derToIeeeP1363(trailingGarbage, JwtAlgorithm.ES256));

        // 2. 非最小长度编码（用 0x81 编码小于 128 的长度）
        byte[] nonMinimalLen = new byte[]{0x30, (byte) 0x81, 0x06, 0x02, 0x01, 0x01, 0x02, 0x01, 0x02};
        assertThrows(IllegalArgumentException.class,
                () -> EcSignatureCodec.derToIeeeP1363(nonMinimalLen, JwtAlgorithm.ES256));

        // 3. 负整数分量（最高位为 1 且无 0x00 符号前缀）
        byte[] negativeInt = new byte[]{0x30, 0x06, 0x02, 0x01, (byte) 0x80, 0x02, 0x01, 0x01};
        assertThrows(IllegalArgumentException.class,
                () -> EcSignatureCodec.derToIeeeP1363(negativeInt, JwtAlgorithm.ES256));

        // 4. 冗余前导零（后一字节最高位为 0 却补了 0x00）
        byte[] redundantZero = new byte[]{0x30, 0x07, 0x02, 0x02, 0x00, 0x7F, 0x02, 0x01, 0x01};
        assertThrows(IllegalArgumentException.class,
                () -> EcSignatureCodec.derToIeeeP1363(redundantZero, JwtAlgorithm.ES256));

        // 5. 零值整数分量
        byte[] zeroInt = new byte[]{0x30, 0x06, 0x02, 0x01, 0x00, 0x02, 0x01, 0x01};
        assertThrows(IllegalArgumentException.class,
                () -> EcSignatureCodec.derToIeeeP1363(zeroInt, JwtAlgorithm.ES256));

        // 6. 超宽分量（P-256 坐标上限 32 字节，传入 33 字节正数）
        byte[] oversized = new byte[2 + 2 + 33 + 2 + 1];
        oversized[0] = 0x30;
        oversized[1] = (byte) (oversized.length - 2);
        oversized[2] = 0x02;
        oversized[3] = 33;
        oversized[4] = 0x01;
        oversized[37] = 0x02;
        oversized[38] = 0x01;
        oversized[39] = 0x01;
        assertThrows(IllegalArgumentException.class,
                () -> EcSignatureCodec.derToIeeeP1363(oversized, JwtAlgorithm.ES256));
    }

    @Test
    void jwkParserParsesPemJwksAndFiltersInvalidOrNonSigningKeys() throws Exception {
        KeyPairGenerator rsaGen = KeyPairGenerator.getInstance("RSA");
        rsaGen.initialize(2048);
        KeyPair rsaKp = rsaGen.generateKeyPair();
        RSAPublicKey rsaPub = (RSAPublicKey) rsaKp.getPublic();

        KeyPairGenerator ecGen = KeyPairGenerator.getInstance("EC");
        ecGen.initialize(new ECGenParameterSpec("secp256r1"));
        KeyPair ecKp = ecGen.generateKeyPair();
        ECPublicKey ecPub = (ECPublicKey) ecKp.getPublic();

        // PEM 解析
        JwkKey parsedRsa = JwkParser.parsePublicKeyPem(toPublicKeyPem(rsaPub.getEncoded()));
        assertEquals(JwtAlgorithm.KeyFamily.RSA, parsedRsa.family());
        assertTrue(parsedRsa.supports(JwtAlgorithm.RS256));
        assertFalse(parsedRsa.supports(JwtAlgorithm.HS256));
        assertFalse(parsedRsa.supports(JwtAlgorithm.ES256));

        JwkKey parsedEc = JwkParser.parsePublicKeyPem(toPublicKeyPem(ecPub.getEncoded()));
        assertEquals(JwtAlgorithm.KeyFamily.EC, parsedEc.family());
        assertEquals(JwtAlgorithm.EcCurve.P256, parsedEc.ecCurve());
        assertTrue(parsedEc.supports(JwtAlgorithm.ES256));
        assertFalse(parsedEc.supports(JwtAlgorithm.ES384));

        // 拒绝私钥 PEM 与畸形 PEM
        assertThrows(IllegalArgumentException.class,
                () -> JwkParser.parsePublicKeyPem("-----BEGIN PRIVATE KEY-----\nAAAA\n-----END PRIVATE KEY-----"));
        assertThrows(IllegalArgumentException.class, () -> JwkParser.parsePublicKeyPem("not-a-pem"));

        // JWKS 混合包含合法密钥、enc 密钥、HMAC 密钥、离曲线 EC 点 -> 仅保留合法验签公钥
        ECPoint w = ecPub.getW();
        Map<String, Object> validRsaJwk = Map.of(
                "kty", "RSA",
                "kid", "rsa-sig-1",
                "use", "sig",
                "alg", "RS256",
                "n", base64UrlUnsigned(rsaPub.getModulus()),
                "e", base64UrlUnsigned(rsaPub.getPublicExponent()));
        Map<String, Object> validEcJwk = Map.of(
                "kty", "EC",
                "kid", "ec-sig-1",
                "use", "sig",
                "crv", "P-256",
                "x", base64UrlFixed(w.getAffineX(), 32),
                "y", base64UrlFixed(w.getAffineY(), 32));
        Map<String, Object> encKey = Map.of(
                "kty", "RSA",
                "kid", "rsa-enc",
                "use", "enc",
                "n", base64UrlUnsigned(rsaPub.getModulus()),
                "e", base64UrlUnsigned(rsaPub.getPublicExponent()));
        Map<String, Object> hmacOctKey = Map.of(
                "kty", "oct",
                "kid", "sym-1",
                "alg", "HS256",
                "k", "c2VjcmV0");
        Map<String, Object> offCurveEcKey = Map.of(
                "kty", "EC",
                "kid", "bad-ec",
                "crv", "P-256",
                "x", base64UrlFixed(w.getAffineX(), 32),
                "y", base64UrlFixed(w.getAffineY().add(BigInteger.ONE), 32));

        List<JwkKey> parsedKeys = JwkParser.parseJwksMap(
                Map.of("keys", List.of(validRsaJwk, validEcJwk, encKey, hmacOctKey, offCurveEcKey)));
        assertEquals(2, parsedKeys.size());
        JwksKeySet keySet = JwksKeySet.of(parsedKeys, 1L);
        assertEquals(1, keySet.lookupByKid("rsa-sig-1").size());
        assertEquals(1, keySet.lookupByKid("ec-sig-1").size());
        assertTrue(keySet.lookupByKid("rsa-enc").isEmpty());
        assertTrue(keySet.lookupByKid("bad-ec").isEmpty());

        // OIDC 发现 URI 归一化与协议校验
        assertEquals(
                URI.create("https://idp.example.com/realms/prod/.well-known/openid-configuration"),
                JwkParser.buildOidcDiscoveryUri("https://idp.example.com/realms/prod/"));
        assertEquals(
                URI.create("http://127.0.0.1:8080/.well-known/openid-configuration"),
                JwkParser.buildOidcDiscoveryUri("http://127.0.0.1:8080/.well-known/openid-configuration"));
        assertNotNull(JwkParser.parseOidcJwksUri("{\"jwks_uri\":\"https://idp.example.com/jwks\"}"));
        assertThrows(IllegalArgumentException.class, () -> JwkParser.validateHttpUri("file:///etc/passwd", "jwksUri"));
        assertThrows(IllegalArgumentException.class, () -> JwkParser.parseOidcJwksUri("{\"issuer\":\"x\"}"));
    }

    private static String toPublicKeyPem(byte[] x509Der) {
        return "-----BEGIN PUBLIC KEY-----\n"
                + Base64.getMimeEncoder(64, new byte[]{'\n'}).encodeToString(x509Der)
                + "\n-----END PUBLIC KEY-----";
    }

    private static String base64UrlUnsigned(BigInteger value) {
        byte[] raw = value.toByteArray();
        if (raw.length > 1 && raw[0] == 0) {
            raw = Arrays.copyOfRange(raw, 1, raw.length);
        }
        return Base64.getUrlEncoder().withoutPadding().encodeToString(raw);
    }

    private static String base64UrlFixed(BigInteger value, int size) {
        byte[] raw = value.toByteArray();
        byte[] fixed = new byte[size];
        int srcPos = raw[0] == 0 ? 1 : 0;
        int len = raw.length - srcPos;
        System.arraycopy(raw, srcPos, fixed, size - len, len);
        return Base64.getUrlEncoder().withoutPadding().encodeToString(fixed);
    }
}
