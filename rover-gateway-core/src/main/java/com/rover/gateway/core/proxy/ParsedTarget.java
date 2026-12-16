package com.rover.gateway.core.proxy;

import java.net.URI;

/**
 * 高频出站目标 URL 轻量解析结果。
 *
 * <p>标准 ASCII {@code http://} / {@code https://} 地址走单趟扫描快速路径，避免每请求构造 {@link URI}；
 * 任何特殊形式（IPv6、转义符、fragment、大小写 scheme、userInfo 或非法地址）全部回退到 {@link URI#create(String)}，
 * 保证与原有校验语义 100% 一致。</p>
 */
record ParsedTarget(String host, int port, boolean tls, String requestUri, String hostHeader) {

    private static final int DEFAULT_HTTP_PORT = 80;
    private static final int DEFAULT_HTTPS_PORT = 443;
    private static final int MAX_PORT = 65535;
    private static final String HTTP_PREFIX = "http://";
    private static final String HTTPS_PREFIX = "https://";

    static ParsedTarget parse(String targetUrl) {
        ParsedTarget fast = tryFastParse(targetUrl);
        return fast != null ? fast : parseWithUri(targetUrl);
    }

    private static ParsedTarget tryFastParse(String url) {
        if (url == null) {
            return null;
        }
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
        int colon = -1;
        int i = authorityStart;
        for (; i < len; i++) {
            char c = url.charAt(i);
            if (c == '/' || c == '?') {
                break;
            }
            if (c == ':') {
                if (colon >= 0) {
                    return null;
                }
                colon = i;
            } else if (!isHostChar(c)) {
                return null;
            }
        }

        int authorityEnd = i;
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
        if (url.charAt(pathStart) == '?') {
            return "/" + url.substring(pathStart);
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
        if ((c >= 'a' && c <= 'z') || (c >= 'A' && c <= 'Z') || (c >= '0' && c <= '9')) {
            return true;
        }
        return switch (c) {
            case '/', '?', '&', '=', '-', '.', '_', '~', ':', '@', '!', '$', '\'', '(', ')', '*', '+', ',', ';' -> true;
            default -> false;
        };
    }
}
