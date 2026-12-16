package com.rover.gateway.core.proxy;

import com.rover.common.constants.HttpConstants;
import com.rover.common.json.JsonCodec;
import com.rover.common.spi.plugin.ResponseHeaderOp;
import com.rover.gateway.core.filter.GatewayRequestContext;
import com.rover.gateway.core.trace.W3cTraceContext;
import io.netty.buffer.Unpooled;
import io.netty.channel.ChannelHandlerContext;
import io.netty.channel.EventLoop;
import io.netty.handler.codec.http.DefaultFullHttpResponse;
import io.netty.handler.codec.http.DefaultHttpHeaders;
import io.netty.handler.codec.http.DefaultHttpRequest;
import io.netty.handler.codec.http.DefaultHttpResponse;
import io.netty.handler.codec.http.FullHttpResponse;
import io.netty.handler.codec.http.HttpHeaderNames;
import io.netty.handler.codec.http.HttpHeaders;
import io.netty.handler.codec.http.HttpMethod;
import io.netty.handler.codec.http.HttpRequest;
import io.netty.handler.codec.http.HttpResponse;
import io.netty.handler.codec.http.HttpResponseStatus;
import io.netty.handler.codec.http.HttpUtil;
import io.netty.handler.codec.http.HttpVersion;
import io.netty.util.AttributeKey;
import java.net.InetSocketAddress;
import java.net.URI;
import java.net.http.HttpResponse.ResponseInfo;
import java.nio.charset.StandardCharsets;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * 代理客户端共用的请求/响应头过滤、转发头重写、错误回写与 EventLoop 调度工具。
 */
public final class ProxyHeaderSupport {

    static final AttributeKey<Integer> RESPONSE_STATUS = AttributeKey.valueOf("rover.proxy.responseStatus");
    static final AttributeKey<Boolean> RESPONSE_STARTED = AttributeKey.valueOf("rover.proxy.responseStarted");

    private static final String EVENT_STREAM_MEDIA_TYPE = "text/event-stream";
    private static final int DEFAULT_HTTP_PORT = 80;

    private ProxyHeaderSupport() {
    }

    /** 复制可透传请求头，并补齐 Host、长度和转发链路信息（Netty 出站）。 */
    static DefaultHttpRequest buildOutboundRequest(
            ChannelHandlerContext clientCtx,
            HttpRequest inbound,
            URI uri,
            int port) {
        return buildOutboundRequest(clientCtx, inbound, uri, port, null);
    }

    /** 复制可透传请求头，并补齐 Host、长度、转发链路信息与 W3C traceparent（Netty 出站）。 */
    public static DefaultHttpRequest buildOutboundRequest(
            ChannelHandlerContext clientCtx,
            HttpRequest inbound,
            URI uri,
            int port,
            GatewayRequestContext requestContext) {
        DefaultHttpRequest outbound = new DefaultHttpRequest(
                HttpVersion.HTTP_1_1,
                inbound.method(),
                requestUri(uri));
        for (Map.Entry<String, String> header : inbound.headers()) {
            String name = header.getKey();
            if (HopByHopHeaders.isHopByHop(name)
                    || HopByHopHeaders.isManagedForward(name)
                    || (requestContext != null && isW3cTraceHeader(name))) {
                continue;
            }
            outbound.headers().add(name, header.getValue());
        }
        addForwardedHeaders(clientCtx, inbound, outbound);
        applyW3cTraceHeaders(requestContext, outbound);
        outbound.headers().set(HttpHeaderNames.HOST, hostHeader(uri.getHost(), port));
        String contentLength = inbound.headers().get(HttpHeaderNames.CONTENT_LENGTH);
        if (contentLength != null) {
            outbound.headers().set(HttpHeaderNames.CONTENT_LENGTH, contentLength);
        } else if (inbound.headers().contains(HttpHeaderNames.TRANSFER_ENCODING)) {
            HttpUtil.setTransferEncodingChunked(outbound, true);
        } else {
            outbound.headers().setInt(HttpHeaderNames.CONTENT_LENGTH, 0);
        }
        HttpUtil.setKeepAlive(outbound, true);
        return outbound;
    }

    /** 复制业务头并写入转发链路头（JDK HttpClient 出站）。 */
    static void copyRequestHeadersToJdk(
            ChannelHandlerContext clientCtx,
            HttpRequest inbound,
            java.net.http.HttpRequest.Builder builder) {
        copyRequestHeadersToJdk(clientCtx, inbound, builder, null);
    }

    /** 复制业务头、写入转发链路头并传播 W3C traceparent（JDK HttpClient 出站）。 */
    public static void copyRequestHeadersToJdk(
            ChannelHandlerContext clientCtx,
            HttpRequest inbound,
            java.net.http.HttpRequest.Builder builder,
            GatewayRequestContext requestContext) {
        for (Map.Entry<String, String> header : inbound.headers()) {
            String name = header.getKey();
            if (HopByHopHeaders.isHopByHop(name)
                    || HopByHopHeaders.isManagedForward(name)
                    || (requestContext != null && isW3cTraceHeader(name))) {
                continue;
            }
            builder.header(name, header.getValue());
        }
        builder.setHeader(HttpConstants.REQUEST_ID_HEADER, resolveRequestId(inbound));
        builder.setHeader(HttpConstants.FORWARDED_PROTO_HEADER, HttpConstants.SCHEME_HTTP);
        String host = inbound.headers().get(HttpHeaderNames.HOST);
        if (host != null && !host.isBlank()) {
            builder.setHeader(HttpConstants.FORWARDED_HOST_HEADER, host);
        }
        String clientIp = clientIp(clientCtx);
        if (clientIp != null && !clientIp.isBlank()) {
            // 未配置可信代理链时丢弃客户端自带 XFF，只写直连地址，避免后端信任伪造首段。
            builder.setHeader(HttpConstants.FORWARDED_FOR_HEADER, clientIp);
        }
        applyW3cTraceHeaders(requestContext, builder);
    }

    /** 过滤 WebSocket 握手头：剔除 hop-by-hop 与 sec-websocket-* 协议自管头。 */
    static HttpHeaders copyWebSocketHandshakeHeaders(HttpHeaders source) {
        HttpHeaders copy = new DefaultHttpHeaders();
        for (Map.Entry<String, String> header : source) {
            String name = header.getKey();
            if (name.equalsIgnoreCase(HttpHeaderNames.HOST.toString())
                    || name.equalsIgnoreCase(HttpHeaderNames.CONNECTION.toString())
                    || name.equalsIgnoreCase(HttpHeaderNames.UPGRADE.toString())
                    || name.equalsIgnoreCase(HttpHeaderNames.CONTENT_LENGTH.toString())
                    || name.equalsIgnoreCase(HttpHeaderNames.TRANSFER_ENCODING.toString())
                    || name.toLowerCase(Locale.ROOT).startsWith("sec-websocket-")) {
                continue;
            }
            copy.add(name, header.getValue());
        }
        return copy;
    }

    /** 透传 Netty 上游响应头，并标记客户端响应已经开始。 */
    static void writeNettyResponseHeaders(ChannelHandlerContext ctx, HttpResponse upstream, boolean eventStream) {
        writeNettyResponseHeaders(ctx, upstream, eventStream, List.of());
    }

    /** 透传 Netty 上游响应头，在刷回客户端前按序应用插件登记的响应头改写操作。 */
    static void writeNettyResponseHeaders(
            ChannelHandlerContext ctx,
            HttpResponse upstream,
            boolean eventStream,
            List<ResponseHeaderOp> responseHeaderOps) {
        DefaultHttpResponse response = new DefaultHttpResponse(HttpVersion.HTTP_1_1, upstream.status());
        for (Map.Entry<String, String> header : upstream.headers()) {
            if (!HopByHopHeaders.isHopByHop(header.getKey())) {
                response.headers().add(header.getKey(), header.getValue());
            }
        }
        applyResponseHeaderOps(response.headers(), responseHeaderOps);
        if (eventStream) {
            // 网关可以提前排空 SSE，用最后一个 chunk 结束，不能承诺上游原本的完整长度。
            HttpUtil.setTransferEncodingChunked(response, true);
        } else {
            String contentLength = upstream.headers().get(HttpHeaderNames.CONTENT_LENGTH);
            if (contentLength != null) {
                response.headers().set(HttpHeaderNames.CONTENT_LENGTH, contentLength);
            }
        }
        markResponseStarted(ctx, upstream.status().code());
        // 头先入队，等 body / LastHttpContent 再 flush，小包少一次 syscall。
        writeOnEventLoop(ctx, response, eventStream);
    }

    /** 写出 JDK 上游响应状态行与头；Content-Length 单独透传，其余 hop-by-hop 丢掉。 */
    static void writeJdkResponseHeaders(ChannelHandlerContext ctx, ResponseInfo info) {
        writeJdkResponseHeaders(ctx, info, List.of());
    }

    /** 写出 JDK 上游响应状态行与头，并在刷回客户端前应用插件登记的响应头改写操作。 */
    static void writeJdkResponseHeaders(
            ChannelHandlerContext ctx,
            ResponseInfo info,
            List<ResponseHeaderOp> responseHeaderOps) {
        HttpResponse response = new DefaultHttpResponse(
                HttpVersion.HTTP_1_1,
                HttpResponseStatus.valueOf(info.statusCode()));
        info.headers().map().forEach((name, values) -> {
            if (!HopByHopHeaders.isHopByHop(name)) {
                response.headers().set(name, values);
            }
        });
        applyResponseHeaderOps(response.headers(), responseHeaderOps);
        // 上游有明确长度就带上，编码器走定长；没有则后续 HttpContent 由编码器做 chunked。
        List<String> contentLength = info.headers().allValues("content-length");
        if (!contentLength.isEmpty()) {
            response.headers().set(HttpHeaderNames.CONTENT_LENGTH, contentLength.get(0));
        }
        markResponseStarted(ctx, info.statusCode());
        ctx.writeAndFlush(response);
    }

    /**
     * 按序应用插件登记的响应头改写操作；空列表零开销直接返回。
     * 严格跳过 hop-by-hop / 帧定界头（如 Transfer-Encoding、Content-Length），防止破坏 HTTP 帧结构。
     */
    static void applyResponseHeaderOps(HttpHeaders headers, List<ResponseHeaderOp> ops) {
        if (ops == null || ops.isEmpty()) {
            return;
        }
        for (int i = 0; i < ops.size(); i++) {
            ResponseHeaderOp op = ops.get(i);
            if (op == null || HopByHopHeaders.isHopByHop(op.name())) {
                continue;
            }
            switch (op.action()) {
                case SET -> headers.set(op.name(), op.value());
                case ADD -> headers.add(op.name(), op.value());
                case REMOVE -> headers.remove(op.name());
            }
        }
    }

    /** 若插件改写了请求 URI，保留原目标 URL 的 scheme/authority，替换为改写后的路径与 query；否则原样零分配返回。 */
    static String resolveTargetUrl(String targetUrl, String rewrittenRequestUri) {
        if (rewrittenRequestUri == null || rewrittenRequestUri.isBlank() || targetUrl == null || targetUrl.isBlank()) {
            return targetUrl;
        }
        URI base = URI.create(targetUrl);
        if (base.getScheme() == null || base.getRawAuthority() == null) {
            return targetUrl;
        }
        String normalizedUri = rewrittenRequestUri.startsWith("/")
                ? rewrittenRequestUri
                : "/" + rewrittenRequestUri;
        return base.getScheme() + "://" + base.getRawAuthority() + normalizedUri;
    }

    /** 代理失败时向客户端回写统一 JSON 错误；目标 URL 只写服务端脱敏日志，不回显给调用方。 */
    static void writeProxyError(ChannelHandlerContext ctx, HttpResponseStatus status, String message) {
        Map<String, Object> error = new LinkedHashMap<>();
        error.put("code", status.code());
        error.put("message", message);
        byte[] body = JsonCodec.toJson(error).getBytes(StandardCharsets.UTF_8);
        FullHttpResponse response = new DefaultFullHttpResponse(
                HttpVersion.HTTP_1_1,
                status,
                Unpooled.wrappedBuffer(body));
        response.headers().set(HttpHeaderNames.CONTENT_TYPE, HttpConstants.MEDIA_TYPE_JSON_UTF8);
        response.headers().setInt(HttpHeaderNames.CONTENT_LENGTH, body.length);
        writeOnEventLoop(ctx, response, true);
    }

    /**
     * 长连接被网关自己拒绝（总量满 503 / 单 IP 超限或建连过快 429）：
     * 带随机抖动的 Retry-After，供支持该响应头的客户端安排重连；实际重试由客户端实现。
     */
    static void writeStreamRejection(ChannelHandlerContext ctx, HttpResponseStatus status, String message,
                                     long retryAfterSeconds) {
        byte[] body = JsonCodec.toJson(Map.of("code", status.code(), "message", message))
                .getBytes(StandardCharsets.UTF_8);
        FullHttpResponse response = new DefaultFullHttpResponse(
                HttpVersion.HTTP_1_1,
                status,
                Unpooled.wrappedBuffer(body));
        response.headers().set(HttpHeaderNames.CONTENT_TYPE, HttpConstants.MEDIA_TYPE_JSON_UTF8);
        response.headers().setInt(HttpHeaderNames.CONTENT_LENGTH, body.length);
        response.headers().set(HttpHeaderNames.RETRY_AFTER, Long.toString(retryAfterSeconds));
        writeOnEventLoop(ctx, response, true);
    }

    /** 准入被拒的状态码：单 IP 超限 / 建连过快 429，其余 503。 */
    static HttpResponseStatus rejectionStatus(StreamAdmission.Verdict verdict) {
        return verdict == StreamAdmission.Verdict.ADMITTED
                ? HttpResponseStatus.SERVICE_UNAVAILABLE
                : HttpResponseStatus.TOO_MANY_REQUESTS;
    }

    static String rejectionMessage(StreamAdmission.Verdict verdict) {
        return switch (verdict) {
            case IP_LIMIT -> "Too many concurrent streams from this client";
            case RATE_LIMIT -> "Stream connections are being created too fast";
            case ADMITTED -> "Stream limit reached";
        };
    }

    /** Accept 头声明要事件流：可以在碰上游之前就拒绝，重连风暴不会放大成对后端的请求风暴。 */
    static boolean wantsEventStream(HttpRequest request) {
        String accept = request.headers().get(HttpHeaderNames.ACCEPT);
        return accept != null && accept.toLowerCase(Locale.ROOT).contains(EVENT_STREAM_MEDIA_TYPE);
    }

    /** 判断上游响应是否为 SSE 事件流。 */
    static boolean isEventStream(HttpRequest request, HttpResponse response) {
        int status = response.status().code();
        if (HttpMethod.HEAD.equals(request.method())
                || status < 200 || status == 204 || status == 205 || status == 304) {
            return false;
        }
        String contentType = response.headers().get(HttpHeaderNames.CONTENT_TYPE);
        if (contentType == null) {
            return false;
        }
        int semicolon = contentType.indexOf(';');
        String mediaType = semicolon < 0 ? contentType : contentType.substring(0, semicolon);
        return EVENT_STREAM_MEDIA_TYPE.equalsIgnoreCase(mediaType.trim());
    }

    static boolean hasToken(String value, String expected) {
        if (value == null) {
            return false;
        }
        for (String token : value.split(",")) {
            if (expected.equalsIgnoreCase(token.trim())) {
                return true;
            }
        }
        return false;
    }

    static void markResponseStarted(ChannelHandlerContext ctx, int statusCode) {
        ctx.channel().attr(RESPONSE_STATUS).set(statusCode);
        ctx.channel().attr(RESPONSE_STARTED).set(Boolean.TRUE);
    }

    static boolean isResponseStarted(ChannelHandlerContext ctx) {
        return Boolean.TRUE.equals(ctx.channel().attr(RESPONSE_STARTED).get());
    }

    static Integer responseStatus(ChannelHandlerContext ctx) {
        return ctx.channel().attr(RESPONSE_STATUS).get();
    }

    /** 取走并清除“响应头已写入”标记。 */
    static boolean clearResponseStarted(ChannelHandlerContext ctx) {
        ctx.channel().attr(RESPONSE_STATUS).set(null);
        Boolean started = ctx.channel().attr(RESPONSE_STARTED).getAndSet(null);
        return Boolean.TRUE.equals(started);
    }

    /** 始终切回客户端 Channel 所属 EventLoop 执行写操作。 */
    static void writeOnEventLoop(ChannelHandlerContext ctx, Object msg, boolean flush) {
        EventLoop loop = ctx.channel().eventLoop();
        if (loop == null || loop.inEventLoop()) {
            if (flush) {
                ctx.writeAndFlush(msg);
            } else {
                ctx.write(msg);
            }
            return;
        }
        loop.execute(() -> {
            if (flush) {
                ctx.writeAndFlush(msg);
            } else {
                ctx.write(msg);
            }
        });
    }

    static void runOnEventLoop(ChannelHandlerContext ctx, Runnable task) {
        EventLoop loop = ctx.channel().eventLoop();
        if (loop == null || loop.inEventLoop()) {
            task.run();
        } else {
            loop.execute(task);
        }
    }

    /** 单调时钟计时，纳秒转毫秒，负值夹到 0。 */
    static long elapsedMillis(long startNanos) {
        return Math.max(0, (System.nanoTime() - startNanos) / 1_000_000);
    }

    /** 日志只保留 scheme/host/port/path，去掉 query 与 userInfo。 */
    static String redactTargetUrl(String targetUrl) {
        if (targetUrl == null || targetUrl.isBlank()) {
            return targetUrl;
        }
        try {
            URI uri = URI.create(targetUrl);
            return new URI(
                    uri.getScheme(),
                    null,
                    uri.getHost(),
                    uri.getPort(),
                    uri.getPath(),
                    null,
                    null).toString();
        } catch (Exception ignored) {
            // 非法 URL 仍不能把 query 或 userInfo 原样写入日志，退化为去掉 query 的原字符串。
            int query = targetUrl.indexOf('?');
            return query < 0 ? targetUrl : targetUrl.substring(0, query);
        }
    }

    static String requestUri(URI uri) {
        String path = uri.getRawPath();
        if (path == null || path.isEmpty()) {
            path = "/";
        }
        if (uri.getRawQuery() != null) {
            return path + "?" + uri.getRawQuery();
        }
        return path;
    }

    static String hostHeader(String host, int port) {
        return port == DEFAULT_HTTP_PORT ? host : host + ":" + port;
    }

    static String clientIp(ChannelHandlerContext ctx) {
        if (ctx != null && ctx.channel() != null && ctx.channel().remoteAddress() instanceof InetSocketAddress address) {
            return address.getAddress().getHostAddress();
        }
        return null;
    }

    private static boolean isW3cTraceHeader(String name) {
        return W3cTraceContext.TRACEPARENT_HEADER.equalsIgnoreCase(name)
                || W3cTraceContext.TRACESTATE_HEADER.equalsIgnoreCase(name);
    }

    private static void applyW3cTraceHeaders(GatewayRequestContext requestContext, HttpRequest outbound) {
        if (requestContext == null) {
            return;
        }
        W3cTraceContext traceContext = requestContext.traceContext();
        outbound.headers().set(W3cTraceContext.TRACEPARENT_HEADER, traceContext.outboundTraceparent());
        if (traceContext.traceState() != null) {
            outbound.headers().set(W3cTraceContext.TRACESTATE_HEADER, traceContext.traceState());
        }
    }

    private static void applyW3cTraceHeaders(
            GatewayRequestContext requestContext,
            java.net.http.HttpRequest.Builder builder) {
        if (requestContext == null) {
            return;
        }
        W3cTraceContext traceContext = requestContext.traceContext();
        builder.setHeader(W3cTraceContext.TRACEPARENT_HEADER, traceContext.outboundTraceparent());
        if (traceContext.traceState() != null) {
            builder.setHeader(W3cTraceContext.TRACESTATE_HEADER, traceContext.traceState());
        }
    }

    private static void addForwardedHeaders(
            ChannelHandlerContext clientCtx,
            HttpRequest inbound,
            HttpRequest outbound) {
        outbound.headers().set(HttpConstants.REQUEST_ID_HEADER, resolveRequestId(inbound));
        outbound.headers().set(HttpConstants.FORWARDED_PROTO_HEADER, HttpConstants.SCHEME_HTTP);
        String host = inbound.headers().get(HttpHeaderNames.HOST);
        if (host != null && !host.isBlank()) {
            outbound.headers().set(HttpConstants.FORWARDED_HOST_HEADER, host);
        }
        String clientIp = clientIp(clientCtx);
        if (clientIp != null && !clientIp.isBlank()) {
            outbound.headers().set(HttpConstants.FORWARDED_FOR_HEADER, clientIp);
        }
    }

    private static String resolveRequestId(HttpRequest inbound) {
        String requestId = inbound.headers().get(HttpConstants.REQUEST_ID_HEADER);
        if (requestId == null || requestId.isBlank()) {
            return RequestIds.next();
        }
        return requestId;
    }
}
