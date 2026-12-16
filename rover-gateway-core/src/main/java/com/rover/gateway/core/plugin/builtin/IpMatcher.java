package com.rover.gateway.core.plugin.builtin;

import com.rover.common.util.Checks;
import java.util.ArrayList;
import java.util.List;

/**
 * 预编译 IPv4/IPv6 CIDR 匹配器：编译期严格校验字面量（零 DNS 解析），
 * 热路径 IPv4 采用原始 {@code int} 掩码位运算零分配匹配，兼容 IPv4-mapped IPv6（{@code ::ffff:x.x.x.x}）。
 */
final class IpMatcher {

    static final IpMatcher EMPTY = new IpMatcher(new int[0], new int[0], new Ipv6Cidr[0]);

    private static final int IPV4_BITS = 32;
    private static final int IPV6_BITS = 128;
    private static final int IPV6_BYTES = 16;
    private static final int IPV4_MAPPED_PREFIX = 96;

    private final int[] v4Networks;
    private final int[] v4Masks;
    private final Ipv6Cidr[] v6Cidrs;

    private IpMatcher(int[] v4Networks, int[] v4Masks, Ipv6Cidr[] v6Cidrs) {
        this.v4Networks = v4Networks;
        this.v4Masks = v4Masks;
        this.v6Cidrs = v6Cidrs;
    }

    boolean isEmpty() {
        return v4Networks.length == 0 && v6Cidrs.length == 0;
    }

    /** 将 IP / CIDR 列表编译为不可变紧凑结构；遇到非法地址或越界掩码立即抛 {@link IllegalArgumentException}。 */
    static IpMatcher compile(List<String> entries, String field) {
        if (entries == null || entries.isEmpty()) {
            return EMPTY;
        }
        List<Integer> v4Nets = new ArrayList<>();
        List<Integer> v4Msk = new ArrayList<>();
        List<Ipv6Cidr> v6List = new ArrayList<>();
        for (String raw : entries) {
            String entry = Checks.isNotBlank(
                    raw,
                    () -> new IllegalArgumentException("配置项 '" + field + "' 包含空白 IP/CIDR 项"));
            addCompiledEntry(entry, field, v4Nets, v4Msk, v6List);
        }
        int[] nets = new int[v4Nets.size()];
        int[] masks = new int[v4Msk.size()];
        for (int i = 0; i < nets.length; i++) {
            nets[i] = v4Nets.get(i);
            masks[i] = v4Msk.get(i);
        }
        return new IpMatcher(nets, masks, v6List.toArray(new Ipv6Cidr[0]));
    }

    /** 热路径匹配客户端 IP 字符串，支持纯 IPv4、IPv6 及 IPv4-mapped IPv6。 */
    boolean matches(String rawIp) {
        if (isEmpty() || rawIp == null || rawIp.isEmpty()) {
            return false;
        }
        String ip = normalizeRuntimeIp(rawIp);
        if (ip.isEmpty()) {
            return false;
        }
        if (ip.indexOf(':') < 0) {
            long parsed = parseIpv4OrMinusOne(ip);
            return parsed >= 0 && matchesIpv4((int) parsed);
        }
        byte[] v6 = parseIpv6OrNull(ip);
        if (v6 == null) {
            return false;
        }
        if (isIpv4Mapped(v6) && matchesIpv4(extractMappedIpv4(v6))) {
            return true;
        }
        return matchesIpv6(v6);
    }

    private boolean matchesIpv4(int ip) {
        for (int i = 0; i < v4Networks.length; i++) {
            if ((ip & v4Masks[i]) == v4Networks[i]) {
                return true;
            }
        }
        return false;
    }

    private boolean matchesIpv6(byte[] ip) {
        for (int i = 0; i < v6Cidrs.length; i++) {
            if (v6Cidrs[i].matches(ip)) {
                return true;
            }
        }
        return false;
    }

    private static void addCompiledEntry(
            String entry,
            String field,
            List<Integer> v4Nets,
            List<Integer> v4Masks,
            List<Ipv6Cidr> v6List) {
        int slash = entry.indexOf('/');
        String addrPart = slash >= 0 ? entry.substring(0, slash).strip() : entry;
        String prefixPart = slash >= 0 ? entry.substring(slash + 1).strip() : null;
        Checks.isTrue(
                slash < 0 || entry.indexOf('/', slash + 1) < 0,
                () -> new IllegalArgumentException("配置项 '" + field + "' 的 CIDR 格式非法: " + entry));
        addrPart = stripBrackets(addrPart);
        if (addrPart.indexOf(':') < 0) {
            long parsed = parseIpv4OrMinusOne(addrPart);
            Checks.isTrue(parsed >= 0, () -> new IllegalArgumentException("配置项 '" + field + "' 的 IPv4 地址非法: " + entry));
            int prefix = prefixPart == null ? IPV4_BITS : parsePrefix(prefixPart, IPV4_BITS, entry, field);
            int mask = prefix == 0 ? 0 : (0xFFFFFFFF << (IPV4_BITS - prefix));
            v4Nets.add(((int) parsed) & mask);
            v4Masks.add(mask);
            return;
        }
        byte[] parsedV6 = parseIpv6OrNull(addrPart);
        Checks.isNotNull(parsedV6, () -> new IllegalArgumentException("配置项 '" + field + "' 的 IPv6 地址非法: " + entry));
        int prefix = prefixPart == null ? IPV6_BITS : parsePrefix(prefixPart, IPV6_BITS, entry, field);
        if (isIpv4Mapped(parsedV6) && prefix >= IPV4_MAPPED_PREFIX) {
            int v4Prefix = prefix - IPV4_MAPPED_PREFIX;
            int mask = v4Prefix == 0 ? 0 : (0xFFFFFFFF << (IPV4_BITS - v4Prefix));
            v4Nets.add(extractMappedIpv4(parsedV6) & mask);
            v4Masks.add(mask);
            return;
        }
        v6List.add(Ipv6Cidr.of(parsedV6, prefix));
    }

    private static int parsePrefix(String text, int maxBits, String entry, String field) {
        Checks.isTrue(!text.isEmpty(), () -> new IllegalArgumentException("配置项 '" + field + "' 缺少 CIDR 掩码长度: " + entry));
        for (int i = 0; i < text.length(); i++) {
            char ch = text.charAt(i);
            if (ch < '0' || ch > '9') {
                throw new IllegalArgumentException("配置项 '" + field + "' 的 CIDR 掩码长度非法: " + entry);
            }
        }
        int prefix;
        try {
            prefix = Integer.parseInt(text);
        } catch (NumberFormatException ex) {
            throw new IllegalArgumentException("配置项 '" + field + "' 的 CIDR 掩码长度越界: " + entry, ex);
        }
        return Checks.inRange(
                prefix,
                0,
                maxBits,
                () -> new IllegalArgumentException(
                        "配置项 '" + field + "' 的 CIDR 掩码长度超出范围 [0.." + maxBits + "]: " + entry));
    }

    private static String normalizeRuntimeIp(String rawIp) {
        String ip = rawIp.strip();
        ip = stripBrackets(ip);
        int zoneIndex = ip.indexOf('%');
        if (zoneIndex >= 0) {
            ip = ip.substring(0, zoneIndex);
        }
        return ip;
    }

    private static String stripBrackets(String addr) {
        if (addr.length() >= 2 && addr.charAt(0) == '[' && addr.charAt(addr.length() - 1) == ']') {
            return addr.substring(1, addr.length() - 1);
        }
        return addr;
    }

    /** 零分配解析纯 IPv4 字面量，成功返回无符号 32 位值（存于 long 低 32 位），失败返回 -1。 */
    static long parseIpv4OrMinusOne(String text) {
        int len = text.length();
        if (len < 7 || len > 15) {
            return -1L;
        }
        long result = 0L;
        int octet = 0;
        int digits = 0;
        int dots = 0;
        for (int i = 0; i < len; i++) {
            char ch = text.charAt(i);
            if (ch == '.') {
                if (digits == 0 || dots == 3) {
                    return -1L;
                }
                result = (result << 8) | octet;
                octet = 0;
                digits = 0;
                dots++;
            } else if (ch >= '0' && ch <= '9') {
                if (digits > 0 && octet == 0) {
                    return -1L;
                }
                octet = octet * 10 + (ch - '0');
                if (octet > 255) {
                    return -1L;
                }
                digits++;
            } else {
                return -1L;
            }
        }
        if (dots != 3 || digits == 0) {
            return -1L;
        }
        return (result << 8) | octet;
    }

    /** 严格解析 IPv6 字面量（支持 :: 压缩与末尾嵌入 IPv4），零 DNS 解析，失败返回 null。 */
    static byte[] parseIpv6OrNull(String text) {
        int len = text.length();
        if (len < 2 || len > 45) {
            return null;
        }
        int[] head = new int[8];
        int[] tail = new int[8];
        int headCount = 0;
        int tailCount = 0;
        boolean seenCompress = false;
        int index = 0;
        if (text.charAt(0) == ':') {
            if (text.charAt(1) != ':') {
                return null;
            }
            seenCompress = true;
            index = 2;
        }
        while (index < len) {
            int colon = text.indexOf(':', index);
            int end = colon < 0 ? len : colon;
            if (end == index) {
                return null;
            }
            String token = text.substring(index, end);
            if (token.indexOf('.') >= 0) {
                if (colon >= 0) {
                    return null;
                }
                long v4 = parseIpv4OrMinusOne(token);
                if (v4 < 0) {
                    return null;
                }
                int hi = (int) ((v4 >>> 16) & 0xFFFFL);
                int lo = (int) (v4 & 0xFFFFL);
                if (!appendGroup(seenCompress, head, tail, headCount, tailCount, hi)) {
                    return null;
                }
                if (seenCompress) {
                    tailCount++;
                } else {
                    headCount++;
                }
                if (!appendGroup(seenCompress, head, tail, headCount, tailCount, lo)) {
                    return null;
                }
                if (seenCompress) {
                    tailCount++;
                } else {
                    headCount++;
                }
                index = len;
                break;
            }
            int group = parseHexGroup(token);
            if (group < 0) {
                return null;
            }
            if (!appendGroup(seenCompress, head, tail, headCount, tailCount, group)) {
                return null;
            }
            if (seenCompress) {
                tailCount++;
            } else {
                headCount++;
            }
            if (colon < 0) {
                break;
            }
            index = colon + 1;
            if (index == len) {
                return null;
            }
            if (text.charAt(index) == ':') {
                if (seenCompress) {
                    return null;
                }
                seenCompress = true;
                index++;
            }
        }
        if (seenCompress ? (headCount + tailCount >= 8) : (headCount != 8)) {
            return null;
        }
        byte[] bytes = new byte[IPV6_BYTES];
        for (int i = 0; i < headCount; i++) {
            bytes[i * 2] = (byte) (head[i] >>> 8);
            bytes[i * 2 + 1] = (byte) head[i];
        }
        int tailOffset = 8 - tailCount;
        for (int i = 0; i < tailCount; i++) {
            int pos = (tailOffset + i) * 2;
            bytes[pos] = (byte) (tail[i] >>> 8);
            bytes[pos + 1] = (byte) tail[i];
        }
        return bytes;
    }

    private static boolean appendGroup(
            boolean seenCompress,
            int[] head,
            int[] tail,
            int headCount,
            int tailCount,
            int value) {
        if (headCount + tailCount >= 8) {
            return false;
        }
        if (seenCompress) {
            tail[tailCount] = value;
        } else {
            head[headCount] = value;
        }
        return true;
    }

    private static int parseHexGroup(String token) {
        int len = token.length();
        if (len == 0 || len > 4) {
            return -1;
        }
        int value = 0;
        for (int i = 0; i < len; i++) {
            int digit = Character.digit(token.charAt(i), 16);
            if (digit < 0) {
                return -1;
            }
            value = (value << 4) | digit;
        }
        return value;
    }

    private static boolean isIpv4Mapped(byte[] v6) {
        for (int i = 0; i < 10; i++) {
            if (v6[i] != 0) {
                return false;
            }
        }
        return (v6[10] & 0xFF) == 0xFF && (v6[11] & 0xFF) == 0xFF;
    }

    private static int extractMappedIpv4(byte[] v6) {
        return ((v6[12] & 0xFF) << 24)
                | ((v6[13] & 0xFF) << 16)
                | ((v6[14] & 0xFF) << 8)
                | (v6[15] & 0xFF);
    }

    /** 预编译 IPv6 CIDR：保存掩码后 16 字节网络前缀与完整字节数/余位掩码。 */
    private static final class Ipv6Cidr {

        private final byte[] network;
        private final int fullBytes;
        private final int remainderMask;

        private Ipv6Cidr(byte[] network, int fullBytes, int remainderMask) {
            this.network = network;
            this.fullBytes = fullBytes;
            this.remainderMask = remainderMask;
        }

        static Ipv6Cidr of(byte[] address, int prefixLength) {
            int full = prefixLength / 8;
            int remBits = prefixLength % 8;
            int remMask = remBits == 0 ? 0 : (0xFF << (8 - remBits)) & 0xFF;
            byte[] masked = new byte[IPV6_BYTES];
            System.arraycopy(address, 0, masked, 0, full);
            if (remMask != 0) {
                masked[full] = (byte) (address[full] & remMask);
            }
            return new Ipv6Cidr(masked, full, remMask);
        }

        boolean matches(byte[] candidate) {
            for (int i = 0; i < fullBytes; i++) {
                if (candidate[i] != network[i]) {
                    return false;
                }
            }
            if (remainderMask != 0) {
                return (candidate[fullBytes] & remainderMask) == (network[fullBytes] & 0xFF);
            }
            return true;
        }
    }
}
