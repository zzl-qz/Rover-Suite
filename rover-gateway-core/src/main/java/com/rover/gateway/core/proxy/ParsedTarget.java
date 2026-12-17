package com.rover.gateway.core.proxy;

import java.net.URI;
import java.util.Arrays;

/**
 * 高频出站目标 URL 轻量解析结果。
 *
 * <p>内置两级定长直接映射无锁缓存：
 * <ol>
 *   <li>完整目标 URL 热缓存（有界 2,048 槽）：静态热路径 O(1) 零分配命中，跳过全部切片、校验与端口解析；</li>
 *   <li>权威段 {@code scheme://host[:port]} 缓存（有界 512 槽）：带动态路径/参数（如 {@code /api/users/:id}）的请求
 *       复用已解析的 {@code host/port/tls/hostHeader}，仅切片一次 {@code requestUri}。</li>
 * </ol>
 * 标准 ASCII {@code http://} / {@code https://} 地址走单趟扫描快速路径，避免每请求构造 {@link URI}；
 * 任何特殊形式（IPv6、转义符、fragment、大小写 scheme、userInfo 或非法地址）全部回退到 {@link URI#create(String)}，
 * 保证与原有校验语义 100% 一致。</p>
 */
record ParsedTarget(String host, int port, boolean tls, String requestUri, String hostHeader) {

    static final int URL_CACHE_SIZE = 2048;
    static final int AUTHORITY_CACHE_SIZE = 512;

    private static final int URL_CACHE_MASK = URL_CACHE_SIZE - 1;
    private static final int AUTHORITY_CACHE_MASK = AUTHORITY_CACHE_SIZE - 1;
    private static final int MAX_CACHED_URL_LENGTH = 512;
    private static final int MAX_CACHED_AUTHORITY_LENGTH = 256;
    private static final int DEFAULT_HTTP_PORT = 80;
    private static final int DEFAULT_HTTPS_PORT = 443;
    private static final int MAX_PORT = 65535;
    private static final String HTTP_PREFIX = "http://";
    private static final String HTTPS_PREFIX = "https://";
    private static final boolean[] SAFE_URI_CHARS = buildSafeUriChars();

    private static final UrlCacheEntry[] URL_CACHE = new UrlCacheEntry[URL_CACHE_SIZE];
    private static final ParsedAuthority[] AUTHORITY_CACHE = new ParsedAuthority[AUTHORITY_CACHE_SIZE];

    static ParsedTarget parse(String targetUrl) {
        if (targetUrl == null) {
            throw new NullPointerException("targetUrl must not be null");
        }
        int urlSlot = mixHash(targetUrl.hashCode()) & URL_CACHE_MASK;
        UrlCacheEntry cached = URL_CACHE[urlSlot];
        if (cached != null && (cached.url == targetUrl || cached.url.equals(targetUrl))) {
            return cached.target;
        }
        ParsedTarget fast = tryFastParse(targetUrl);
        ParsedTarget parsed = fast != null ? fast : parseWithUri(targetUrl);
        if (targetUrl.length() <= MAX_CACHED_URL_LENGTH) {
            URL_CACHE[urlSlot] = new UrlCacheEntry(targetUrl, parsed);
        }
        return parsed;
    }

    static void clearCachesForTest() {
        Arrays.fill(URL_CACHE, null);
        Arrays.fill(AUTHORITY_CACHE, null);
    }

    static int cachedUrlCountForTest() {
        int count = 0;
        for (UrlCacheEntry entry : URL_CACHE) {
            if (entry != null) {
                count++;
            }
        }
        return count;
    }

    static int cachedAuthorityCountForTest() {
        int count = 0;
        for (ParsedAuthority entry : AUTHORITY_CACHE) {
            if (entry != null) {
                count++;
            }
        }
        return count;
    }

    private static ParsedTarget tryFastParse(String url) {
        boolean tls;
        int authorityStart;
        if (url.startsWith(HTTP_PREFIX)) {
            tls = false;
            authorityStart = HTTP_PREFIX.length();
        } else if (url.startsWith(HTTPS_PREFIX)) {
            tls = true;
            authorityStart = HTTPS_PREFIX.length();
        } else {
            return null;
        }

        int len = url.length();
        int authorityEnd = authorityStart;
        int authHash = tls ? 1 : 0;
        while (authorityEnd < len) {
            char c = url.charAt(authorityEnd);
            if (c == '/' || c == '?') {
                break;
            }
            authHash = 31 * authHash + c;
            authorityEnd++;
        }

        int authSlot = mixHash(authHash) & AUTHORITY_CACHE_MASK;
        ParsedAuthority cachedAuthority = AUTHORITY_CACHE[authSlot];
        if (cachedAuthority != null
                && cachedAuthority.prefix.length() == authorityEnd
                && url.regionMatches(0, cachedAuthority.prefix, 0, authorityEnd)) {
            if (!isValidSimplePathAndQuery(url, authorityEnd, len)) {
                return null;
            }
            String requestUri = resolveRequestUri(url, authorityEnd, len);
            return new ParsedTarget(
                    cachedAuthority.host,
                    cachedAuthority.port,
                    cachedAuthority.tls,
                    requestUri,
                    cachedAuthority.hostHeader);
        }

        int colon = -1;
        for (int i = authorityStart; i < authorityEnd; i++) {
            char c = url.charAt(i);
            if (c == ':') {
                if (colon >= 0) {
                    return null;
                }
                colon = i;
            } else if (!isHostChar(c)) {
                return null;
            }
        }

        int hostEnd = colon >= 0 ? colon : authorityEnd;
        if (!isValidSimpleHost(url, authorityStart, hostEnd)) {
            return null;
        }

        int port;
        if (colon >= 0) {
            port = parseStrictPort(url, colon + 1, authorityEnd);
            if (port <= 0) {
                return null;
            }
        } else {
            port = tls ? DEFAULT_HTTPS_PORT : DEFAULT_HTTP_PORT;
        }

        if (!isValidSimplePathAndQuery(url, authorityEnd, len)) {
            return null;
        }

        String host = url.substring(authorityStart, hostEnd);
        String hostHeader = resolveHostHeader(url, authorityStart, authorityEnd, host, port, colon >= 0);
        if (authorityEnd <= MAX_CACHED_AUTHORITY_LENGTH) {
            AUTHORITY_CACHE[authSlot] = new ParsedAuthority(
                    url.substring(0, authorityEnd), host, port, tls, hostHeader);
        }
        String requestUri = resolveRequestUri(url, authorityEnd, len);
        return new ParsedTarget(host, port, tls, requestUri, hostHeader);
    }

    private static String resolveHostHeader(
            String url, int authorityStart, int authorityEnd, String host, int port, boolean hasExplicitPort) {
        if (port == DEFAULT_HTTP_PORT) {
            return host;
        }
        if (hasExplicitPort) {
            return url.substring(authorityStart, authorityEnd);
        }
        return ProxyHeaderSupport.hostHeader(host, port);
    }

    private static String resolveRequestUri(String url, int pathStart, int len) {
        if (pathStart >= len) {
            return "/";
        }
        char first = url.charAt(pathStart);
        if (first == '/' && pathStart + 1 == len) {
            return "/";
        }
        if (first == '?') {
            int queryLen = len - pathStart;
            StringBuilder sb = new StringBuilder(queryLen + 1);
            sb.append('/').append(url, pathStart, len);
            return sb.toString();
        }
        return url.substring(pathStart);
    }

    private static ParsedTarget parseWithUri(String targetUrl) {
        URI uri = URI.create(targetUrl);
        if (uri.getHost() == null || uri.getHost().isBlank()) {
            throw new IllegalArgumentException("missing host");
        }
        if (uri.getScheme() != null
                && !"http".equalsIgnoreCase(uri.getScheme())
                && !"https".equalsIgnoreCase(uri.getScheme())) {
            throw new IllegalArgumentException("targetUrl 只支持 http/https: " + targetUrl);
        }
        boolean tls = "https".equalsIgnoreCase(uri.getScheme());
        int port = uri.getPort() > 0 ? uri.getPort() : (tls ? DEFAULT_HTTPS_PORT : DEFAULT_HTTP_PORT);
        String host = uri.getHost();
        return new ParsedTarget(
                host,
                port,
                tls,
                ProxyHeaderSupport.requestUri(uri),
                ProxyHeaderSupport.hostHeader(host, port));
    }

    private static boolean isHostChar(char c) {
        return (c >= 'a' && c <= 'z')
                || (c >= 'A' && c <= 'Z')
                || (c >= '0' && c <= '9')
                || c == '.'
                || c == '-';
    }

    private static boolean isValidSimpleHost(String url, int start, int end) {
        if (start >= end) {
            return false;
        }
        if (isValidIpv4(url, start, end)) {
            return true;
        }
        // RFC 2396 / java.net.URI 域名规则：每段非空、首尾为字母或数字，末段必须以字母开头。
        int labelStart = start;
        int lastLabelStart = start;
        for (int i = start; i < end; i++) {
            char c = url.charAt(i);
            if (c == '.') {
                if (i == labelStart || url.charAt(i - 1) == '-') {
                    return false;
                }
                labelStart = i + 1;
                lastLabelStart = labelStart;
            } else if (i == labelStart && c == '-') {
                return false;
            }
        }
        if (labelStart >= end || url.charAt(end - 1) == '-') {
            return false;
        }
        char lastLabelFirst = url.charAt(lastLabelStart);
        return (lastLabelFirst >= 'a' && lastLabelFirst <= 'z')
                || (lastLabelFirst >= 'A' && lastLabelFirst <= 'Z');
    }

    private static boolean isValidIpv4(String url, int start, int end) {
        int octets = 0;
        int value = 0;
        int digits = 0;
        for (int i = start; i < end; i++) {
            char c = url.charAt(i);
            if (c == '.') {
                if (digits == 0 || octets == 3) {
                    return false;
                }
                octets++;
                value = 0;
                digits = 0;
            } else if (c >= '0' && c <= '9') {
                if (digits == 3 || (digits == 1 && value == 0)) {
                    return false;
                }
                value = value * 10 + (c - '0');
                if (value > 255) {
                    return false;
                }
                digits++;
            } else {
                return false;
            }
        }
        return octets == 3 && digits > 0;
    }

    private static int parseStrictPort(String url, int start, int end) {
        int digits = end - start;
        if (digits <= 0 || digits > 5) {
            return -1;
        }
        if (url.charAt(start) == '0') {
            return -1;
        }
        int port = 0;
        for (int i = start; i < end; i++) {
            char c = url.charAt(i);
            if (c < '0' || c > '9') {
                return -1;
            }
            port = port * 10 + (c - '0');
        }
        return port <= MAX_PORT ? port : -1;
    }

    private static boolean isValidSimplePathAndQuery(String url, int start, int end) {
        for (int i = start; i < end; i++) {
            char c = url.charAt(i);
            if (!isSafeUriChar(c)) {
                return false;
            }
        }
        return true;
    }

    private static boolean isSafeUriChar(char c) {
        return c < SAFE_URI_CHARS.length && SAFE_URI_CHARS[c];
    }

    private static boolean[] buildSafeUriChars() {
        boolean[] table = new boolean[128];
        for (char c = 'a'; c <= 'z'; c++) {
            table[c] = true;
        }
        for (char c = 'A'; c <= 'Z'; c++) {
            table[c] = true;
        }
        for (char c = '0'; c <= '9'; c++) {
            table[c] = true;
        }
        String extra = "/?&=-._~:@!$'()*+,;";
        for (int i = 0; i < extra.length(); i++) {
            table[extra.charAt(i)] = true;
        }
        return table;
    }

    private static int mixHash(int h) {
        return h ^ (h >>> 16);
    }

    private record UrlCacheEntry(String url, ParsedTarget target) {
    }

    private record ParsedAuthority(String prefix, String host, int port, boolean tls, String hostHeader) {
    }
}
