package com.rover.gateway.core.server;

import com.rover.common.constants.HttpConstants;
import com.rover.common.config.ConfigValues;
import io.netty.buffer.Unpooled;
import io.netty.channel.ChannelDuplexHandler;
import io.netty.channel.ChannelFutureListener;
import io.netty.channel.ChannelHandlerContext;
import io.netty.channel.ChannelPromise;
import io.netty.handler.codec.http.DefaultFullHttpResponse;
import io.netty.handler.codec.http.FullHttpResponse;
import io.netty.handler.codec.http.HttpContent;
import io.netty.handler.codec.http.HttpHeaderNames;
import io.netty.handler.codec.http.HttpMethod;
import io.netty.handler.codec.http.HttpRequest;
import io.netty.handler.codec.http.HttpResponse;
import io.netty.handler.codec.http.HttpResponseStatus;
import io.netty.handler.codec.http.HttpVersion;
import io.netty.handler.codec.http.LastHttpContent;
import io.netty.util.ReferenceCountUtil;
import java.nio.charset.StandardCharsets;
import lombok.extern.slf4j.Slf4j;

/**
 * Author: Daylight
 * Description: Netty 层 CORS 处理器：预检 OPTIONS 直接 204 应答，其余跨域请求放行并在
 *              响应写回时注入跨域头，位于业务过滤器链之前，保证 404/500/管理口等所有响应都带 CORS 头
 */
@Slf4j
public class CorsHandler extends ChannelDuplexHandler {

    private static final String SCHEME_DELIMITER = "://";
    private static final int DECIMAL_RADIX = 10;
    private static final int MAX_PORT_NUMBER = 65_535;

    private final CorsSettings settings;
    /** 连接级实例字段：当前请求已放行的 Origin，避免每请求扫描 channel.attr。 */
    private String allowedOrigin;
    /** 预检/403 已经回了，后面的 body chunk 直接丢掉。 */
    private boolean drainBody;

    public CorsHandler(CorsSettings settings) {
        this.settings = settings;
    }

    @Override
    public void channelRead(ChannelHandlerContext ctx, Object msg) {
        // 未开启跨域处理直接交给下一个handler
        if (!settings.isEnabled()) {
            ctx.fireChannelRead(msg);
            return;
        }
        if (msg instanceof HttpContent content) {
            // 预检/403 已经回了，后面的 body chunk 直接丢掉
            if (drainBody) {
                boolean last = content instanceof LastHttpContent;
                content.release();
                if (last) {
                    drainBody = false;
                }
                return;
            }
            // 正常请求体 chunk，继续交给下一个 handler
            ctx.fireChannelRead(msg);
            return;
        }
        if (!(msg instanceof HttpRequest request)) {
            ctx.fireChannelRead(msg);
            return;
        }

        String origin = request.headers().get(HttpHeaderNames.ORIGIN);
        // 同源请求（无 Origin 头，或 Origin 与 Host 一致）：原样放行，不做跨域处理
        if (origin == null || origin.isBlank() || isSameOrigin(request, origin)) {
            ctx.fireChannelRead(msg);
            return;
        }

        // 判断origin是否允许跨域
        String resolvedOrigin = settings.resolveAllowedOrigin(origin);
        if (resolvedOrigin == null) {
            drainBody = true;
            ReferenceCountUtil.release(msg);
            writeCorsError(ctx, "Origin not allowed: " + origin);
            return;
        }
        // 凭证模式下浏览器不接受 *，回显具体 Origin
        if ("*".equals(resolvedOrigin) && settings.isCredentials()) {
            resolvedOrigin = origin;
        }

        // 预检请求（OPTIONS + Access-Control-Request-Method）：网关直接应答，不进业务链
        if (HttpMethod.OPTIONS.equals(request.method())
                && request.headers().contains(HttpHeaderNames.ACCESS_CONTROL_REQUEST_METHOD)) {
            String requestedHeaders = request.headers()
                    .get(HttpHeaderNames.ACCESS_CONTROL_REQUEST_HEADERS);
            drainBody = true;
            ReferenceCountUtil.release(msg);
            writePreflightResponse(ctx, resolvedOrigin, requestedHeaders);
            return;
        }

        // 真实跨域请求：记录允许的 Origin，放行业务链(入站塞入)
        this.allowedOrigin = resolvedOrigin;
        ctx.fireChannelRead(msg);
    }

    @Override
    public void write(ChannelHandlerContext ctx, Object msg, ChannelPromise promise) {
        if (!settings.isEnabled()) {
            ctx.write(msg, promise);
            return;
        }
        // 代理已改为 HttpResponse + HttpContent 流式回写；FullHttpResponse 仍覆盖错误/预检等整包路径。
        if (msg instanceof HttpResponse response) {
            String originToApply = this.allowedOrigin;
            if (originToApply != null) {
                this.allowedOrigin = null;
                response.headers().set(HttpHeaderNames.ACCESS_CONTROL_ALLOW_ORIGIN, originToApply);
                response.headers().add(HttpHeaderNames.VARY, HttpHeaderNames.ORIGIN);
                if (settings.isCredentials()) {
                    response.headers().set(
                            HttpHeaderNames.ACCESS_CONTROL_ALLOW_CREDENTIALS, ConfigValues.TRUE);
                }
            }
        }
        ctx.write(msg, promise);
    }

    /** 判断 Origin 是否与当前请求的 Host 同源（零分配扫描，避免 new URI）。 */
    static boolean isSameOrigin(HttpRequest request, String origin) {
        String host = request.headers().get(HttpHeaderNames.HOST);
        if (host == null || host.isBlank()) {
            return false;
        }
        return isSameOrigin(host, origin);
    }

    static boolean isSameOrigin(String host, String origin) {
        int schemeEnd = origin.indexOf(SCHEME_DELIMITER);
        if (schemeEnd <= 0 || !isValidScheme(origin, schemeEnd)) {
            return false;
        }
        int originDefaultPort = isHttpsScheme(origin, schemeEnd)
                ? HttpConstants.DEFAULT_HTTPS_PORT
                : HttpConstants.DEFAULT_HTTP_PORT;
        int authStart = schemeEnd + SCHEME_DELIMITER.length();
        int authEnd = findAuthorityEnd(origin, authStart);
        int at = indexOfChar(origin, '@', authStart, authEnd);
        if (at >= 0) {
            authStart = at + 1;
        }
        if (authStart >= authEnd) {
            return false;
        }

        int originHostEnd;
        int originPort;
        if (origin.charAt(authStart) == '[') {
            int close = indexOfChar(origin, ']', authStart + 1, authEnd);
            if (close < 0) {
                return false;
            }
            originHostEnd = close + 1;
            if (originHostEnd < authEnd) {
                if (origin.charAt(originHostEnd) != ':') {
                    return false;
                }
                originPort = parseStrictPort(origin, originHostEnd + 1, authEnd);
                if (originPort < 0) {
                    return false;
                }
            } else {
                originPort = originDefaultPort;
            }
        } else {
            int colon = indexOfChar(origin, ':', authStart, authEnd);
            if (colon >= 0) {
                originHostEnd = colon;
                originPort = parseStrictPort(origin, colon + 1, authEnd);
                if (originPort < 0) {
                    return false;
                }
            } else {
                originHostEnd = authEnd;
                originPort = originDefaultPort;
            }
        }
        int originHostLen = originHostEnd - authStart;
        if (originHostLen <= 0) {
            return false;
        }

        int hostLen = host.length();
        int hostEnd;
        int hostPort;
        if (host.charAt(0) == '[') {
            int close = host.indexOf(']');
            if (close < 0) {
                return false;
            }
            hostEnd = close + 1;
            if (hostEnd < hostLen && host.charAt(hostEnd) == ':') {
                int parsed = parseStrictPort(host, hostEnd + 1, hostLen);
                hostPort = parsed >= 0 ? parsed : HttpConstants.DEFAULT_HTTP_PORT;
            } else {
                hostPort = HttpConstants.DEFAULT_HTTP_PORT;
            }
        } else {
            int colon = host.lastIndexOf(':');
            if (colon > 0) {
                hostEnd = colon;
                int parsed = parseStrictPort(host, colon + 1, hostLen);
                hostPort = parsed >= 0 ? parsed : HttpConstants.DEFAULT_HTTP_PORT;
            } else {
                hostEnd = hostLen;
                hostPort = HttpConstants.DEFAULT_HTTP_PORT;
            }
        }
        return originHostLen == hostEnd
                && originPort == hostPort
                && origin.regionMatches(true, authStart, host, 0, hostEnd);
    }

    private static boolean isValidScheme(String origin, int schemeEnd) {
        char first = origin.charAt(0);
        if (!((first >= 'a' && first <= 'z') || (first >= 'A' && first <= 'Z'))) {
            return false;
        }
        for (int i = 1; i < schemeEnd; i++) {
            char ch = origin.charAt(i);
            boolean valid = (ch >= 'a' && ch <= 'z') || (ch >= 'A' && ch <= 'Z')
                    || (ch >= '0' && ch <= '9') || ch == '+' || ch == '-' || ch == '.';
            if (!valid) {
                return false;
            }
        }
        return true;
    }

    private static boolean isHttpsScheme(String origin, int schemeEnd) {
        return schemeEnd == HttpConstants.SCHEME_HTTPS.length()
                && origin.regionMatches(true, 0, HttpConstants.SCHEME_HTTPS, 0, schemeEnd);
    }

    private static int findAuthorityEnd(String origin, int start) {
        int len = origin.length();
        for (int i = start; i < len; i++) {
            char ch = origin.charAt(i);
            if (ch == '/' || ch == '?' || ch == '#') {
                return i;
            }
        }
        return len;
    }

    private static int indexOfChar(String text, char target, int start, int end) {
        for (int i = start; i < end; i++) {
            if (text.charAt(i) == target) {
                return i;
            }
        }
        return -1;
    }

    private static int parseStrictPort(String text, int start, int end) {
        if (start >= end) {
            return -1;
        }
        int value = 0;
        for (int i = start; i < end; i++) {
            char ch = text.charAt(i);
            if (ch < '0' || ch > '9') {
                return -1;
            }
            value = value * DECIMAL_RADIX + (ch - '0');
            if (value > MAX_PORT_NUMBER) {
                return -1;
            }
        }
        return value;
    }

    /** 预检响应：204 + 允许方法/头/缓存时长。 */
    private void writePreflightResponse(
            ChannelHandlerContext ctx, String allowedOrigin, String requestedHeaders) {
        FullHttpResponse response = new DefaultFullHttpResponse(
                HttpVersion.HTTP_1_1,
                HttpResponseStatus.NO_CONTENT,
                Unpooled.EMPTY_BUFFER);
        response.headers().set(HttpHeaderNames.ACCESS_CONTROL_ALLOW_ORIGIN, allowedOrigin);
        response.headers().set(HttpHeaderNames.ACCESS_CONTROL_ALLOW_METHODS, settings.joinAllowedMethods());
        // 配置为 * 时回显预检请求声明的头，兼容带自定义头的跨域请求
        String allowHeaders = "*".equals(settings.joinAllowedHeaders()) && requestedHeaders != null
                ? requestedHeaders
                : settings.joinAllowedHeaders();
        response.headers().set(HttpHeaderNames.ACCESS_CONTROL_ALLOW_HEADERS, allowHeaders);
        if (settings.isCredentials()) {
            response.headers().set(HttpHeaderNames.ACCESS_CONTROL_ALLOW_CREDENTIALS, ConfigValues.TRUE);
        }
        response.headers().set(HttpHeaderNames.ACCESS_CONTROL_MAX_AGE, settings.getMaxAgeSeconds());
        response.headers().setInt(HttpHeaderNames.CONTENT_LENGTH, 0);
        ctx.writeAndFlush(response).addListener(ChannelFutureListener.CLOSE);
        log.debug("CORS preflight handled, origin={}", allowedOrigin);
    }

    /** 来源不允许时返回 403。 */
    private void writeCorsError(ChannelHandlerContext ctx, String message) {
        byte[] body = message.getBytes(StandardCharsets.UTF_8);
        FullHttpResponse response = new DefaultFullHttpResponse(
                HttpVersion.HTTP_1_1,
                HttpResponseStatus.FORBIDDEN,
                Unpooled.wrappedBuffer(body));
        response.headers().set(HttpHeaderNames.CONTENT_TYPE, HttpConstants.MEDIA_TYPE_TEXT_UTF8);
        response.headers().setInt(HttpHeaderNames.CONTENT_LENGTH, body.length);
        ctx.writeAndFlush(response).addListener(ChannelFutureListener.CLOSE);
    }
}
