package com.rover.gateway.core.plugin.jwt;

import java.security.PublicKey;
import java.util.Objects;

/**
 * 已解析的不可变非对称验签公钥条目（来源可为静态 PEM {@code publicKey}、内联 JWKS 或远程 JWKS）。
 */
public record JwkKey(
        String kid,
        JwtAlgorithm.KeyFamily family,
        JwtAlgorithm pinnedAlgorithm,
        JwtAlgorithm.EcCurve ecCurve,
        PublicKey publicKey) {

    public JwkKey {
        Objects.requireNonNull(family, "family 不能为空");
        Objects.requireNonNull(publicKey, "publicKey 不能为空");
        if (family == JwtAlgorithm.KeyFamily.HMAC) {
            throw new IllegalArgumentException("非对称验签公钥不允许绑定 HMAC 算法族");
        }
        if (family == JwtAlgorithm.KeyFamily.EC && ecCurve == null) {
            throw new IllegalArgumentException("EC 公钥必须指定曲线");
        }
    }

    /** 校验该公钥是否允许用于指定 JWT 签名算法（防止跨算法族与跨曲线混淆）。 */
    public boolean supports(JwtAlgorithm algorithm) {
        if (algorithm == null || algorithm.family() != family) {
            return false;
        }
        if (pinnedAlgorithm != null && pinnedAlgorithm != algorithm) {
            return false;
        }
        if (family == JwtAlgorithm.KeyFamily.EC && algorithm.ecCurve() != ecCurve) {
            return false;
        }
        return true;
    }
}
