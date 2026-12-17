package com.rover.gateway.core.proxy;

import com.rover.common.constants.HttpConstants;
import com.rover.common.json.JsonCodec;
import com.rover.common.spi.plugin.ResponseHeaderOp;
import com.rover.gateway.core.filter.GatewayRequestContext;
import com.rover.gateway.core.server.GatewayHttpServerHandler;
import com.rover.gateway.core.tls.TlsContextFactory;
import com.rover.gateway.core.trace.W3cTraceContext;
import io.netty.buffer.ByteBuf;
import io.netty.buffer.Unpooled;
import io.netty.channel.ChannelHandlerContext;
import io.netty.channel.EventLoop;
import io.netty.handler.codec.http.DefaultFullHttpRequest;
import io.netty.handler.codec.http.DefaultFullHttpResponse;
import io.netty.handler.codec.http.DefaultHttpHeadersFactory;
import io.netty.handler.codec.http.DefaultHttpRequest;
import io.netty.handler.codec.http.DefaultHttpResponse;
import io.netty.handler.codec.http.DefaultLastHttpContent;
import io.netty.handler.codec.http.EmptyHttpHeaders;
import io.netty.handler.codec.http.FullHttpResponse;
import io.netty.handler.codec.http.HttpHeaderNames;
import io.netty.handler.codec.http.HttpHeaderValues;
import io.netty.handler.codec.http.HttpHeaders;
import io.netty.handler.codec.http.HttpHeadersFactory;
import io.netty.handler.codec.http.HttpMethod;
import io.netty.handler.codec.http.HttpRequest;
import io.netty.handler.codec.http.HttpResponse;
import io.netty.handler.codec.http.HttpResponseStatus;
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
import java.util.concurrent.ConcurrentHashMap;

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
    private static final AsciiString MEDIA_TYPE_JSON_UTF8_VALUE = AsciiString.cached(HttpConstants.MEDIA_TYPE_JSON_UTF8);
    private static final AsciiString ZERO_CONTENT_LENGTH = AsciiString.cached("0");
    private static final AsciiString HTTP2_SCHEME_HEADER = HttpConversionUtil.ExtensionHeaderNames.SCHEME.text();
    private static final HttpHeadersFactory UNVALIDATED_HEADERS_FACTORY =
            DefaultHttpHeadersFactory.headersFactory().withValidation(false);
    private static final HttpHeadersFactory UNVALIDATED_TRAILERS_FACTORY =
            DefaultHttpHeadersFactory.trailersFactory().withValidation(false);
    private static final int MAX_ASCII_HEADER_CACHE = 256;
    private static final int MAX_ASCII_HEADER_LEN = 256;
    private static final ConcurrentHashMap<String, AsciiString> HEADER_NAME_CACHE = new ConcurrentHashMap<>();
    private static final ConcurrentHashMap<String, AsciiString> HEADER_VALUE_CACHE = new ConcurrentHashMap<>();

    private ProxyHeaderSupport() {
    }

    /** 构造免二次校验且零尾头分配的整包响应（仅写入已验头或经 {@link #trustedHeaderValue} 校验的动态值）。 */
    public static DefaultFullHttpResponse newUnvalidatedFullResponse(HttpResponseStatus status, ByteBuf content) {
        return new DefaultFullHttpResponse(HttpVersion.HTTP_1_1, status, content,
                UNVALIDATED_HEADERS_FACTORY.newHeaders(), EmptyHttpHeaders.INSTANCE);
    }

    /** 校验动态头名并命中/写入有界 {@link AsciiString} 缓存，拦截 CR/LF/冒号/控制字符注入。 */
    public static CharSequence trustedHeaderName(String name) {
        if (name == null || name.isEmpty()) {
            throw new IllegalArgumentException("Header name must not be blank");
        }
        AsciiString cached = HEADER_NAME_CACHE.get(name);
        if (cached != null) {
            return cached;
        }
        for (int i = 0; i < name.length(); i++) {
            char c = name.charAt(i);
            if (c <= 0x20 || c >= 0x7f || c == ':') {
                throw new IllegalArgumentException("Invalid character in header name: " + name);
            }
        }
        AsciiString ascii = AsciiString.cached(name);
        if (name.length() <= MAX_ASCII_HEADER_LEN && HEADER_NAME_CACHE.size() < MAX_ASCII_HEADER_CACHE) {
            HEADER_NAME_CACHE.putIfAbsent(name, ascii);
        }
        return ascii;
    }

    /** 校验动态头值并命中/写入有界 {@link AsciiString} 缓存，拦截 CR/LF/NUL 响应拆分注入。 */
    public static CharSequence trustedHeaderValue(String value) {
        if (value == null || value.isEmpty()) {
            return AsciiString.EMPTY_STRING;
        }
        AsciiString cached = HEADER_VALUE_CACHE.get(value);
        if (cached != null) {
            return cached;
        }
        boolean ascii = true;
        for (int i = 0; i < value.length(); i++) {
            char c = value.charAt(i);
            if (c == '\r' || c == '\n' || c == '\0') {
                throw new IllegalArgumentException("Header value must not contain CR, LF or NUL");
            }
            ascii &= c < 0x80;
        }
        if (ascii && value.length() <= MAX_ASCII_HEADER_LEN && HEADER_VALUE_CACHE.size() < MAX_ASCII_HEADER_CACHE) {
            AsciiString compiled = AsciiString.cached(value);
            HEADER_VALUE_CACHE.putIfAbsent(value, compiled);
            return compiled;
        }
        return value;
    }

    static boolean isEmptyBodyRequest(HttpRequest inbound) {
        String cl = inbound.headers().get(HttpHeaderNames.CONTENT_LENGTH);
        return cl != null
                ? "0".equals(cl) || inbound.headers().getInt(HttpHeaderNames.CONTENT_LENGTH, -1) == 0
                : !inbound.headers().contains(HttpHeaderNames.TRANSFER_ENCODING);
    }

    static DefaultHttpRequest buildOutboundRequest(ChannelHandlerContext clientCtx, HttpRequest inbound, URI uri, int port) {
        return buildOutboundRequest(clientCtx, inbound, uri, port, null);
    }

    /** 复制可透传请求头，并补齐 Host、长度、转发链路信息与 W3C traceparent（Netty 出站）。 */
    public static DefaultHttpRequest buildOutboundRequest(
            ChannelHandlerContext clientCtx, HttpRequest inbound, URI uri, int port, GatewayRequestContext requestContext) {
        return newOutboundRequest(clientCtx, inbound, requestUri(uri), hostHeader(uri.getHost(), port), requestContext, false, false);
    }

    /** 基于已解析目标构造流式出站请求，避免重复解析 URI。 */
    static DefaultHttpRequest buildOutboundRequest(
            ChannelHandlerContext clientCtx, HttpRequest inbound, ParsedTarget target, GatewayRequestContext requestContext) {
        return newOutboundRequest(clientCtx, inbound, target.requestUri(), target.hostHeader(), requestContext, false, false);
    }

    /** 一步构建空体 FullHttpRequest（GET/HEAD/Content-Length:0），避免先建 DefaultHttpRequest 再二次拷贝头。 */
    public static DefaultFullHttpRequest buildEmptyOutboundRequest(
            ChannelHandlerContext clientCtx, HttpRequest inbound, URI uri, int port, GatewayRequestContext requestContext) {
        return newEmptyOutboundRequest(clientCtx, inbound, requestUri(uri), hostHeader(uri.getHost(), port), requestContext);
    }

    /** 基于已解析目标一步构建空体 FullHttpRequest，零二次头拷贝且不经过 URI 构造。 */
    static DefaultFullHttpRequest buildEmptyOutboundRequest(
            ChannelHandlerContext clientCtx, HttpRequest inbound, ParsedTarget target, GatewayRequestContext requestContext) {
        return newEmptyOutboundRequest(clientCtx, inbound, target.requestUri(), target.hostHeader(), requestContext);
    }

    /** 构造 HTTP/2 与 gRPC 出站请求：剔除 RFC 9113 禁止的逐跳头与伪头并写入协议头。 */
    public static DefaultHttpRequest buildHttp2OutboundRequest(
            ChannelHandlerContext clientCtx, HttpRequest inbound, URI uri, int port, boolean tls,
            GatewayRequestContext requestContext) {
        return newOutboundRequest(
                clientCtx, inbound, requestUri(uri), hostHeader(uri.getHost(), port, tls), requestContext, true, tls);
    }

    private static DefaultHttpRequest newOutboundRequest(
            ChannelHandlerContext clientCtx, HttpRequest inbound, String reqUri, String hostHeader,
            GatewayRequestContext requestContext, boolean http2, boolean tls) {
        DefaultHttpRequest outbound = new DefaultHttpRequest(
                HttpVersion.HTTP_1_1, inbound.method(), reqUri, UNVALIDATED_HEADERS_FACTORY);
        populateOutboundRequest(clientCtx, inbound, outbound, hostHeader, requestContext, false, http2, tls);
        return outbound;
    }

    private static DefaultFullHttpRequest newEmptyOutboundRequest(
            ChannelHandlerContext clientCtx, HttpRequest inbound, String reqUri, String hostHeader,
            GatewayRequestContext requestContext) {
        DefaultFullHttpRequest outbound = new DefaultFullHttpRequest(
                HttpVersion.HTTP_1_1, inbound.method(), reqUri, Unpooled.EMPTY_BUFFER,
                UNVALIDATED_HEADERS_FACTORY.newHeaders(), EmptyHttpHeaders.INSTANCE);
        populateOutboundRequest(clientCtx, inbound, outbound, hostHeader, requestContext, true, false, false);
        return outbound;
    }

    private static void populateOutboundRequest(
            ChannelHandlerContext clientCtx, HttpRequest inbound, HttpRequest outbound,
            String hostHeaderValue, GatewayRequestContext requestContext,
            boolean emptyBody, boolean http2, boolean tls) {
        HttpHeaders outboundHeaders = outbound.headers();
        CharSequence inboundHost = null;
        CharSequence inboundRequestId = null;
        CharSequence inboundContentLength = null;
        CharSequence inboundTe = null;
        boolean hasTransferEncoding = false;
        Iterator<Map.Entry<CharSequence, CharSequence>> it = inbound.headers().iteratorCharSequence();
        while (it.hasNext()) {
            Map.Entry<CharSequence, CharSequence> header = it.next();
            CharSequence name = header.getKey();
            CharSequence value = header.getValue();
            if (http2 && (name == null || name.isEmpty() || name.charAt(0) == ':'
                    || startsWithIgnoreCase(name, HTTP2_EXTENSION_HEADER_PREFIX))) {
                continue;
            }
            if (HttpHeaderNames.HOST.contentEqualsIgnoreCase(name)) {
                inboundHost = inboundHost == null ? value : inboundHost;
            } else if (HttpHeaderNames.CONTENT_LENGTH.contentEqualsIgnoreCase(name)) {
                inboundContentLength = inboundContentLength == null ? value : inboundContentLength;
            } else if (HttpHeaderNames.TRANSFER_ENCODING.contentEqualsIgnoreCase(name)) {
                hasTransferEncoding = true;
            } else if (http2 && TE_HEADER.contentEqualsIgnoreCase(name)) {
                inboundTe = inboundTe == null ? value : inboundTe;
            } else if (REQUEST_ID_HEADER.contentEqualsIgnoreCase(name)) {
                inboundRequestId = inboundRequestId == null ? value : inboundRequestId;
            } else if (!HopByHopHeaders.isHopByHop(name)
                    && !HopByHopHeaders.isManagedForward(name)
                    && !TlsContextFactory.isClientCertHeader(name)
                    && (requestContext == null || !isW3cTraceHeader(name))) {
                outboundHeaders.add(name, value);
            }
        }
        addForwardedHeaders(clientCtx, inboundHost, inboundRequestId, outboundHeaders);
        applyW3cTraceHeaders(requestContext, outboundHeaders);
        TlsContextFactory.applyClientCertHeaders(outboundHeaders, resolveVerifiedClientCert(clientCtx));
        outboundHeaders.set(HttpHeaderNames.HOST, trustedHeaderValue(hostHeaderValue));
        if (http2) {
            outboundHeaders.set(HTTP2_SCHEME_HEADER, tls ? SCHEME_HTTPS_VALUE : SCHEME_HTTP_VALUE);
            if (isGrpcRequest(inbound) || (inboundTe != null && TE_TRAILERS_VALUE.contentEqualsIgnoreCase(inboundTe))) {
                outboundHeaders.set(TE_HEADER, TE_TRAILERS_VALUE);
            }
            if (isNonBlank(inboundContentLength)) {
                outboundHeaders.set(HttpHeaderNames.CONTENT_LENGTH, inboundContentLength);
            }
        } else if (emptyBody) {
            outboundHeaders.set(HttpHeaderNames.CONTENT_LENGTH, ZERO_CONTENT_LENGTH);
        } else if (inboundContentLength != null) {
            outboundHeaders.set(HttpHeaderNames.CONTENT_LENGTH, inboundContentLength);
        } else if (hasTransferEncoding) {
            outboundHeaders.set(HttpHeaderNames.TRANSFER_ENCODING, HttpHeaderValues.CHUNKED);
        } else {
            outboundHeaders.set(HttpHeaderNames.CONTENT_LENGTH, ZERO_CONTENT_LENGTH);
        }
    }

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
            if (!HopByHopHeaders.isHopByHop(name) && !HopByHopHeaders.isManagedForward(name)
                    && !TlsContextFactory.isClientCertHeader(name)
                    && (requestContext == null || !isW3cTraceHeader(name))) {
                builder.header(name, header.getValue());
            }
        }
        String reqId = inbound.headers().get(REQUEST_ID_HEADER);
        builder.setHeader(HttpConstants.REQUEST_ID_HEADER, reqId == null || reqId.isBlank() ? RequestIds.next() : reqId);
        builder.setHeader(HttpConstants.FORWARDED_PROTO_HEADER, HttpConstants.SCHEME_HTTP);
        String host = inbound.headers().get(HttpHeaderNames.HOST);
        if (host != null && !host.isBlank()) {
            builder.setHeader(HttpConstants.FORWARDED_HOST_HEADER, host);
        }
        String clientIp = clientIp(clientCtx);
        if (clientIp != null && !clientIp.isBlank()) {
            builder.setHeader(HttpConstants.FORWARDED_FOR_HEADER, clientIp);
        }
        if (requestContext != null) {
            W3cTraceContext tc = requestContext.traceContext();
            builder.setHeader(W3cTraceContext.TRACEPARENT_HEADER, tc.outboundTraceparent());
            if (tc.traceState() != null) {
                builder.setHeader(W3cTraceContext.TRACESTATE_HEADER, tc.traceState());
            }
        }
        TlsContextFactory.applyClientCertHeaders(builder, resolveVerifiedClientCert(clientCtx));
    }

    /** 过滤 WebSocket 握手头：剔除 hop-by-hop 与 sec-websocket-* 协议自管头。 */
    static HttpHeaders copyWebSocketHandshakeHeaders(HttpHeaders source) {
        HttpHeaders copy = UNVALIDATED_HEADERS_FACTORY.newHeaders();
        Iterator<Map.Entry<CharSequence, CharSequence>> it = source.iteratorCharSequence();
        while (it.hasNext()) {
            Map.Entry<CharSequence, CharSequence> header = it.next();
            CharSequence name = header.getKey();
            if (!isWebSocketHopHeader(name)) {
                copy.add(name, header.getValue());
            }
        }
        return copy;
    }

    private static boolean isWebSocketHopHeader(CharSequence name) {
        return HttpHeaderNames.HOST.contentEqualsIgnoreCase(name)
                || HttpHeaderNames.CONNECTION.contentEqualsIgnoreCase(name)
                || HttpHeaderNames.UPGRADE.contentEqualsIgnoreCase(name)
                || HttpHeaderNames.CONTENT_LENGTH.contentEqualsIgnoreCase(name)
                || HttpHeaderNames.TRANSFER_ENCODING.contentEqualsIgnoreCase(name)
                || startsWithIgnoreCase(name, SEC_WEBSOCKET_PREFIX);
    }

    static void writeNettyResponseHeaders(ChannelHandlerContext ctx, HttpResponse upstream, boolean eventStream) {
        writeNettyResponseHeaders(ctx, upstream, eventStream, List.of());
    }

    /** 透传 Netty 上游响应头，在刷回客户端前按序应用插件登记的响应头改写操作。 */
    static void writeNettyResponseHeaders(
            ChannelHandlerContext ctx, HttpResponse upstream, boolean eventStream, List<ResponseHeaderOp> ops) {
        DefaultHttpResponse response = new DefaultHttpResponse(
                HttpVersion.HTTP_1_1, upstream.status(), UNVALIDATED_HEADERS_FACTORY);
        CharSequence contentLength = copyResponseHeaders(upstream.headers(), response.headers());
        applyResponseHeaderOps(response.headers(), ops);
        boolean inboundH2 = isHttp2Channel(ctx);
        if (eventStream && !inboundH2) {
            response.headers().set(HttpHeaderNames.TRANSFER_ENCODING, HttpHeaderValues.CHUNKED);
        } else if (!eventStream) {
            applyResponseFraming(response, contentLength, inboundH2);
        }
        markResponseStarted(ctx, upstream.status().code());
        writeOnEventLoop(ctx, response, eventStream);
    }

    /** 构造保留 trailingHeaders（如 gRPC grpc-status/grpc-message）的尾块。 */
    static LastHttpContent copyLastContent(LastHttpContent source) {
        return source == null || source.trailingHeaders().isEmpty()
                ? LastHttpContent.EMPTY_LAST_CONTENT
                : copyLastContent(source, Unpooled.EMPTY_BUFFER);
    }

    /** 将非空正文与 trailingHeaders 合并为单帧 DefaultLastHttpContent，空尾头复用 EmptyHttpHeaders 零分配。 */
    static LastHttpContent copyLastContent(LastHttpContent source, ByteBuf bodyChunk) {
        if (source == null || source.trailingHeaders().isEmpty()) {
            return new DefaultLastHttpContent(bodyChunk, EmptyHttpHeaders.INSTANCE);
        }
        DefaultLastHttpContent last = new DefaultLastHttpContent(bodyChunk, UNVALIDATED_TRAILERS_FACTORY);
        copyResponseHeaders(source.trailingHeaders(), last.trailingHeaders());
        return last;
    }

    /** 回写单帧 Trailers-Only 响应（如 gRPC 立即错误响应 HEADERS + END_STREAM）。 */
    static void writeTrailersOnlyResponse(
            ChannelHandlerContext ctx, HttpResponse upstream, List<ResponseHeaderOp> ops) {
        DefaultFullHttpResponse response = newUnvalidatedFullResponse(upstream.status(), Unpooled.EMPTY_BUFFER);
        copyResponseHeaders(upstream.headers(), response.headers());
        applyResponseHeaderOps(response.headers(), ops);
        markResponseStarted(ctx, upstream.status().code());
        writeOnEventLoop(ctx, response, true);
    }

    /** gRPC 上游失败/超时时回写符合 gRPC over HTTP/2 规范的 Trailers-Only 错误帧。 */
    static void writeGrpcError(ChannelHandlerContext ctx, int grpcStatusCode, String message) {
        DefaultFullHttpResponse response = newUnvalidatedFullResponse(HttpResponseStatus.OK, Unpooled.EMPTY_BUFFER);
        response.headers().set(HttpHeaderNames.CONTENT_TYPE, MEDIA_TYPE_GRPC_VALUE);
        response.headers().set(GRPC_STATUS_HEADER, Integer.toString(grpcStatusCode));
        if (message != null && !message.isBlank()) {
            response.headers().set(GRPC_MESSAGE_HEADER,
                    URLEncoder.encode(message, StandardCharsets.UTF_8).replace("+", "%20"));
        }
        writeOnEventLoop(ctx, response, true);
    }

    static void writeJdkResponseHeaders(ChannelHandlerContext ctx, ResponseInfo info) {
        writeJdkResponseHeaders(ctx, info, List.of());
    }

    /** 写出 JDK 上游响应状态行与头，并在刷回客户端前应用插件登记的响应头改写操作。 */
    static void writeJdkResponseHeaders(
            ChannelHandlerContext ctx, ResponseInfo info, List<ResponseHeaderOp> responseHeaderOps) {
        HttpResponse response = new DefaultHttpResponse(
                HttpVersion.HTTP_1_1, HttpResponseStatus.valueOf(info.statusCode()), UNVALIDATED_HEADERS_FACTORY);
        info.headers().map().forEach((name, values) -> {
            if (!HopByHopHeaders.isHopByHop(name)) {
                response.headers().set(name, values);
            }
        });
        applyResponseHeaderOps(response.headers(), responseHeaderOps);
        List<String> cl = info.headers().allValues("content-length");
        applyResponseFraming(response, cl.isEmpty() ? null : cl.get(0), isHttp2Channel(ctx));
        markResponseStarted(ctx, info.statusCode());
        ctx.writeAndFlush(response, ctx.voidPromise());
    }

    /** 给转发出去的 HTTP/1.1 响应定界：有 Content-Length 就沿用，没有就设 chunked（H2 由 END_STREAM 定界）。 */
    static void applyResponseFraming(HttpResponse response, CharSequence contentLength, boolean inboundHttp2) {
        if (contentLength != null) {
            response.headers().set(HttpHeaderNames.CONTENT_LENGTH, contentLength);
        } else if (!inboundHttp2) {
            response.headers().set(HttpHeaderNames.TRANSFER_ENCODING, HttpHeaderValues.CHUNKED);
        }
    }

    /** 按序应用插件响应头改写：跳过 hop-by-hop，并对动态头名/值执行轻量 CR/LF 守卫与有界 AsciiString 缓存。 */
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
                case SET -> headers.set(trustedHeaderName(op.name()), trustedHeaderValue(op.value()));
                case ADD -> headers.add(trustedHeaderName(op.name()), trustedHeaderValue(op.value()));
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
        String normalizedUri = rewrittenRequestUri.startsWith("/") ? rewrittenRequestUri : "/" + rewrittenRequestUri;
        return base.getScheme() + "://" + base.getRawAuthority() + normalizedUri;
    }

    static void writeProxyError(ChannelHandlerContext ctx, HttpResponseStatus status, String message) {
        writeJsonError(ctx, status, message, -1L);
    }

    /** 长连接被网关拒绝（总量满 503 / 单 IP 超限或建连过快 429），附带随机抖动 Retry-After。 */
    static void writeStreamRejection(ChannelHandlerContext ctx, HttpResponseStatus status, String message, long retryAfterSeconds) {
        writeJsonError(ctx, status, message, retryAfterSeconds);
    }

    private static void writeJsonError(ChannelHandlerContext ctx, HttpResponseStatus status, String message, long retryAfterSeconds) {
        Map<String, Object> error = new LinkedHashMap<>();
        error.put("code", status.code());
        error.put("message", message);
        byte[] body = JsonCodec.toJson(error).getBytes(StandardCharsets.UTF_8);
        FullHttpResponse response = newUnvalidatedFullResponse(status, Unpooled.wrappedBuffer(body));
        response.headers().set(HttpHeaderNames.CONTENT_TYPE, MEDIA_TYPE_JSON_UTF8_VALUE);
        response.headers().setInt(HttpHeaderNames.CONTENT_LENGTH, body.length);
        if (retryAfterSeconds >= 0L) {
            response.headers().set(HttpHeaderNames.RETRY_AFTER, Long.toString(retryAfterSeconds));
        }
        writeOnEventLoop(ctx, response, true);
    }

    /** 准入被拒的状态码：单 IP 超限 / 建连过快 429，其余 503。 */
    static HttpResponseStatus rejectionStatus(StreamAdmission.Verdict verdict) {
        return verdict == StreamAdmission.Verdict.ADMITTED
                ? HttpResponseStatus.SERVICE_UNAVAILABLE : HttpResponseStatus.TOO_MANY_REQUESTS;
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
        String contentType = request == null ? null : request.headers().get(HttpHeaderNames.CONTENT_TYPE);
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
        if (HttpMethod.HEAD.equals(request.method()) || status < 200 || status == 204 || status == 205 || status == 304) {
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
        GatewayHttpServerHandler handler = serverHandler(ctx);
        if (handler != null) {
            handler.markResponseStarted(statusCode);
            return;
        }
        ctx.channel().attr(RESPONSE_STATUS).set(statusCode);
        ctx.channel().attr(RESPONSE_STARTED).set(Boolean.TRUE);
    }

    static boolean isResponseStarted(ChannelHandlerContext ctx) {
        GatewayHttpServerHandler handler = serverHandler(ctx);
        return handler != null ? handler.isResponseStarted() : Boolean.TRUE.equals(ctx.channel().attr(RESPONSE_STARTED).get());
    }

    static Integer responseStatus(ChannelHandlerContext ctx) {
        GatewayHttpServerHandler handler = serverHandler(ctx);
        return handler != null ? handler.responseStatus() : ctx.channel().attr(RESPONSE_STATUS).get();
    }

    /** 取走并清除“响应头已写入”标记。 */
    static boolean clearResponseStarted(ChannelHandlerContext ctx) {
        GatewayHttpServerHandler handler = serverHandler(ctx);
        if (handler != null) {
            return handler.clearResponseStarted();
        }
        ctx.channel().attr(RESPONSE_STATUS).set(null);
        return Boolean.TRUE.equals(ctx.channel().attr(RESPONSE_STARTED).getAndSet(null));
    }

    /** 始终切回客户端 Channel 所属 EventLoop 执行写操作；末帧在 writeAndFlush 前释放连接槽位。 */
    static void writeOnEventLoop(ChannelHandlerContext ctx, Object msg, boolean flush) {
        writeOnEventLoop(ctx, msg, flush, null);
    }

    /** 最终响应帧写出：在同一 EventLoop 刷出前精确释放对应请求的 Keep-Alive 占用槽位。 */
    static void writeFinalOnEventLoop(ChannelHandlerContext ctx, Object msg, GatewayRequestContext requestContext) {
        writeOnEventLoop(ctx, msg, true, requestContext);
    }

    private static void writeOnEventLoop(
            ChannelHandlerContext ctx, Object msg, boolean flush, GatewayRequestContext requestContext) {
        runOnEventLoop(ctx, () -> doWrite(ctx, msg, flush, requestContext));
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
            ctx.writeAndFlush(msg, ctx.voidPromise());
        } else {
            ctx.write(msg, ctx.voidPromise());
        }
    }

    private static boolean isFinalResponseFrame(Object msg) {
        return msg instanceof LastHttpContent
                && !(msg instanceof HttpResponse resp && resp.status().code() < INFORMATIONAL_STATUS_BOUNDARY);
    }

    private static void releaseSlotBeforeFinalWrite(ChannelHandlerContext ctx, GatewayRequestContext requestContext) {
        if (requestContext != null) {
            requestContext.releaseInboundSlot();
            return;
        }
        GatewayHttpServerHandler handler = serverHandler(ctx);
        if (handler != null) {
            handler.releaseActiveSlotBeforeFinalWrite(ctx.channel());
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
            int query = targetUrl.indexOf('?');
            return query < 0 ? targetUrl : targetUrl.substring(0, query);
        }
    }

    static String requestUri(URI uri) {
        String path = uri.getRawPath();
        path = (path == null || path.isEmpty()) ? "/" : path;
        return uri.getRawQuery() != null ? path + "?" + uri.getRawQuery() : path;
    }

    static String hostHeader(String host, int port) {
        return hostHeader(host, port, false);
    }

    static String hostHeader(String host, int port, boolean tls) {
        return port == (tls ? DEFAULT_HTTPS_PORT : DEFAULT_HTTP_PORT) ? host : host + ":" + port;
    }

    static String clientIp(ChannelHandlerContext ctx) {
        if (ctx == null || ctx.channel() == null) {
            return null;
        }
        GatewayHttpServerHandler handler = serverHandler(ctx);
        if (handler != null) {
            return handler.cachedClientIp(ctx);
        }
        SocketAddress remote = ctx.channel().remoteAddress();
        if (remote == null && ctx.channel().parent() != null) {
            remote = ctx.channel().parent().remoteAddress();
        }
        return remote instanceof InetSocketAddress address ? address.getAddress().getHostAddress() : null;
    }

    private static CharSequence copyResponseHeaders(HttpHeaders source, HttpHeaders target) {
        CharSequence contentLength = null;
        Iterator<Map.Entry<CharSequence, CharSequence>> it = source.iteratorCharSequence();
        while (it.hasNext()) {
            Map.Entry<CharSequence, CharSequence> header = it.next();
            CharSequence name = header.getKey();
            if (HttpHeaderNames.CONTENT_LENGTH.contentEqualsIgnoreCase(name)) {
                contentLength = contentLength == null ? header.getValue() : contentLength;
            } else if (!HopByHopHeaders.isHopByHop(name)) {
                target.add(name, header.getValue());
            }
        }
        return contentLength;
    }

    private static boolean startsWithIgnoreCase(CharSequence name, String prefix) {
        int prefixLen = prefix.length();
        return name.length() >= prefixLen && AsciiString.regionMatchesAscii(name, true, 0, prefix, 0, prefixLen);
    }

    private static boolean isW3cTraceHeader(CharSequence name) {
        return TRACEPARENT_HEADER.contentEqualsIgnoreCase(name) || TRACESTATE_HEADER.contentEqualsIgnoreCase(name);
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

    private static void addForwardedHeaders(
            ChannelHandlerContext clientCtx, CharSequence inboundHost, CharSequence inboundRequestId, HttpHeaders outboundHeaders) {
        outboundHeaders.set(REQUEST_ID_HEADER, isNonBlank(inboundRequestId) ? inboundRequestId : RequestIds.next());
        outboundHeaders.set(FORWARDED_PROTO_HEADER, SCHEME_HTTP_VALUE);
        if (isNonBlank(inboundHost)) {
            outboundHeaders.set(FORWARDED_HOST_HEADER, inboundHost);
        }
        String clientIp = clientIp(clientCtx);
        if (clientIp != null && !clientIp.isBlank()) {
            outboundHeaders.set(FORWARDED_FOR_HEADER, trustedHeaderValue(clientIp));
        }
    }

    private static TlsContextFactory.ClientCertIdentity resolveVerifiedClientCert(ChannelHandlerContext clientCtx) {
        if (clientCtx == null) {
            return null;
        }
        GatewayHttpServerHandler handler = serverHandler(clientCtx);
        return handler != null
                ? (handler.shouldForwardClientCertHeaders() ? handler.cachedClientCert(clientCtx) : null)
                : TlsContextFactory.resolveClientCert(clientCtx.channel());
    }

    private static boolean isNonBlank(CharSequence value) {
        if (value == null) {
            return false;
        }
        for (int i = 0; i < value.length(); i++) {
            if (!Character.isWhitespace(value.charAt(i))) {
                return true;
            }
        }
        return false;
    }
}
