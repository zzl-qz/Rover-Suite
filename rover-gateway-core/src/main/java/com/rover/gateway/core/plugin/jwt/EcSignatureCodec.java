package com.rover.gateway.core.plugin.jwt;

import com.rover.common.util.Checks;

/**
 * ECDSA 签名格式双向编解码器：实现 JWT/JWS IEEE P1363 固定长度 {@code (r || s)} 与 JDK JCA ASN.1 DER
 * {@code SEQUENCE { r INTEGER, s INTEGER }} 之间的严格转换。
 *
 * <p>安全边界：
 * <ul>
 *   <li>严格校验 P1363 字节长度（ES256=64B、ES384=96B、ES512=132B），拒绝截断、超长或直接传入 DER 的畸形签名；</li>
 *   <li>拒绝全零 {@code r} 或 {@code s}，确保输出规范最小长度编码的 DER 正整数（兼容 ES512 超过 127 字节的 0x81 长格式）；</li>
 *   <li>DER 解码时严格校验无尾随垃圾字节、无非最小长度编码、无冗余前导零、无负整数，杜绝 ASN.1 签名延展绕过。</li>
 * </ul>
 */
public final class EcSignatureCodec {

    private static final int ASN1_TAG_SEQUENCE = 0x30;
    private static final int ASN1_TAG_INTEGER = 0x02;
    private static final int ASN1_LONG_LENGTH_ONE_BYTE = 0x81;
    private static final int ASN1_SHORT_LENGTH_MAX = 127;
    private static final int MIN_DER_LENGTH = 8;

    private EcSignatureCodec() {
    }

    /** 按指定 ECDSA 算法将 IEEE P1363 原始签名转换为规范 ASN.1 DER 编码。 */
    public static byte[] ieeeP1363ToDer(byte[] p1363Signature, JwtAlgorithm algorithm) {
        Checks.isNotNull(algorithm, () -> new IllegalArgumentException("JWT 算法不能为空"));
        Checks.isTrue(
                algorithm.ecCurve() != null,
                () -> new IllegalArgumentException("非 ECDSA 算法不支持 P1363 转换: " + algorithm));
        return ieeeP1363ToDer(p1363Signature, algorithm.ecCurve().p1363SignatureLength());
    }

    /** 将固定长度 IEEE P1363 {@code (r || s)} 签名严格转换为规范 ASN.1 DER 编码。 */
    public static byte[] ieeeP1363ToDer(byte[] p1363Signature, int expectedLength) {
        Checks.isTrue(
                expectedLength > 0 && (expectedLength & 1) == 0,
                () -> new IllegalArgumentException("非法 ECDSA P1363 期望长度: " + expectedLength));
        if (p1363Signature == null || p1363Signature.length != expectedLength) {
            throw new IllegalArgumentException(
                    "ECDSA P1363 签名长度不合法，期望 " + expectedLength
                            + " 字节，实际 " + (p1363Signature == null ? 0 : p1363Signature.length) + " 字节");
        }

        int half = expectedLength >>> 1;
        int rOffset = firstNonZeroIndex(p1363Signature, 0, half);
        if (rOffset == half) {
            throw new IllegalArgumentException("ECDSA 签名分量 r 不能为 0");
        }
        int sOffset = firstNonZeroIndex(p1363Signature, half, expectedLength);
        if (sOffset == expectedLength) {
            throw new IllegalArgumentException("ECDSA 签名分量 s 不能为 0");
        }

        int rRawLen = half - rOffset;
        int rPad = (p1363Signature[rOffset] & 0x80) != 0 ? 1 : 0;
        int rIntLen = rRawLen + rPad;

        int sRawLen = expectedLength - sOffset;
        int sPad = (p1363Signature[sOffset] & 0x80) != 0 ? 1 : 0;
        int sIntLen = sRawLen + sPad;

        if (rIntLen > ASN1_SHORT_LENGTH_MAX || sIntLen > ASN1_SHORT_LENGTH_MAX) {
            throw new IllegalArgumentException("ECDSA 签名分量长度超出支持范围");
        }

        int seqContentLen = 2 + rIntLen + 2 + sIntLen;
        int seqHeaderLen = seqContentLen <= ASN1_SHORT_LENGTH_MAX ? 2 : 3;
        byte[] der = new byte[seqHeaderLen + seqContentLen];

        int pos = 0;
        der[pos++] = (byte) ASN1_TAG_SEQUENCE;
        if (seqContentLen <= ASN1_SHORT_LENGTH_MAX) {
            der[pos++] = (byte) seqContentLen;
        } else {
            der[pos++] = (byte) ASN1_LONG_LENGTH_ONE_BYTE;
            der[pos++] = (byte) seqContentLen;
        }

        der[pos++] = (byte) ASN1_TAG_INTEGER;
        der[pos++] = (byte) rIntLen;
        if (rPad == 1) {
            der[pos++] = 0;
        }
        System.arraycopy(p1363Signature, rOffset, der, pos, rRawLen);
        pos += rRawLen;

        der[pos++] = (byte) ASN1_TAG_INTEGER;
        der[pos++] = (byte) sIntLen;
        if (sPad == 1) {
            der[pos++] = 0;
        }
        System.arraycopy(p1363Signature, sOffset, der, pos, sRawLen);
        return der;
    }

    /** 按指定 ECDSA 算法将规范 ASN.1 DER 签名转换为固定长度 IEEE P1363 签名。 */
    public static byte[] derToIeeeP1363(byte[] derSignature, JwtAlgorithm algorithm) {
        Checks.isNotNull(algorithm, () -> new IllegalArgumentException("JWT 算法不能为空"));
        Checks.isTrue(
                algorithm.ecCurve() != null,
                () -> new IllegalArgumentException("非 ECDSA 算法不支持 DER 转换: " + algorithm));
        return derToIeeeP1363(derSignature, algorithm.ecCurve().p1363SignatureLength());
    }

    /** 将规范 ASN.1 DER 签名严格转换为固定长度 IEEE P1363 {@code (r || s)} 签名。 */
    public static byte[] derToIeeeP1363(byte[] derSignature, int expectedLength) {
        Checks.isTrue(
                expectedLength > 0 && (expectedLength & 1) == 0,
                () -> new IllegalArgumentException("非法 ECDSA P1363 期望长度: " + expectedLength));
        if (derSignature == null || derSignature.length < MIN_DER_LENGTH) {
            throw new IllegalArgumentException("畸形 ASN.1 DER ECDSA 签名：长度不足");
        }
        if ((derSignature[0] & 0xFF) != ASN1_TAG_SEQUENCE) {
            throw new IllegalArgumentException("畸形 ASN.1 DER ECDSA 签名：缺少 SEQUENCE 标签");
        }

        int idx = 1;
        int firstLen = derSignature[idx++] & 0xFF;
        int seqLen;
        if ((firstLen & 0x80) == 0) {
            seqLen = firstLen;
        } else if (firstLen == ASN1_LONG_LENGTH_ONE_BYTE) {
            if (idx >= derSignature.length) {
                throw new IllegalArgumentException("畸形 ASN.1 DER ECDSA 签名：长长度字段截断");
            }
            seqLen = derSignature[idx++] & 0xFF;
            if (seqLen <= ASN1_SHORT_LENGTH_MAX) {
                throw new IllegalArgumentException("畸形 ASN.1 DER ECDSA 签名：非最小长度编码");
            }
        } else {
            throw new IllegalArgumentException("畸形 ASN.1 DER ECDSA 签名：不支持的长度编码");
        }

        if (idx + seqLen != derSignature.length) {
            throw new IllegalArgumentException("畸形 ASN.1 DER ECDSA 签名：SEQUENCE 长度与实际字节数不匹配");
        }

        int half = expectedLength >>> 1;
        byte[] p1363 = new byte[expectedLength];

        idx = readPositiveDerIntegerInto(derSignature, idx, p1363, 0, half);
        idx = readPositiveDerIntegerInto(derSignature, idx, p1363, half, half);

        if (idx != derSignature.length) {
            throw new IllegalArgumentException("畸形 ASN.1 DER ECDSA 签名：存在多余尾随数据");
        }
        return p1363;
    }

    private static int readPositiveDerIntegerInto(
            byte[] der,
            int offset,
            byte[] dest,
            int destStart,
            int componentSize) {
        int idx = offset;
        if (idx + 2 > der.length || (der[idx++] & 0xFF) != ASN1_TAG_INTEGER) {
            throw new IllegalArgumentException("畸形 ASN.1 DER ECDSA 签名：缺少 INTEGER 标签");
        }
        int intLen = der[idx++] & 0xFF;
        if (intLen == 0 || intLen > ASN1_SHORT_LENGTH_MAX || idx + intLen > der.length) {
            throw new IllegalArgumentException("畸形 ASN.1 DER ECDSA 签名：INTEGER 长度非法");
        }
        byte firstByte = der[idx];
        if ((firstByte & 0x80) != 0) {
            throw new IllegalArgumentException("畸形 ASN.1 DER ECDSA 签名：整数不能为负数");
        }
        if (intLen == 1 && firstByte == 0) {
            throw new IllegalArgumentException("畸形 ASN.1 DER ECDSA 签名：签名分量不能为 0");
        }
        if (intLen > 1 && firstByte == 0 && (der[idx + 1] & 0x80) == 0) {
            throw new IllegalArgumentException("畸形 ASN.1 DER ECDSA 签名：存在冗余前导零字节");
        }

        int valStart = idx;
        int valLen = intLen;
        if (firstByte == 0) {
            valStart++;
            valLen--;
        }
        if (valLen == 0 || valLen > componentSize) {
            throw new IllegalArgumentException("畸形 ASN.1 DER ECDSA 签名：分量字节数超出曲线坐标宽度");
        }
        System.arraycopy(der, valStart, dest, destStart + (componentSize - valLen), valLen);
        return idx + intLen;
    }

    private static int firstNonZeroIndex(byte[] bytes, int fromInclusive, int toExclusive) {
        for (int i = fromInclusive; i < toExclusive; i++) {
            if (bytes[i] != 0) {
                return i;
            }
        }
        return toExclusive;
    }
}
