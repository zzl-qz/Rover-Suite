package com.rover.gateway.core.proxy;

import com.rover.common.constants.HttpConstants;
import com.rover.common.json.JsonCodec;
import com.rover.common.spi.plugin.ResponseHeaderOp;
import com.rover.gateway.core.filter.GatewayRequestContext;
import com.rover.gateway.core.server.GatewayHttpServerHandler;
import com.rover.gateway.core.trace.W3cTraceContext;
import io.netty.buffer.ByteBuf;
import io.netty.buffer.Unpooled;
import io.netty.channel.ChannelHandlerContext;
import io.netty.channel.EventLoop;
import io.netty.handler.codec.http.DefaultFullHttpRequest;
import io.netty.handler.codec.http.DefaultFullHttpResponse;
import io.netty.handler.codec.http.DefaultHttpHeaders;
import io.netty.handler.codec.http.DefaultHttpRequest;
import io.netty.handler.codec.http.DefaultHttpResponse;
import io.netty.handler.codec.http.DefaultLastHttpContent;
import io.netty.handler.codec.http.FullHttpResponse;
import io.netty.handler.codec.http.HttpHeaderNames;
import io.netty.handler.codec.http.HttpHeaders;
import io.netty.handler.codec.http.HttpMethod;
import io.netty.handler.codec.http.HttpRequest;
import io.netty.handler.codec.http.HttpResponse;
import io.netty.handler.codec.http.HttpResponseStatus;
import io.netty.handler.codec.http.HttpUtil;
import io.netty.handler.codec.http.HttpVersion;
import io.netty.handler.codec.http.LastHttpContent;
import io.netty.handler.codec.http2.Http2StreamChannel;
import io.netty.handler.codec.http2.HttpConversionUtil;
import io.netty.util.AsciiString;
import io.netty.util.AttributeKey;
import java.net.InetSocketAddress;
import java.net.SocketAddress;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpResponse.ResponseInfo;
import java.nio.charset.StandardCharsets;
import java.util.Iterator;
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
    private static final int DEFAULT_HTTPS_PORT = 443;
    private static final int INFORMATIONAL_STATUS_BOUNDARY = 200;
    private static final long NANOS_PER_MILLI = 1_000_000L;
    private static final String HTTP2_EXTENSION_HEADER_PREFIX = "x-http2-";
    private static final String SEC_WEBSOCKET_PREFIX = "sec-websocket-";
    private static final AsciiString REQUEST_ID_HEADER = AsciiString.cached(HttpConstants.REQUEST_ID_HEADER);
    private static final AsciiString FORWARDED_PROTO_HEADER = AsciiString.cached(HttpConstants.FORWARDED_PROTO_HEADER);
    private static final AsciiString FORWARDED_HOST_HEADER = AsciiString.cached(HttpConstants.FORWARDED_HOST_HEADER);
    private static final AsciiString FORWARDED_FOR_HEADER = AsciiString.cached(HttpConstants.FORWARDED_FOR_HEADER);
    private static final AsciiString SCHEME_HTTP_VALUE = AsciiString.cached(HttpConstants.SCHEME_HTTP);
    private static final AsciiString SCHEME_HTTPS_VALUE = AsciiString.cached(HttpConstants.SCHEME_HTTPS);
    private static final AsciiString TRACEPARENT_HEADER = AsciiString.cached(W3cTraceContext.TRACEPARENT_HEADER);
    private static final AsciiString TRACESTATE_HEADER = AsciiString.cached(W3cTraceContext.TRACESTATE_HEADER);
    private static final AsciiString TE_HEADER = AsciiString.cached(HttpConstants.TE_HEADER);
    private static final AsciiString TE_TRAILERS_VALUE = AsciiString.cached(HttpConstants.TE_TRAILERS);
    private static final AsciiString GRPC_STATUS_HEADER = AsciiString.cached(HttpConstants.GRPC_STATUS_HEADER);
    private static final AsciiString GRPC_MESSAGE_HEADER = AsciiString.cached(HttpConstants.GRPC_MESSAGE_HEADER);
    private static final AsciiString MEDIA_TYPE_GRPC_VALUE = AsciiString.cached(HttpConstants.MEDIA_TYPE_GRPC);
    private static final AsciiString MEDIA_TYPE_JSON_UTF8_VALUE =
            AsciiString.cached(HttpConstants.MEDIA_TYPE_JSON_UTF8);
    private static final AsciiString ZERO_CONTENT_LENGTH = AsciiString.cached("0");
    private static final AsciiString HTTP2_SCHEME_HEADER = HttpConversionUtil.ExtensionHeaderNames.SCHEME.text();

    private ProxyHeaderSupport() {
    }

    /** 判断入站请求是否为无体请求（非 chunked 且未声明正数 Content-Length）。 */
    static boolean isEmptyBodyRequest(HttpRequest inbound) {
        String contentLength = inbound.headers().get(HttpHeaderNames.CONTENT_LENGTH);
        if (contentLength != null) {
            return "0".equals(contentLength)
                    || inbound.headers().getInt(HttpHeaderNames.CONTENT_LENGTH, -1) == 0;
        }
        return !inbound.headers().contains(HttpHeaderNames.TRANSFER_ENCODING);
    }

    /** 复制可透传请求头，并补齐 Host、长度和转发链路信息（Netty 出站）。 */
    static DefaultHttpRequest buildOutboundRequest(
            ChannelHandlerContext clientCtx, HttpRequest inbound, URI uri, int port) {
        return buildOutboundRequest(clientCtx, inbound, uri, port, null);
    }

    /** 复制可透传请求头，并补齐 Host、长度、转发链路信息与 W3C traceparent（Netty 出站）。 */
    public static DefaultHttpRequest buildOutboundRequest(
            ChannelHandlerContext clientCtx, HttpRequest inbound, URI uri, int port,
            GatewayRequestContext requestContext) {
        DefaultHttpRequest outbound = new DefaultHttpRequest(
                HttpVersion.HTTP_1_1, inbound.method(), requestUri(uri));
        populateOutboundRequest(clientCtx, inbound, outbound, hostHeader(uri.getHost(), port), requestContext, false);
        return outbound;
    }

    /** 基于已解析目标构造流式出站请求，避免重复解析 URI。 */
    static DefaultHttpRequest buildOutboundRequest(
            ChannelHandlerContext clientCtx, HttpRequest inbound, ParsedTarget target,
            GatewayRequestContext requestContext) {
        DefaultHttpRequest outbound = new DefaultHttpRequest(
                HttpVersion.HTTP_1_1, inbound.method(), target.requestUri());
        populateOutboundRequest(clientCtx, inbound, outbound, target.hostHeader(), requestContext, false);
        return outbound;
    }

    /** 一步构建空体 FullHttpRequest（GET/HEAD/Content-Length:0），避免先建 DefaultHttpRequest 再二次拷贝头。 */
    public static DefaultFullHttpRequest buildEmptyOutboundRequest(
            ChannelHandlerContext clientCtx, HttpRequest inbound, URI uri, int port,
            GatewayRequestContext requestContext) {
        DefaultFullHttpRequest outbound = new DefaultFullHttpRequest(
                HttpVersion.HTTP_1_1, inbound.method(), requestUri(uri), Unpooled.EMPTY_BUFFER);
        populateOutboundRequest(clientCtx, inbound, outbound, hostHeader(uri.getHost(), port), requestContext, true);
        return outbound;
    }

    /** 基于已解析目标一步构建空体 FullHttpRequest，零二次头拷贝且不经过 URI 构造。 */
    static DefaultFullHttpRequest buildEmptyOutboundRequest(
            ChannelHandlerContext clientCtx, HttpRequest inbound, ParsedTarget target,
            GatewayRequestContext requestContext) {
        DefaultFullHttpRequest outbound = new DefaultFullHttpRequest(
                HttpVersion.HTTP_1_1, inbound.method(), target.requestUri(), Unpooled.EMPTY_BUFFER);
        populateOutboundRequest(clientCtx, inbound, outbound, target.hostHeader(), requestContext, true);
        return outbound;
    }

    private static void populateOutboundRequest(
            ChannelHandlerContext clientCtx, HttpRequest inbound, HttpRequest outbound,
            String hostHeaderValue, GatewayRequestContext requestContext, boolean emptyBody) {
        HttpHeaders inboundHeaders = inbound.headers();
        HttpHeaders outboundHeaders = outbound.headers();
        Iterator<Map.Entry<CharSequence, CharSequence>> it = inboundHeaders.iteratorCharSequence();
        while (it.hasNext()) {
            Map.Entry<CharSequence, CharSequence> header = it.next();
            CharSequence name = header.getKey();
            if (HopByHopHeaders.isHopByHop(name)
                    || HopByHopHeaders.isManagedForward(name)
                    || (requestContext != null && isW3cTraceHeader(name))) {
                continue;
            }
            outboundHeaders.add(name, header.getValue());
        }
        addForwardedHeaders(clientCtx, inboundHeaders, outboundHeaders);
        applyW3cTraceHeaders(requestContext, outboundHeaders);
        outboundHeaders.set(HttpHeaderNames.HOST, hostHeaderValue);
        if (emptyBody) {
            outboundHeaders.set(HttpHeaderNames.CONTENT_LENGTH, ZERO_CONTENT_LENGTH);
        } else {
            String contentLength = inboundHeaders.get(HttpHeaderNames.CONTENT_LENGTH);
            if (contentLength != null) {
                outboundHeaders.set(HttpHeaderNames.CONTENT_LENGTH, contentLength);
            } else if (inboundHeaders.contains(HttpHeaderNames.TRANSFER_ENCODING)) {
                HttpUtil.setTransferEncodingChunked(outbound, true);
            } else {
                outboundHeaders.set(HttpHeaderNames.CONTENT_LENGTH, ZERO_CONTENT_LENGTH);
            }
        }
        HttpUtil.setKeepAlive(outbound, true);
    }

    /**
     * 构造 HTTP/2 与 gRPC 出站请求：剔除 RFC 9113 禁止的逐跳头与伪头，
     * 写入 {@code x-http2-scheme}、{@code Host(:authority)}、{@code te: trailers} 与 W3C 链路头。
     */
    public static DefaultHttpRequest buildHttp2OutboundRequest(
            ChannelHandlerContext clientCtx, HttpRequest inbound, URI uri,
            int port, boolean tls, GatewayRequestContext requestContext) {
        DefaultHttpRequest outbound = new DefaultHttpRequest(
                HttpVersion.HTTP_1_1, inbound.method(), requestUri(uri));
        HttpHeaders inboundHeaders = inbound.headers();
        HttpHeaders outboundHeaders = outbound.headers();
        Iterator<Map.Entry<CharSequence, CharSequence>> it = inboundHeaders.iteratorCharSequence();
        while (it.hasNext()) {
            Map.Entry<CharSequence, CharSequence> header = it.next();
            CharSequence name = header.getKey();
            if (name == null || name.isEmpty() || name.charAt(0) == ':'
                    || startsWithIgnoreCase(name, HTTP2_EXTENSION_HEADER_PREFIX)
                    || HopByHopHeaders.isHopByHop(name)
                    || HopByHopHeaders.isManagedForward(name)
                    || (requestContext != null && isW3cTraceHeader(name))) {
                continue;
            }
            outboundHeaders.add(name, header.getValue());
        }
        addForwardedHeaders(clientCtx, inboundHeaders, outboundHeaders);
        applyW3cTraceHeaders(requestContext, outboundHeaders);
        outboundHeaders.set(HttpHeaderNames.HOST, hostHeader(uri.getHost(), port, tls));
        outboundHeaders.set(HTTP2_SCHEME_HEADER, tls ? SCHEME_HTTPS_VALUE : SCHEME_HTTP_VALUE);
        if (isGrpcRequest(inbound) || TE_TRAILERS_VALUE.contentEqualsIgnoreCase(inboundHeaders.get(TE_HEADER))) {
            outboundHeaders.set(TE_HEADER, TE_TRAILERS_VALUE);
        }
        String contentLength = inboundHeaders.get(HttpHeaderNames.CONTENT_LENGTH);
        if (contentLength != null && !contentLength.isBlank()) {
            outboundHeaders.set(HttpHeaderNames.CONTENT_LENGTH, contentLength);
        }
        return outbound;
    }

    /** 复制业务头并写入转发链路头（JDK HttpClient 出站）。 */
    static void copyRequestHeadersToJdk(
            ChannelHandlerContext clientCtx, HttpRequest inbound, java.net.http.HttpRequest.Builder builder) {
        copyRequestHeadersToJdk(clientCtx, inbound, builder, null);
    }

    /** 复制业务头、写入转发链路头并传播 W3C traceparent（JDK HttpClient 出站）。 */
    public static void copyRequestHeadersToJdk(
            ChannelHandlerContext clientCtx, HttpRequest inbound,
            java.net.http.HttpRequest.Builder builder, GatewayRequestContext requestContext) {
        for (Map.Entry<String, String> header : inbound.headers()) {
            String name = header.getKey();
            if (HopByHopHeaders.isHopByHop(name)
                    || HopByHopHeaders.isManagedForward(name)
                    || (requestContext != null && isW3cTraceHeader(name))) {
                continue;
            }
            builder.header(name, header.getValue());
        }
        builder.setHeader(HttpConstants.REQUEST_ID_HEADER, resolveRequestId(inbound.headers()));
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
        Iterator<Map.Entry<CharSequence, CharSequence>> it = source.iteratorCharSequence();
        while (it.hasNext()) {
            Map.Entry<CharSequence, CharSequence> header = it.next();
            CharSequence name = header.getKey();
            if (HttpHeaderNames.HOST.contentEqualsIgnoreCase(name)
                    || HttpHeaderNames.CONNECTION.contentEqualsIgnoreCase(name)
                    || HttpHeaderNames.UPGRADE.contentEqualsIgnoreCase(name)
                    || HttpHeaderNames.CONTENT_LENGTH.contentEqualsIgnoreCase(name)
                    || HttpHeaderNames.TRANSFER_ENCODING.contentEqualsIgnoreCase(name)
                    || startsWithIgnoreCase(name, SEC_WEBSOCKET_PREFIX)) {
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
            ChannelHandlerContext ctx, HttpResponse upstream, boolean eventStream,
            List<ResponseHeaderOp> responseHeaderOps) {
        DefaultHttpResponse response = new DefaultHttpResponse(HttpVersion.HTTP_1_1, upstream.status());
        copyResponseHeaders(upstream.headers(), response.headers());
        applyResponseHeaderOps(response.headers(), responseHeaderOps);
        boolean inboundH2 = isHttp2Channel(ctx);
        if (eventStream && !inboundH2) {
            // 网关可以提前排空 SSE，用最后一个 chunk 结束，不能承诺上游原本的完整长度。
            HttpUtil.setTransferEncodingChunked(response, true);
        } else if (!eventStream) {
            applyResponseFraming(response, upstream.headers().get(HttpHeaderNames.CONTENT_LENGTH), inboundH2);
        }
        markResponseStarted(ctx, upstream.status().code());
        // 头先入队，等 body / LastHttpContent 再 flush，小包少一次 syscall。
        writeOnEventLoop(ctx, response, eventStream);
    }

    /** 构造保留 trailingHeaders（如 gRPC grpc-status/grpc-message）的尾块。 */
    static LastHttpContent copyLastContent(LastHttpContent source) {
        if (source == null || source.trailingHeaders().isEmpty()) {
            return LastHttpContent.EMPTY_LAST_CONTENT;
        }
        return copyLastContent(source, Unpooled.EMPTY_BUFFER);
    }

    /** 将非空正文与 trailingHeaders 合并为单帧 DefaultLastHttpContent，减少一次 flush 与对象包装。 */
    static LastHttpContent copyLastContent(LastHttpContent source, ByteBuf bodyChunk) {
        DefaultLastHttpContent last = new DefaultLastHttpContent(bodyChunk);
        if (source != null && !source.trailingHeaders().isEmpty()) {
            copyResponseHeaders(source.trailingHeaders(), last.trailingHeaders());
        }
        return last;
    }

    /** 回写单帧 Trailers-Only 响应（如 gRPC 立即错误响应 HEADERS + END_STREAM）。 */
    static void writeTrailersOnlyResponse(
            ChannelHandlerContext ctx, HttpResponse upstream, List<ResponseHeaderOp> responseHeaderOps) {
        DefaultFullHttpResponse response = new DefaultFullHttpResponse(
                HttpVersion.HTTP_1_1, upstream.status(), Unpooled.EMPTY_BUFFER);
        copyResponseHeaders(upstream.headers(), response.headers());
        applyResponseHeaderOps(response.headers(), responseHeaderOps);
        markResponseStarted(ctx, upstream.status().code());
        writeOnEventLoop(ctx, response, true);
    }

    /** gRPC 上游失败/超时时回写符合 gRPC over HTTP/2 规范的 Trailers-Only 错误帧。 */
    static void writeGrpcError(ChannelHandlerContext ctx, int grpcStatusCode, String message) {
        DefaultFullHttpResponse response = new DefaultFullHttpResponse(
                HttpVersion.HTTP_1_1, HttpResponseStatus.OK, Unpooled.EMPTY_BUFFER);
        response.headers().set(HttpHeaderNames.CONTENT_TYPE, MEDIA_TYPE_GRPC_VALUE);
        response.headers().set(GRPC_STATUS_HEADER, Integer.toString(grpcStatusCode));
        if (message != null && !message.isBlank()) {
            String encoded = URLEncoder.encode(message, StandardCharsets.UTF_8).replace("+", "%20");
            response.headers().set(GRPC_MESSAGE_HEADER, encoded);
        }
        writeOnEventLoop(ctx, response, true);
    }

    /** 写出 JDK 上游响应状态行与头；Content-Length 单独透传，其余 hop-by-hop 丢掉。 */
    static void writeJdkResponseHeaders(ChannelHandlerContext ctx, ResponseInfo info) {
        writeJdkResponseHeaders(ctx, info, List.of());
    }

    /** 写出 JDK 上游响应状态行与头，并在刷回客户端前应用插件登记的响应头改写操作。 */
    static void writeJdkResponseHeaders(
            ChannelHandlerContext ctx, ResponseInfo info, List<ResponseHeaderOp> responseHeaderOps) {
        HttpResponse response = new DefaultHttpResponse(
                HttpVersion.HTTP_1_1, HttpResponseStatus.valueOf(info.statusCode()));
        info.headers().map().forEach((name, values) -> {
            if (!HopByHopHeaders.isHopByHop(name)) {
                response.headers().set(name, values);
            }
        });
        applyResponseHeaderOps(response.headers(), responseHeaderOps);
        // 上游有明确长度就带上；没有则显式设 chunked 自行定界。
        // 不能指望编码器「自动做 chunked」：它只在 body 分片写出时才加，
        // 若响应体为空或一次性写完，客户端会收到既无 CL 也无 TE 的消息。
        List<String> contentLength = info.headers().allValues("content-length");
        applyResponseFraming(response,
                contentLength.isEmpty() ? null : contentLength.get(0),
                isHttp2Channel(ctx));
        markResponseStarted(ctx, info.statusCode());
        ctx.writeAndFlush(response);
    }

    /**
     * 给转发出去的 HTTP/1.1 响应定界：有 Content-Length 就沿用，没有就设 chunked。
     * HTTP/2 入站不允许出现 Transfer-Encoding，其帧边界由 END_STREAM 表达。
     */
    static void applyResponseFraming(HttpResponse response, String contentLength, boolean inboundHttp2) {
        if (contentLength != null) {
            response.headers().set(HttpHeaderNames.CONTENT_LENGTH, contentLength);
        } else if (!inboundHttp2) {
            HttpUtil.setTransferEncodingChunked(response, true);
        }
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
                HttpVersion.HTTP_1_1, status, Unpooled.wrappedBuffer(body));
        response.headers().set(HttpHeaderNames.CONTENT_TYPE, MEDIA_TYPE_JSON_UTF8_VALUE);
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
                HttpVersion.HTTP_1_1, status, Unpooled.wrappedBuffer(body));
        response.headers().set(HttpHeaderNames.CONTENT_TYPE, MEDIA_TYPE_JSON_UTF8_VALUE);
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

    /** 判断入站请求是否为 gRPC（Content-Type 以 application/grpc 开头，不区分大小写）。 */
    public static boolean isGrpcRequest(HttpRequest request) {
        if (request == null) {
            return false;
        }
        String contentType = request.headers().get(HttpHeaderNames.CONTENT_TYPE);
        if (contentType == null) {
            return false;
        }
        String lower = contentType.trim().toLowerCase(Locale.ROOT);
        return lower.equals(HttpConstants.MEDIA_TYPE_GRPC)
                || lower.startsWith(HttpConstants.MEDIA_TYPE_GRPC + "+")
                || lower.startsWith(HttpConstants.MEDIA_TYPE_GRPC + ";");
    }

    /** 当前客户端 Channel 是否为 HTTP/2 流通道。 */
    static boolean isHttp2Channel(ChannelHandlerContext ctx) {
        return ctx != null && ctx.channel() instanceof Http2StreamChannel;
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
        GatewayHttpServerHandler serverHandler = serverHandler(ctx);
        if (serverHandler != null) {
            serverHandler.markResponseStarted(statusCode);
            return;
        }
        ctx.channel().attr(RESPONSE_STATUS).set(statusCode);
        ctx.channel().attr(RESPONSE_STARTED).set(Boolean.TRUE);
    }

    static boolean isResponseStarted(ChannelHandlerContext ctx) {
        GatewayHttpServerHandler serverHandler = serverHandler(ctx);
        if (serverHandler != null) {
            return serverHandler.isResponseStarted();
        }
        return Boolean.TRUE.equals(ctx.channel().attr(RESPONSE_STARTED).get());
    }

    static Integer responseStatus(ChannelHandlerContext ctx) {
        GatewayHttpServerHandler serverHandler = serverHandler(ctx);
        if (serverHandler != null) {
            return serverHandler.responseStatus();
        }
        return ctx.channel().attr(RESPONSE_STATUS).get();
    }

    /** 取走并清除“响应头已写入”标记。 */
    static boolean clearResponseStarted(ChannelHandlerContext ctx) {
        GatewayHttpServerHandler serverHandler = serverHandler(ctx);
        if (serverHandler != null) {
            return serverHandler.clearResponseStarted();
        }
        ctx.channel().attr(RESPONSE_STATUS).set(null);
        Boolean started = ctx.channel().attr(RESPONSE_STARTED).getAndSet(null);
        return Boolean.TRUE.equals(started);
    }

    /** 始终切回客户端 Channel 所属 EventLoop 执行写操作；末帧在 writeAndFlush 前释放连接槽位。 */
    static void writeOnEventLoop(ChannelHandlerContext ctx, Object msg, boolean flush) {
        writeOnEventLoop(ctx, msg, flush, null);
    }

    /** 最终响应帧写出：在同一 EventLoop 刷出前精确释放对应请求的 Keep-Alive 占用槽位。 */
    static void writeFinalOnEventLoop(
            ChannelHandlerContext ctx, Object msg, GatewayRequestContext requestContext) {
        writeOnEventLoop(ctx, msg, true, requestContext);
    }

    private static void writeOnEventLoop(
            ChannelHandlerContext ctx, Object msg, boolean flush, GatewayRequestContext requestContext) {
        EventLoop loop = ctx.channel().eventLoop();
        if (loop == null || loop.inEventLoop()) {
            doWrite(ctx, msg, flush, requestContext);
            return;
        }
        loop.execute(() -> doWrite(ctx, msg, flush, requestContext));
    }

    /** 非末块流式响应写入：复用 voidPromise 消除每块 DefaultChannelPromise 分配，交由 channelReadComplete 合并 flush。 */
    static void writeChunkOnEventLoop(ChannelHandlerContext ctx, Object msg) {
        runOnEventLoop(ctx, () -> ctx.write(msg, ctx.voidPromise()));
    }

    /** 在客户端 EventLoop 上触发合并 flush。 */
    static void flushOnEventLoop(ChannelHandlerContext ctx) {
        runOnEventLoop(ctx, ctx::flush);
    }

    private static void doWrite(
            ChannelHandlerContext ctx, Object msg, boolean flush, GatewayRequestContext requestContext) {
        if (flush && isFinalResponseFrame(msg)) {
            releaseSlotBeforeFinalWrite(ctx, requestContext);
        }
        if (flush) {
            ctx.writeAndFlush(msg);
        } else {
            ctx.write(msg);
        }
    }

    private static boolean isFinalResponseFrame(Object msg) {
        if (!(msg instanceof LastHttpContent)) {
            return false;
        }
        return !(msg instanceof HttpResponse resp && resp.status().code() < INFORMATIONAL_STATUS_BOUNDARY);
    }

    private static void releaseSlotBeforeFinalWrite(
            ChannelHandlerContext ctx, GatewayRequestContext requestContext) {
        if (requestContext != null) {
            requestContext.releaseInboundSlot();
            return;
        }
        GatewayHttpServerHandler serverHandler = serverHandler(ctx);
        if (serverHandler != null) {
            serverHandler.releaseActiveSlotBeforeFinalWrite(ctx.channel());
        }
    }

    private static GatewayHttpServerHandler serverHandler(ChannelHandlerContext ctx) {
        return ctx != null && ctx.handler() instanceof GatewayHttpServerHandler handler ? handler : null;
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
        return Math.max(0L, (System.nanoTime() - startNanos) / NANOS_PER_MILLI);
    }

    /** 日志只保留 scheme/host/port/path，去掉 query 与 userInfo。 */
    static String redactTargetUrl(String targetUrl) {
        if (targetUrl == null || targetUrl.isBlank()) {
            return targetUrl;
        }
        try {
            URI uri = URI.create(targetUrl);
            return new URI(uri.getScheme(), null, uri.getHost(), uri.getPort(), uri.getPath(), null, null).toString();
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
        return hostHeader(host, port, false);
    }

    static String hostHeader(String host, int port, boolean tls) {
        int defaultPort = tls ? DEFAULT_HTTPS_PORT : DEFAULT_HTTP_PORT;
        return port == defaultPort ? host : host + ":" + port;
    }

    static String clientIp(ChannelHandlerContext ctx) {
        if (ctx == null || ctx.channel() == null) {
            return null;
        }
        GatewayHttpServerHandler serverHandler = serverHandler(ctx);
        if (serverHandler != null) {
            return serverHandler.cachedClientIp(ctx);
        }
        SocketAddress remote = ctx.channel().remoteAddress();
        if (remote == null && ctx.channel().parent() != null) {
            remote = ctx.channel().parent().remoteAddress();
        }
        if (remote instanceof InetSocketAddress address) {
            return address.getAddress().getHostAddress();
        }
        return null;
    }

    private static void copyResponseHeaders(HttpHeaders source, HttpHeaders target) {
        Iterator<Map.Entry<CharSequence, CharSequence>> it = source.iteratorCharSequence();
        while (it.hasNext()) {
            Map.Entry<CharSequence, CharSequence> header = it.next();
            CharSequence name = header.getKey();
            if (!HopByHopHeaders.isHopByHop(name)) {
                target.add(name, header.getValue());
            }
        }
    }

    private static boolean startsWithIgnoreCase(CharSequence name, String prefix) {
        int prefixLen = prefix.length();
        return name.length() >= prefixLen
                && AsciiString.regionMatchesAscii(name, true, 0, prefix, 0, prefixLen);
    }

    private static boolean isW3cTraceHeader(CharSequence name) {
        return TRACEPARENT_HEADER.contentEqualsIgnoreCase(name)
                || TRACESTATE_HEADER.contentEqualsIgnoreCase(name);
    }

    private static void applyW3cTraceHeaders(GatewayRequestContext requestContext, HttpHeaders outboundHeaders) {
        if (requestContext == null) {
            return;
        }
        W3cTraceContext traceContext = requestContext.traceContext();
        outboundHeaders.set(TRACEPARENT_HEADER, traceContext.outboundTraceparent());
        if (traceContext.traceState() != null) {
            outboundHeaders.set(TRACESTATE_HEADER, traceContext.traceState());
        }
    }

    private static void applyW3cTraceHeaders(
            GatewayRequestContext requestContext, java.net.http.HttpRequest.Builder builder) {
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
            ChannelHandlerContext clientCtx, HttpHeaders inboundHeaders, HttpHeaders outboundHeaders) {
        outboundHeaders.set(REQUEST_ID_HEADER, resolveRequestId(inboundHeaders));
        outboundHeaders.set(FORWARDED_PROTO_HEADER, SCHEME_HTTP_VALUE);
        String host = inboundHeaders.get(HttpHeaderNames.HOST);
        if (host != null && !host.isBlank()) {
            outboundHeaders.set(FORWARDED_HOST_HEADER, host);
        }
        String clientIp = clientIp(clientCtx);
        if (clientIp != null && !clientIp.isBlank()) {
            outboundHeaders.set(FORWARDED_FOR_HEADER, clientIp);
        }
    }

    private static String resolveRequestId(HttpHeaders inboundHeaders) {
        String requestId = inboundHeaders.get(REQUEST_ID_HEADER);
        if (requestId == null || requestId.isBlank()) {
            return RequestIds.next();
        }
        return requestId;
    }
}
