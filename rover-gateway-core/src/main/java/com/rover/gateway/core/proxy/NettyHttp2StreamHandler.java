package com.rover.gateway.core.proxy;

import com.rover.common.constants.HttpConstants;
import com.rover.gateway.core.config.GatewayDefaults;
import com.rover.gateway.core.config.GatewaySystemProperties;
import com.rover.gateway.core.filter.GatewayRequestContext;
import com.rover.gateway.core.trace.W3cTraceContext;
import io.netty.buffer.Unpooled;
import io.netty.channel.ChannelHandlerContext;
import io.netty.channel.ChannelInboundHandlerAdapter;
import io.netty.channel.EventLoop;
import io.netty.handler.codec.http.DefaultFullHttpRequest;
import io.netty.handler.codec.http.DefaultHttpRequest;
import io.netty.handler.codec.http.DefaultLastHttpContent;
import io.netty.handler.codec.http.FullHttpResponse;
import io.netty.handler.codec.http.HttpContent;
import io.netty.handler.codec.http.HttpHeaderNames;
import io.netty.handler.codec.http.HttpHeaders;
import io.netty.handler.codec.http.HttpObject;
import io.netty.handler.codec.http.HttpRequest;
import io.netty.handler.codec.http.HttpResponse;
import io.netty.handler.codec.http.HttpVersion;
import io.netty.handler.codec.http.LastHttpContent;
import io.netty.handler.codec.http2.Http2ResetFrame;
import io.netty.handler.codec.http2.Http2StreamChannel;
import io.netty.handler.codec.http2.HttpConversionUtil;
import io.netty.util.AsciiString;
import io.netty.util.ReferenceCountUtil;
import io.netty.util.Timeout;
import java.io.IOException;
import java.net.URI;
import java.util.Iterator;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * 出站 HTTP/2 流请求/响应编排与响应帧处理器：
 * <ul>
 *   <li>支持标准 HTTP/2 响应、gRPC 一元/服务端流/客户端流/双向流实时逐帧透传；</li>
 *   <li>无体请求构造单帧 {@link DefaultFullHttpRequest} 一次刷出 {@code HEADERS(END_STREAM)}；</li>
 *   <li>小响应末块合并为单次 {@code writeAndFlush(DefaultLastHttpContent)}，非末块直接 {@code content.retain()}
 *       透传并由 {@link #channelReadComplete} 合并 flush；</li>
 *   <li>完整保留 HTTP/2 trailing HEADERS（如 {@code grpc-status}、{@code grpc-message} 与自定义 trailer）及单帧
 *       Trailers-Only 响应。</li>
 * </ul>
 */
final class NettyHttp2StreamHandler extends ChannelInboundHandlerAdapter {

    private static final int DEFAULT_HTTP_PORT = 80;
    private static final int DEFAULT_HTTPS_PORT = 443;
    private static final String SCHEME_SEPARATOR = "://";
    private static final String HTTP_PREFIX = "http://";
    private static final String HTTPS_PREFIX = "https://";
    private static final String H2C_PREFIX = "h2c://";
    private static final String H2_PREFIX = "h2://";
    private static final String GRPC_PREFIX = "grpc://";
    private static final String GRPCS_PREFIX = "grpcs://";

    private static final AsciiString HTTP2_EXTENSION_PREFIX = AsciiString.cached("x-http2-");
    private static final AsciiString REQUEST_ID_HEADER = AsciiString.cached(HttpConstants.REQUEST_ID_HEADER);
    private static final AsciiString FORWARDED_PROTO_HEADER = AsciiString.cached(HttpConstants.FORWARDED_PROTO_HEADER);
    private static final AsciiString FORWARDED_HOST_HEADER = AsciiString.cached(HttpConstants.FORWARDED_HOST_HEADER);
    private static final AsciiString FORWARDED_FOR_HEADER = AsciiString.cached(HttpConstants.FORWARDED_FOR_HEADER);
    private static final AsciiString SCHEME_HTTP_VALUE = AsciiString.cached(HttpConstants.SCHEME_HTTP);
    private static final AsciiString SCHEME_HTTPS_VALUE = AsciiString.cached(HttpConstants.SCHEME_HTTPS);
    private static final AsciiString TE_TRAILERS_VALUE = AsciiString.cached(HttpConstants.TE_TRAILERS);
    private static final AsciiString TRACEPARENT_HEADER = AsciiString.cached(W3cTraceContext.TRACEPARENT_HEADER);
    private static final AsciiString TRACESTATE_HEADER = AsciiString.cached(W3cTraceContext.TRACESTATE_HEADER);

    private final NettyHttp2UpstreamClient client;
    private final StreamExchange exchange;
    private boolean pendingFlush;

    NettyHttp2StreamHandler(NettyHttp2UpstreamClient client, StreamExchange exchange) {
        this.client = client;
        this.exchange = exchange;
    }

    @Override
    public void channelRead(ChannelHandlerContext ctx, Object msg) {
        if (exchange.done.get()) {
            ReferenceCountUtil.release(msg);
            return;
        }
        try {
            if (msg instanceof Http2ResetFrame reset) {
                pendingFlush = false;
                client.fail(exchange, new IOException("upstream HTTP/2 RST_STREAM errorCode=" + reset.errorCode()));
                return;
            }
            if (msg instanceof HttpObject object && object.decoderResult().isFailure()) {
                pendingFlush = false;
                client.fail(exchange, new IOException("upstream HTTP/2 decode failed", object.decoderResult().cause()));
                return;
            }
            if (msg instanceof FullHttpResponse full) {
                handleFullResponse(full);
                return;
            }
            if (msg instanceof HttpResponse response) {
                handleResponseHead(response);
                return;
            }
            if (msg instanceof HttpContent content) {
                handleResponseContent(content);
            }
        } finally {
            ReferenceCountUtil.release(msg);
        }
    }

    @Override
    public void channelReadComplete(ChannelHandlerContext ctx) {
        if (pendingFlush) {
            pendingFlush = false;
            flushClientOnEventLoop(exchange.clientCtx);
        }
        ctx.fireChannelReadComplete();
    }

    @Override
    public void exceptionCaught(ChannelHandlerContext ctx, Throwable cause) {
        pendingFlush = false;
        client.fail(exchange, cause);
    }

    @Override
    public void channelInactive(ChannelHandlerContext ctx) {
        pendingFlush = false;
        if (!exchange.done.get()) {
            client.fail(exchange, new IOException("upstream HTTP/2 stream closed unexpectedly"));
        }
    }

    /** 基于 {@link ParsedTarget#parse(String)} 轻量解析 HTTP/2 与 gRPC 目标 URL，消灭热路径 {@link URI#create}。 */
    static ParsedTarget parseTarget(String targetUrl) {
        if (targetUrl == null) {
            throw new NullPointerException("targetUrl must not be null");
        }
        if (targetUrl.startsWith(HTTP_PREFIX) || targetUrl.startsWith(HTTPS_PREFIX)) {
            return ParsedTarget.parse(targetUrl);
        }
        if (targetUrl.startsWith(H2C_PREFIX)) {
            return ParsedTarget.parse(HTTP_PREFIX + targetUrl.substring(H2C_PREFIX.length()));
        }
        if (targetUrl.startsWith(GRPC_PREFIX)) {
            return ParsedTarget.parse(HTTP_PREFIX + targetUrl.substring(GRPC_PREFIX.length()));
        }
        if (targetUrl.startsWith(H2_PREFIX)) {
            return ParsedTarget.parse(HTTPS_PREFIX + targetUrl.substring(H2_PREFIX.length()));
        }
        if (targetUrl.startsWith(GRPCS_PREFIX)) {
            return ParsedTarget.parse(HTTPS_PREFIX + targetUrl.substring(GRPCS_PREFIX.length()));
        }
        int sep = targetUrl.indexOf(SCHEME_SEPARATOR);
        if (sep <= 0) {
            URI uri = URI.create(targetUrl);
            if (uri.getHost() == null || uri.getHost().isBlank()) {
                throw new IllegalArgumentException("missing host");
            }
            GatewaySystemProperties.requireUpstreamScheme(uri.getScheme(), targetUrl, "netty");
            return ParsedTarget.parse(targetUrl);
        }
        String scheme = targetUrl.substring(0, sep);
        GatewaySystemProperties.requireUpstreamScheme(scheme, targetUrl, "netty");
        String prefix = GatewaySystemProperties.isTlsScheme(scheme) ? HTTPS_PREFIX : HTTP_PREFIX;
        return ParsedTarget.parse(prefix + targetUrl.substring(sep + SCHEME_SEPARATOR.length()));
    }

    static boolean isEmptyHttp2Request(HttpRequest inbound, boolean grpc) {
        return !grpc && ProxyHeaderSupport.isEmptyBodyRequest(inbound);
    }

    static DefaultFullHttpRequest buildHttp2EmptyOutboundRequest(
            ChannelHandlerContext clientCtx, HttpRequest inbound,
            ParsedTarget target, GatewayRequestContext requestContext) {
        DefaultFullHttpRequest outbound = new DefaultFullHttpRequest(
                HttpVersion.HTTP_1_1, inbound.method(), target.requestUri(), Unpooled.EMPTY_BUFFER);
        populateHttp2OutboundHeaders(clientCtx, inbound, outbound, target, requestContext, false);
        return outbound;
    }

    static DefaultHttpRequest buildHttp2OutboundRequest(
            ChannelHandlerContext clientCtx, HttpRequest inbound,
            ParsedTarget target, GatewayRequestContext requestContext, boolean grpc) {
        DefaultHttpRequest outbound = new DefaultHttpRequest(
                HttpVersion.HTTP_1_1, inbound.method(), target.requestUri());
        populateHttp2OutboundHeaders(clientCtx, inbound, outbound, target, requestContext, grpc);
        return outbound;
    }

    private static void populateHttp2OutboundHeaders(
            ChannelHandlerContext clientCtx, HttpRequest inbound, HttpRequest outbound,
            ParsedTarget target, GatewayRequestContext requestContext, boolean grpc) {
        HttpHeaders outHeaders = outbound.headers();
        Iterator<Map.Entry<CharSequence, CharSequence>> it = inbound.headers().iteratorCharSequence();
        while (it.hasNext()) {
            Map.Entry<CharSequence, CharSequence> entry = it.next();
            CharSequence name = entry.getKey();
            if (name == null || name.isEmpty() || name.charAt(0) == ':'
                    || AsciiString.regionMatches(name, true, 0, HTTP2_EXTENSION_PREFIX, 0,
                            HTTP2_EXTENSION_PREFIX.length())
                    || HopByHopHeaders.isHopByHop(name)
                    || HopByHopHeaders.isManagedForward(name)
                    || (requestContext != null && isW3cTraceHeader(name))) {
                continue;
            }
            outHeaders.add(name, entry.getValue());
        }
        String requestId = inbound.headers().get(REQUEST_ID_HEADER);
        outHeaders.set(REQUEST_ID_HEADER, requestId == null || requestId.isBlank() ? RequestIds.next() : requestId);
        outHeaders.set(FORWARDED_PROTO_HEADER, SCHEME_HTTP_VALUE);
        String inboundHost = inbound.headers().get(HttpHeaderNames.HOST);
        if (inboundHost != null && !inboundHost.isBlank()) {
            outHeaders.set(FORWARDED_HOST_HEADER, inboundHost);
        }
        String clientIp = ProxyHeaderSupport.clientIp(clientCtx);
        if (clientIp != null && !clientIp.isBlank()) {
            outHeaders.set(FORWARDED_FOR_HEADER, clientIp);
        }
        if (requestContext != null) {
            W3cTraceContext traceContext = requestContext.traceContext();
            outHeaders.set(TRACEPARENT_HEADER, traceContext.outboundTraceparent());
            if (traceContext.traceState() != null) {
                outHeaders.set(TRACESTATE_HEADER, traceContext.traceState());
            }
        }
        outHeaders.set(HttpHeaderNames.HOST, resolveHttp2Authority(target));
        outHeaders.set(
                HttpConversionUtil.ExtensionHeaderNames.SCHEME.text(),
                target.tls() ? SCHEME_HTTPS_VALUE : SCHEME_HTTP_VALUE);
        if (grpc || TE_TRAILERS_VALUE.contentEqualsIgnoreCase(inbound.headers().get(HttpHeaderNames.TE))) {
            outHeaders.set(HttpHeaderNames.TE, TE_TRAILERS_VALUE);
        }
        String contentLength = inbound.headers().get(HttpHeaderNames.CONTENT_LENGTH);
        if (contentLength != null && !contentLength.isBlank()) {
            outHeaders.set(HttpHeaderNames.CONTENT_LENGTH, contentLength);
        }
    }

    private static String resolveHttp2Authority(ParsedTarget target) {
        if (target.tls()) {
            if (target.port() == DEFAULT_HTTPS_PORT) {
                return target.host();
            }
            if (target.port() == DEFAULT_HTTP_PORT) {
                return target.host() + ":" + DEFAULT_HTTP_PORT;
            }
        }
        return target.hostHeader();
    }

    private static boolean isW3cTraceHeader(CharSequence name) {
        return TRACEPARENT_HEADER.contentEqualsIgnoreCase(name) || TRACESTATE_HEADER.contentEqualsIgnoreCase(name);
    }

    private void handleFullResponse(FullHttpResponse full) {
        exchange.statusCode = full.status().code();
        int size = full.content().readableBytes();
        boolean trailersEmpty = full.trailingHeaders().isEmpty();
        if (size == 0 && trailersEmpty) {
            // 单帧 Trailers-Only 响应（如 gRPC 立即返回 grpc-status）：原样回写单帧 HEADERS(END_STREAM)
            pendingFlush = false;
            ProxyHeaderSupport.writeTrailersOnlyResponse(
                    exchange.clientCtx, full, exchange.options.responseHeaderOps());
            client.succeed(exchange, exchange.statusCode);
            return;
        }
        handleResponseHead(full);
        handleResponseContent(full);
    }

    private void handleResponseHead(HttpResponse response) {
        exchange.statusCode = response.status().code();
        exchange.streaming = exchange.grpc || ProxyHeaderSupport.isEventStream(exchange.inbound, response);
        if (exchange.streaming) {
            client.touchStreamIdleTimeout(exchange);
            if (exchange.statusCode < 500) {
                exchange.options.established();
            }
        }
        ProxyHeaderSupport.writeNettyResponseHeaders(
                exchange.clientCtx, response, exchange.streaming, exchange.options.responseHeaderOps());
        if (!exchange.streaming) {
            pendingFlush = true;
        }
    }

    private void handleResponseContent(HttpContent content) {
        int size = content.content().readableBytes();
        if (!exchange.streaming && exchange.received > GatewayDefaults.MAX_RESPONSE_BODY_BYTES - size) {
            pendingFlush = false;
            client.fail(exchange, new HttpProxyClient.ResponseTooLargeException(
                    GatewayDefaults.MAX_RESPONSE_BODY_BYTES));
            return;
        }
        exchange.received += size;
        if (exchange.streaming) {
            client.touchStreamIdleTimeout(exchange);
        }
        if (content instanceof LastHttpContent lastContent) {
            // 末块与 body、trailingHeaders 合并为单次 writeAndFlush，消除小响应双帧双 flush
            pendingFlush = false;
            LastHttpContent merged = buildLastContent(lastContent, size);
            ProxyHeaderSupport.writeOnEventLoop(exchange.clientCtx, merged, true);
            client.succeed(exchange, exchange.statusCode);
            return;
        }
        if (size > 0) {
            // 非末块直接 retain 透传，并在 channelReadComplete() 合并 flush
            ProxyHeaderSupport.writeOnEventLoop(exchange.clientCtx, content.retain(), false);
            pendingFlush = true;
        }
    }

    private static LastHttpContent buildLastContent(LastHttpContent source, int readableBytes) {
        boolean trailersEmpty = source.trailingHeaders().isEmpty();
        if (readableBytes == 0 && trailersEmpty) {
            return LastHttpContent.EMPTY_LAST_CONTENT;
        }
        DefaultLastHttpContent merged = new DefaultLastHttpContent(
                readableBytes > 0 ? source.content().retain() : Unpooled.EMPTY_BUFFER);
        if (!trailersEmpty) {
            Iterator<Map.Entry<CharSequence, CharSequence>> it = source.trailingHeaders().iteratorCharSequence();
            while (it.hasNext()) {
                Map.Entry<CharSequence, CharSequence> entry = it.next();
                if (!HopByHopHeaders.isHopByHop(entry.getKey())) {
                    merged.trailingHeaders().add(entry.getKey(), entry.getValue());
                }
            }
        }
        return merged;
    }

    private static void flushClientOnEventLoop(ChannelHandlerContext clientCtx) {
        EventLoop loop = clientCtx.channel().eventLoop();
        if (loop == null || loop.inEventLoop()) {
            clientCtx.flush();
        } else {
            loop.execute(clientCtx::flush);
        }
    }

    static final class StreamExchange {
        final ChannelHandlerContext clientCtx;
        final HttpRequest inbound;
        final String targetUrl;
        final ParsedTarget target;
        final InboundBodyPipe body;
        final boolean writeClientError;
        final boolean grpc;
        final ProxyOptions options;
        final int streamIdleSeconds;
        final long startNanos;
        final CompletableFuture<HttpProxyClient.ProxyResult> result;
        final AtomicBoolean done = new AtomicBoolean();
        volatile Http2StreamChannel stream;
        volatile Timeout timeout;
        volatile Timeout streamIdleTimeout;
        volatile int statusCode = 502;
        volatile boolean streaming;
        boolean outboundFlushed;
        int received;

        StreamExchange(
                ChannelHandlerContext clientCtx, HttpRequest inbound, String targetUrl, ParsedTarget target,
                InboundBodyPipe body, boolean writeClientError, boolean grpc, ProxyOptions options,
                int streamIdleSeconds, long startNanos, CompletableFuture<HttpProxyClient.ProxyResult> result) {
            this.clientCtx = clientCtx;
            this.inbound = inbound;
            this.targetUrl = targetUrl;
            this.target = target;
            this.body = body;
            this.writeClientError = writeClientError;
            this.grpc = grpc;
            this.options = options;
            this.streamIdleSeconds = streamIdleSeconds;
            this.startNanos = startNanos;
            this.result = result;
        }

        void cancelTimeouts() {
            Timeout reqTimeout = timeout;
            if (reqTimeout != null) {
                reqTimeout.cancel();
            }
            Timeout idleTimeout = streamIdleTimeout;
            if (idleTimeout != null) {
                idleTimeout.cancel();
            }
        }
    }
}
