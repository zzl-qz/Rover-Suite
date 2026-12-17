package com.rover.gateway.core.plugin.jwt;

import com.rover.common.util.Checks;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.MessageDigest;
import java.security.Signature;
import java.security.SignatureException;
import java.util.EnumMap;
import java.util.EnumSet;
import java.util.List;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;

/**
 * JWT 签名验签核心组件：严格隔离 HMAC 对称验签与 RSA/ECDSA 非对称验签路径，
 * 从结构上杜绝算法降级与公钥充当 HMAC 密钥的算法混淆攻击。
 *
 * <p>性能特征：
 * <ul>
 *   <li>HMAC 路径保留预初始化 {@link ThreadLocal}&lt;{@link Mac}&gt; 与 ASCII 复用缓冲，零密钥重复调度；</li>
 *   <li>RSA/ECDSA 路径复用 {@link ThreadLocal}&lt;{@link Signature}&gt; 并通过不可变 {@link JwksKeySet}
 *       进行 O(1) 无锁 {@code kid} 查找；</li>
 *   <li>ECDSA 路径强制通过 {@link EcSignatureCodec} 将固定长度 IEEE P1363 签名严格转为规范 ASN.1 DER 后验签。</li>
 * </ul>
 */
public final class JwtSignatureVerifier implements AutoCloseable {

    private static final int SCRATCH_INITIAL_CAPACITY = 1024;
    private static final int SCRATCH_MAX_RETAINED_CAPACITY = 16384;

    private static final ThreadLocal<byte[]> SCRATCH_BUFFER =
            ThreadLocal.withInitial(() -> new byte[SCRATCH_INITIAL_CAPACITY]);

    private static final EnumMap<JwtAlgorithm, ThreadLocal<Signature>> SIGNATURE_HOLDERS = createSignatureHolders();

    private final EnumSet<JwtAlgorithm> allowedAlgorithms;
    private final EnumMap<JwtAlgorithm, ThreadLocal<Mac>> hmacHolders;
    private final JwksKeyProvider jwksKeyProvider;

    private JwtSignatureVerifier(
            EnumSet<JwtAlgorithm> allowedAlgorithms,
            EnumMap<JwtAlgorithm, ThreadLocal<Mac>> hmacHolders,
            JwksKeyProvider jwksKeyProvider) {
        this.allowedAlgorithms = allowedAlgorithms;
        this.hmacHolders = hmacHolders;
        this.jwksKeyProvider = jwksKeyProvider;
    }

    /** 构建 HMAC 对称验签器（严格要求全部允许算法均为 HS256/HS384/HS512）。 */
    public static JwtSignatureVerifier forHmac(String secret, Set<JwtAlgorithm> allowedAlgorithms) {
        Checks.isNotBlank(secret, () -> new IllegalArgumentException("配置项 'secret' 不能为空"));
        EnumSet<JwtAlgorithm> allowed = copyNonEmptyAlgorithms(allowedAlgorithms);
        for (JwtAlgorithm alg : allowed) {
            if (!alg.isSymmetric()) {
                throw new IllegalArgumentException(
                        "配置项 'secret' 仅支持 HMAC 算法（HS256/HS384/HS512），不允许配置非对称算法: " + alg.jwtName());
            }
        }
        byte[] secretBytes = secret.getBytes(StandardCharsets.UTF_8);
        EnumMap<JwtAlgorithm, ThreadLocal<Mac>> holders = new EnumMap<>(JwtAlgorithm.class);
        for (JwtAlgorithm alg : allowed) {
            SecretKeySpec keySpec = new SecretKeySpec(secretBytes, alg.jcaName());
            holders.put(alg, ThreadLocal.withInitial(() -> initMac(alg.jcaName(), keySpec)));
        }
        return new JwtSignatureVerifier(allowed, holders, null);
    }

    /** 构建非对称验签器（严格要求全部允许算法均为 RS256..RS512 / ES256..ES512，禁止任何 HMAC）。 */
    public static JwtSignatureVerifier forAsymmetric(
            JwksKeyProvider keyProvider,
            Set<JwtAlgorithm> allowedAlgorithms) {
        Checks.isNotNull(keyProvider, () -> new IllegalArgumentException("非对称公钥提供者不能为空"));
        EnumSet<JwtAlgorithm> allowed = copyNonEmptyAlgorithms(allowedAlgorithms);
        for (JwtAlgorithm alg : allowed) {
            if (!alg.isAsymmetric()) {
                throw new IllegalArgumentException(
                        "非对称密钥源（publicKey/jwks/jwksUri/oidcIssuer）禁止启用对称算法: " + alg.jwtName());
            }
        }
        return new JwtSignatureVerifier(allowed, null, keyProvider);
    }

    /** 校验 Token Header 声明的算法是否在当前插件白名单内。 */
    public boolean isAlgorithmAllowed(JwtAlgorithm algorithm) {
        return algorithm != null && allowedAlgorithms.contains(algorithm);
    }

    /** 当前密钥集版本号（静态 HMAC/PEM/内联 JWKS 恒为 0；远程 JWKS 变更时单调递增）。 */
    public long keySetVersion() {
        return jwksKeyProvider == null ? 0L : jwksKeyProvider.currentKeys().version();
    }

    /** 使用当前内存密钥快照同步执行验签。 */
    public VerifyResult verifyCurrent(
            JwtAlgorithm algorithm,
            String kid,
            String token,
            int signingInputLength,
            byte[] providedSignature) {
        if (!isAlgorithmAllowed(algorithm) || providedSignature == null || providedSignature.length == 0) {
            return VerifyResult.INVALID;
        }
        if (hmacHolders != null) {
            boolean ok = verifyHmac(algorithm, token, signingInputLength, providedSignature);
            return ok ? VerifyResult.valid(0L) : VerifyResult.INVALID;
        }
        JwksKeySet keySet = jwksKeyProvider.currentKeys();
        return verifyWithKeySet(keySet, algorithm, kid, token, signingInputLength, providedSignature, true);
    }

    /** 使用远程刷新后获取到的最新密钥快照执行二次验签（不再触发递归刷新）。 */
    public VerifyResult verifyWithKeySet(
            JwksKeySet keySet,
            JwtAlgorithm algorithm,
            String kid,
            String token,
            int signingInputLength,
            byte[] providedSignature) {
        if (!isAlgorithmAllowed(algorithm)
                || hmacHolders != null
                || keySet == null
                || providedSignature == null
                || providedSignature.length == 0) {
            return VerifyResult.INVALID;
        }
        return verifyWithKeySet(keySet, algorithm, kid, token, signingInputLength, providedSignature, false);
    }

    /** 触发远程 JWKS 未知 {@code kid} 冷却保护的单飞刷新；静态提供者或冷却期内返回 {@code null}。 */
    public CompletableFuture<JwksKeySet> refreshOnUnknownKid() {
        return jwksKeyProvider == null ? null : jwksKeyProvider.refreshOnUnknownKid();
    }

    @Override
    public void close() {
        if (jwksKeyProvider != null) {
            jwksKeyProvider.close();
        }
    }

    private VerifyResult verifyWithKeySet(
            JwksKeySet keySet,
            JwtAlgorithm algorithm,
            String kid,
            String token,
            int signingInputLength,
            byte[] providedSignature,
            boolean allowRefreshHint) {
        List<JwkKey> candidates;
        if (kid != null && !kid.isEmpty()) {
            candidates = keySet.lookupByKid(kid);
            if (candidates.isEmpty()) {
                if (allowRefreshHint && jwksKeyProvider.isDynamic()) {
                    return VerifyResult.NEEDS_REFRESH;
                }
                return VerifyResult.INVALID;
            }
        } else {
            candidates = keySet.allKeys();
            if (candidates.isEmpty()) {
                if (allowRefreshHint && jwksKeyProvider.isDynamic()) {
                    return VerifyResult.NEEDS_REFRESH;
                }
                return VerifyResult.INVALID;
            }
        }

        byte[] signingInput = copyAsciiSigningInput(token, signingInputLength);
        if (signingInput == null) {
            return VerifyResult.INVALID;
        }
        byte[] jcaSignature = prepareAsymmetricSignature(algorithm, providedSignature);
        if (jcaSignature == null) {
            return VerifyResult.INVALID;
        }

        for (JwkKey candidate : candidates) {
            if (!candidate.supports(algorithm)) {
                continue;
            }
            if (verifyAsymmetric(algorithm, candidate, signingInput, signingInputLength, jcaSignature)) {
                return VerifyResult.valid(keySet.version());
            }
        }
        return VerifyResult.INVALID;
    }

    private boolean verifyHmac(
            JwtAlgorithm algorithm,
            String token,
            int signingInputLength,
            byte[] providedSignature) {
        ThreadLocal<Mac> holder = hmacHolders.get(algorithm);
        if (holder == null) {
            return false;
        }
        byte[] scratch = copyAsciiSigningInput(token, signingInputLength);
        if (scratch == null) {
            return false;
        }
        Mac mac = holder.get();
        try {
            mac.update(scratch, 0, signingInputLength);
            byte[] expected = mac.doFinal();
            return MessageDigest.isEqual(expected, providedSignature);
        } catch (RuntimeException ex) {
            mac.reset();
            throw ex;
        }
    }

    private static byte[] prepareAsymmetricSignature(JwtAlgorithm algorithm, byte[] providedSignature) {
        if (algorithm.family() == JwtAlgorithm.KeyFamily.RSA) {
            return providedSignature;
        }
        if (algorithm.family() == JwtAlgorithm.KeyFamily.EC) {
            try {
                return EcSignatureCodec.ieeeP1363ToDer(providedSignature, algorithm);
            } catch (IllegalArgumentException ex) {
                return null;
            }
        }
        return null;
    }

    private static boolean verifyAsymmetric(
            JwtAlgorithm algorithm,
            JwkKey key,
            byte[] signingInput,
            int signingInputLength,
            byte[] jcaSignature) {
        ThreadLocal<Signature> holder = SIGNATURE_HOLDERS.get(algorithm);
        if (holder == null) {
            return false;
        }
        Signature signature = holder.get();
        try {
            signature.initVerify(key.publicKey());
            signature.update(signingInput, 0, signingInputLength);
            return signature.verify(jcaSignature);
        } catch (SignatureException ex) {
            return false;
        } catch (GeneralSecurityException ex) {
            return false;
        } catch (RuntimeException ex) {
            holder.remove();
            return false;
        }
    }

    private static byte[] copyAsciiSigningInput(String token, int signingInputLength) {
        byte[] scratch = acquireScratch(signingInputLength);
        for (int i = 0; i < signingInputLength; i++) {
            char ch = token.charAt(i);
            if (ch >= 0x80) {
                // 合法 Base64URL Header/Payload 仅含 ASCII 字符；含非 ASCII 字符直接拒绝。
                return null;
            }
            scratch[i] = (byte) ch;
        }
        return scratch;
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

    private static EnumSet<JwtAlgorithm> copyNonEmptyAlgorithms(Set<JwtAlgorithm> source) {
        Checks.isTrue(
                source != null && !source.isEmpty(),
                () -> new IllegalArgumentException("JWT 允许算法列表不能为空"));
        return EnumSet.copyOf(source);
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

    private static EnumMap<JwtAlgorithm, ThreadLocal<Signature>> createSignatureHolders() {
        EnumMap<JwtAlgorithm, ThreadLocal<Signature>> map = new EnumMap<>(JwtAlgorithm.class);
        for (JwtAlgorithm alg : JwtAlgorithm.allAsymmetric()) {
            map.put(alg, ThreadLocal.withInitial(() -> {
                try {
                    return Signature.getInstance(alg.jcaName());
                } catch (GeneralSecurityException ex) {
                    throw new IllegalStateException("JWT 非对称验签初始化失败: " + alg.jcaName(), ex);
                }
            }));
        }
        return map;
    }

    /** 签名校验结果状态。 */
    public enum VerifyStatus {
        VALID,
        INVALID,
        NEEDS_REFRESH
    }

    /** 签名校验结果与命中密钥集版本号。 */
    public record VerifyResult(VerifyStatus status, long keySetVersion) {

        public static final VerifyResult INVALID = new VerifyResult(VerifyStatus.INVALID, 0L);
        public static final VerifyResult NEEDS_REFRESH = new VerifyResult(VerifyStatus.NEEDS_REFRESH, 0L);

        public static VerifyResult valid(long keySetVersion) {
            return new VerifyResult(VerifyStatus.VALID, keySetVersion);
        }
    }
}
