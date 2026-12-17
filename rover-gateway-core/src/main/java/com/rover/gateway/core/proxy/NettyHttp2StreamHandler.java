package com.rover.gateway.core.proxy;

import com.rover.common.constants.HttpConstants;
import com.rover.gateway.core.config.GatewayDefaults;
import com.rover.gateway.core.config.GatewaySystemProperties;
import com.rover.gateway.core.filter.GatewayRequestContext;
import com.rover.gateway.core.server.GatewayHttpServerHandler;
import com.rover.gateway.core.trace.W3cTraceContext;
import io.netty.buffer.ByteBuf;
import io.netty.buffer.Unpooled;
import io.netty.channel.Channel;
import io.netty.channel.ChannelHandlerContext;
import io.netty.channel.ChannelInboundHandlerAdapter;
import io.netty.channel.EventLoop;
import io.netty.handler.codec.http.DefaultFullHttpResponse;
import io.netty.handler.codec.http.DefaultHttpContent;
import io.netty.handler.codec.http.DefaultHttpHeaders;
import io.netty.handler.codec.http.DefaultHttpResponse;
import io.netty.handler.codec.http.DefaultLastHttpContent;
import io.netty.handler.codec.http.EmptyHttpHeaders;
import io.netty.handler.codec.http.HttpContent;
import io.netty.handler.codec.http.HttpHeaderNames;
import io.netty.handler.codec.http.HttpHeaderValues;
import io.netty.handler.codec.http.HttpHeaders;
import io.netty.handler.codec.http.HttpMethod;
import io.netty.handler.codec.http.HttpRequest;
import io.netty.handler.codec.http.HttpResponseStatus;
import io.netty.handler.codec.http.HttpVersion;
import io.netty.handler.codec.http.LastHttpContent;
import io.netty.handler.codec.http2.DefaultHttp2DataFrame;
import io.netty.handler.codec.http2.DefaultHttp2Headers;
import io.netty.handler.codec.http2.DefaultHttp2HeadersFrame;
import io.netty.handler.codec.http2.Http2DataFrame;
import io.netty.handler.codec.http2.Http2Headers;
import io.netty.handler.codec.http2.Http2HeadersFrame;
import io.netty.handler.codec.http2.Http2ResetFrame;
import io.netty.handler.codec.http2.Http2StreamChannel;
import io.netty.util.AsciiString;
import io.netty.util.ReferenceCountUtil;
import io.netty.util.Timeout;
import java.io.IOException;
import java.net.URI;
import java.util.Iterator;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * 出站 HTTP/2 原生帧处理器与请求头直构器（完全绕过出站 {@code Http2StreamFrameToHttpObjectCodec}）：
 * <ul>
 *   <li>直接构造 {@link DefaultHttp2Headers}{@code (false)} 发送 {@link Http2HeadersFrame}/{@link Http2DataFrame}，
 *       彻底消灭 {@code HttpConversionUtil.toLowercaseMap} 与二次头校验；</li>
 *   <li>直接消费上游回传的 {@link Http2HeadersFrame}（含初始头、Trailers-Only 与尾部 Trailers）与
 *       {@link Http2DataFrame}，全程使用 {@code voidPromise()}、{@code DefaultHttpHeaders(false)} 与
 *       {@link EmptyHttpHeaders#INSTANCE}；</li>
 *   <li>结合 {@link #channelReadComplete} 合并同批多帧 {@code clientCtx.flush()}，兼顾单次 {@code writev}
 *       吞吐与 gRPC 双向流 / SSE 实时回包不死锁。</li>
 * </ul>
 */
final class NettyHttp2StreamHandler extends ChannelInboundHandlerAdapter {

    private static final int DEFAULT_HTTP_PORT = 80;
    private static final int DEFAULT_HTTPS_PORT = 443;
    private static final int INFORMATIONAL_STATUS_MIN = 100;
    private static final int INFORMATIONAL_STATUS_MAX = 200;
    private static final int ASCII_CASE_OFFSET = 'a' - 'A';
    private static final String SCHEME_SEPARATOR = "://";
    private static final String HTTP_PREFIX = "http://";
    private static final String HTTPS_PREFIX = "https://";
    private static final String H2C_PREFIX = "h2c://";
    private static final String H2_PREFIX = "h2://";
    private static final String GRPC_PREFIX = "grpc://";
    private static final String GRPCS_PREFIX = "grpcs://";
    private static final String EVENT_STREAM_MEDIA_TYPE = "text/event-stream";

    private static final AsciiString HTTP2_EXTENSION_PREFIX = AsciiString.cached("x-http2-");
    private static final AsciiString PROXY_CONNECTION_HEADER = AsciiString.cached("proxy-connection");
    private static final AsciiString HTTP2_SETTINGS_HEADER = AsciiString.cached("http2-settings");
    private static final AsciiString REQUEST_ID_HEADER =
            AsciiString.cached(HttpConstants.REQUEST_ID_HEADER.toLowerCase(Locale.ROOT));
    private static final AsciiString FORWARDED_PROTO_HEADER =
            AsciiString.cached(HttpConstants.FORWARDED_PROTO_HEADER.toLowerCase(Locale.ROOT));
    private static final AsciiString FORWARDED_HOST_HEADER =
            AsciiString.cached(HttpConstants.FORWARDED_HOST_HEADER.toLowerCase(Locale.ROOT));
    private static final AsciiString FORWARDED_FOR_HEADER =
            AsciiString.cached(HttpConstants.FORWARDED_FOR_HEADER.toLowerCase(Locale.ROOT));
    private static final AsciiString SCHEME_HTTP_VALUE = AsciiString.cached(HttpConstants.SCHEME_HTTP);
    private static final AsciiString SCHEME_HTTPS_VALUE = AsciiString.cached(HttpConstants.SCHEME_HTTPS);
    private static final AsciiString TE_TRAILERS_VALUE = AsciiString.cached(HttpConstants.TE_TRAILERS);
    private static final AsciiString ZERO_CONTENT_LENGTH = AsciiString.cached("0");
    private static final AsciiString TRACEPARENT_HEADER =
            AsciiString.cached(W3cTraceContext.TRACEPARENT_HEADER.toLowerCase(Locale.ROOT));
    private static final AsciiString TRACESTATE_HEADER =
            AsciiString.cached(W3cTraceContext.TRACESTATE_HEADER.toLowerCase(Locale.ROOT));
    private static final AsciiString X_API_KEY_HEADER = AsciiString.cached("x-api-key");
    private static final AsciiString GRPC_TIMEOUT_HEADER = AsciiString.cached("grpc-timeout");
    private static final AsciiString GRPC_ENCODING_HEADER = AsciiString.cached("grpc-encoding");
    private static final AsciiString GRPC_ACCEPT_ENCODING_HEADER = AsciiString.cached("grpc-accept-encoding");
    private static final AsciiString[] COMMON_LOWER_HEADERS = {
            HttpHeaderNames.DATE, HttpHeaderNames.RANGE, HttpHeaderNames.ACCEPT, HttpHeaderNames.COOKIE,
            HttpHeaderNames.ORIGIN, HttpHeaderNames.PRAGMA, HttpHeaderNames.REFERER, X_API_KEY_HEADER,
            HttpHeaderNames.USER_AGENT, HttpHeaderNames.CONTENT_TYPE, GRPC_TIMEOUT_HEADER,
            HttpHeaderNames.AUTHORIZATION, HttpHeaderNames.CACHE_CONTROL, GRPC_ENCODING_HEADER,
            HttpHeaderNames.IF_NONE_MATCH, HttpHeaderNames.ACCEPT_LANGUAGE,
            HttpHeaderNames.IF_MODIFIED_SINCE, GRPC_ACCEPT_ENCODING_HEADER
    };
    private static final int MAX_COMMON_HEADER_LEN = 20;
    private static final AsciiString[][] COMMON_LOWER_BY_LEN = buildCommonHeadersByLength();

    private final NettyHttp2UpstreamClient client;
    private final StreamExchange exchange;
    private boolean responseHeadersReceived;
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
            if (msg instanceof Http2HeadersFrame headersFrame) {
                handleHeadersFrame(headersFrame);
                return;
            }
            if (msg instanceof Http2DataFrame dataFrame) {
                handleDataFrame(dataFrame);
                return;
            }
            if (msg instanceof Http2ResetFrame reset) {
                pendingFlush = false;
                client.fail(exchange, new IOException("upstream HTTP/2 RST_STREAM errorCode=" + reset.errorCode()));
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

    /**
     * 直接构造原生 {@link Http2Headers}（跳过二次校验）：单趟扫描入站头并完成 RFC 7540/9113
     * 伪头组装、hop-by-hop 过滤、全小写头名映射、{@code te: trailers} 规则及 W3C 链路透传。
     */
    static Http2Headers buildHttp2OutboundHeaders(
            ChannelHandlerContext clientCtx, HttpRequest inbound,
            ParsedTarget target, GatewayRequestContext requestContext, boolean grpc) {
        DefaultHttp2Headers outHeaders = new DefaultHttp2Headers(false);
        outHeaders.method(inbound.method().asciiName());
        outHeaders.scheme(target.tls() ? SCHEME_HTTPS_VALUE : SCHEME_HTTP_VALUE);
        outHeaders.authority(resolveHttp2Authority(target));
        outHeaders.path(target.requestUri());

        CharSequence requestId = null;
        CharSequence inboundHost = null;
        CharSequence inboundTe = null;
        CharSequence contentLength = null;

        Iterator<Map.Entry<CharSequence, CharSequence>> it = inbound.headers().iteratorCharSequence();
        while (it.hasNext()) {
            Map.Entry<CharSequence, CharSequence> entry = it.next();
            CharSequence name = entry.getKey();
            if (name == null || name.isEmpty() || name.charAt(0) == ':'
                    || isHttp2ExtensionOrForbidden(name)
                    || (requestContext != null && isW3cTraceHeader(name))) {
                continue;
            }
            if (HopByHopHeaders.isHopByHop(name)) {
                if (inboundHost == null && HttpHeaderNames.HOST.contentEqualsIgnoreCase(name)) {
                    inboundHost = entry.getValue();
                } else if (inboundTe == null && HttpHeaderNames.TE.contentEqualsIgnoreCase(name)) {
                    inboundTe = entry.getValue();
                } else if (contentLength == null && HttpHeaderNames.CONTENT_LENGTH.contentEqualsIgnoreCase(name)) {
                    contentLength = entry.getValue();
                }
                continue;
            }
            if (HopByHopHeaders.isManagedForward(name)) {
                if (requestId == null && REQUEST_ID_HEADER.contentEqualsIgnoreCase(name)) {
                    requestId = entry.getValue();
                }
                continue;
            }
            outHeaders.add(toLowerCaseHeaderName(name), entry.getValue());
        }

        outHeaders.add(REQUEST_ID_HEADER, isBlank(requestId) ? RequestIds.next() : requestId);
        outHeaders.add(FORWARDED_PROTO_HEADER, SCHEME_HTTP_VALUE);
        if (!isBlank(inboundHost)) {
            outHeaders.add(FORWARDED_HOST_HEADER, inboundHost);
        }
        String clientIp = ProxyHeaderSupport.clientIp(clientCtx);
        if (clientIp != null && !clientIp.isBlank()) {
            outHeaders.add(FORWARDED_FOR_HEADER, clientIp);
        }
        if (requestContext != null) {
            W3cTraceContext traceContext = requestContext.traceContext();
            outHeaders.add(TRACEPARENT_HEADER, traceContext.outboundTraceparent());
            if (traceContext.traceState() != null) {
                outHeaders.add(TRACESTATE_HEADER, traceContext.traceState());
            }
        }
        if (grpc || (inboundTe != null && TE_TRAILERS_VALUE.contentEqualsIgnoreCase(inboundTe))) {
            outHeaders.add(HttpHeaderNames.TE, TE_TRAILERS_VALUE);
        }
        if (!isBlank(contentLength)) {
            outHeaders.add(HttpHeaderNames.CONTENT_LENGTH, contentLength);
        }
        return outHeaders;
    }

    /** 将入站请求的尾部 Trailers 转为合法全小写 {@link Http2Headers}（过滤伪头与 hop-by-hop 头）。 */
    static Http2Headers buildHttp2OutboundTrailers(HttpHeaders trailingHeaders) {
        DefaultHttp2Headers trailers = new DefaultHttp2Headers(false);
        Iterator<Map.Entry<CharSequence, CharSequence>> it = trailingHeaders.iteratorCharSequence();
        while (it.hasNext()) {
            Map.Entry<CharSequence, CharSequence> entry = it.next();
            CharSequence name = entry.getKey();
            if (name == null || name.isEmpty() || name.charAt(0) == ':'
                    || isHttp2ExtensionOrForbidden(name)
                    || HopByHopHeaders.isHopByHop(name)) {
                continue;
            }
            trailers.add(toLowerCaseHeaderName(name), entry.getValue());
        }
        return trailers;
    }

    /**
     * 将头名规范为 HTTP/2 要求的全小写 {@link CharSequence}：
     * 已全小写直接零分配原样返回；常见混合大小写头命中常量表零分配返回；其余单次 byte[] 转小写。
     */
    static CharSequence toLowerCaseHeaderName(CharSequence name) {
        int len = name.length();
        int firstUpper = -1;
        for (int i = 0; i < len; i++) {
            char c = name.charAt(i);
            if (c >= 'A' && c <= 'Z') {
                firstUpper = i;
                break;
            }
        }
        if (firstUpper < 0) {
            return name;
        }
        AsciiString common = matchCommonLowerHeaderName(name, len);
        if (common != null) {
            return common;
        }
        byte[] lower = new byte[len];
        for (int i = 0; i < firstUpper; i++) {
            lower[i] = (byte) name.charAt(i);
        }
        for (int i = firstUpper; i < len; i++) {
            char c = name.charAt(i);
            lower[i] = (byte) (c >= 'A' && c <= 'Z' ? c + ASCII_CASE_OFFSET : c);
        }
        return new AsciiString(lower, false);
    }

    private static AsciiString matchCommonLowerHeaderName(CharSequence name, int len) {
        if (len > MAX_COMMON_HEADER_LEN) {
            return null;
        }
        AsciiString[] bucket = COMMON_LOWER_BY_LEN[len];
        if (bucket == null) {
            return null;
        }
        for (AsciiString candidate : bucket) {
            if (candidate.contentEqualsIgnoreCase(name)) {
                return candidate;
            }
        }
        return null;
    }

    private static AsciiString[][] buildCommonHeadersByLength() {
        AsciiString[][] table = new AsciiString[MAX_COMMON_HEADER_LEN + 1][];
        int[] counts = new int[MAX_COMMON_HEADER_LEN + 1];
        for (AsciiString header : COMMON_LOWER_HEADERS) {
            counts[header.length()]++;
        }
        for (int len = 0; len <= MAX_COMMON_HEADER_LEN; len++) {
            if (counts[len] > 0) {
                table[len] = new AsciiString[counts[len]];
                counts[len] = 0;
            }
        }
        for (AsciiString header : COMMON_LOWER_HEADERS) {
            int len = header.length();
            table[len][counts[len]++] = header;
        }
        return table;
    }

    /** 将入站请求体分片直接写为原生 {@link DefaultHttp2DataFrame}（末块附带 Trailers 时自动补尾帧），全程 {@code voidPromise()}。 */
    static void writeOutboundChunkOnEventLoop(
            StreamExchange exchange, Channel stream, HttpContent chunk, int flushThresholdBytes) {
        if (exchange.done.get() || !stream.isActive()) {
            chunk.release();
            return;
        }
        ByteBuf content = chunk.content();
        int readable = content.readableBytes();
        if (chunk instanceof LastHttpContent last) {
            HttpHeaders trailingHeaders = last.trailingHeaders();
            Http2Headers h2Trailers = trailingHeaders == null || trailingHeaders.isEmpty()
                    ? null
                    : buildHttp2OutboundTrailers(trailingHeaders);
            ByteBuf payload = readable > 0 ? content.retain() : Unpooled.EMPTY_BUFFER;
            last.release();
            exchange.pendingOutboundBytes = 0;
            exchange.outboundFlushed = true;
            if (h2Trailers != null && !h2Trailers.isEmpty()) {
                if (readable > 0) {
                    stream.write(new DefaultHttp2DataFrame(payload, false), stream.voidPromise());
                }
                stream.writeAndFlush(new DefaultHttp2HeadersFrame(h2Trailers, true), stream.voidPromise());
                return;
            }
            stream.writeAndFlush(new DefaultHttp2DataFrame(payload, true), stream.voidPromise());
            return;
        }
        if (readable == 0) {
            chunk.release();
            return;
        }
        ByteBuf payload = content.retain();
        chunk.release();
        DefaultHttp2DataFrame dataFrame = new DefaultHttp2DataFrame(payload, false);
        exchange.pendingOutboundBytes += readable;
        if (exchange.pendingOutboundBytes >= flushThresholdBytes) {
            exchange.pendingOutboundBytes = 0;
            exchange.outboundFlushed = true;
            stream.writeAndFlush(dataFrame, stream.voidPromise());
        } else {
            stream.write(dataFrame, stream.voidPromise());
        }
    }

    static void flushOutboundIfPending(StreamExchange exchange, Channel stream) {
        if (!exchange.done.get() && stream.isActive() && exchange.pendingOutboundBytes > 0) {
            exchange.pendingOutboundBytes = 0;
            exchange.outboundFlushed = true;
            stream.flush();
        }
    }

    private void handleHeadersFrame(Http2HeadersFrame frame) {
        if (!responseHeadersReceived) {
            handleInitialResponseHeaders(frame);
            return;
        }
        handleTrailingHeaders(frame);
    }

    private void handleInitialResponseHeaders(Http2HeadersFrame frame) {
        Http2Headers h2Headers = frame.headers();
        CharSequence statusSeq = h2Headers.status();
        if (statusSeq == null) {
            pendingFlush = false;
            client.fail(exchange, new IOException("upstream HTTP/2 response missing :status"));
            return;
        }
        HttpResponseStatus status = parseStatus(statusSeq);
        if (status == null) {
            pendingFlush = false;
            client.fail(exchange, new IOException("upstream HTTP/2 invalid :status=" + statusSeq));
            return;
        }
        int statusCode = status.code();
        if (statusCode >= INFORMATIONAL_STATUS_MIN && statusCode < INFORMATIONAL_STATUS_MAX && !frame.isEndStream()) {
            // 跳过 1xx 信息响应头（如 100 Continue / 103 Early Hints），等待最终响应头
            return;
        }
        responseHeadersReceived = true;
        exchange.statusCode = statusCode;

        DefaultHttpHeaders outHeaders = new DefaultHttpHeaders(false);
        CharSequence contentLength = null;
        CharSequence contentType = null;
        for (Map.Entry<CharSequence, CharSequence> entry : h2Headers) {
            CharSequence name = entry.getKey();
            if (name == null || name.isEmpty() || name.charAt(0) == ':' || isHttp2ExtensionOrForbidden(name)) {
                continue;
            }
            if (HopByHopHeaders.isHopByHop(name)) {
                if (contentLength == null && HttpHeaderNames.CONTENT_LENGTH.contentEqualsIgnoreCase(name)) {
                    contentLength = entry.getValue();
                }
                continue;
            }
            if (contentType == null && HttpHeaderNames.CONTENT_TYPE.contentEqualsIgnoreCase(name)) {
                contentType = entry.getValue();
            }
            outHeaders.add(name, entry.getValue());
        }
        ProxyHeaderSupport.applyResponseHeaderOps(outHeaders, exchange.options.responseHeaderOps());
        boolean inboundH2 = ProxyHeaderSupport.isHttp2Channel(exchange.clientCtx);

        if (frame.isEndStream()) {
            // 单帧响应（gRPC Trailers-Only / 204 / HEAD / 空体 200）：原样回写单帧 HEADERS(END_STREAM)
            if (contentLength != null) {
                outHeaders.set(HttpHeaderNames.CONTENT_LENGTH, contentLength);
            } else if (!inboundH2 && statusCode >= INFORMATIONAL_STATUS_MAX
                    && statusCode != 204 && statusCode != 304
                    && !HttpMethod.HEAD.equals(exchange.inbound.method())) {
                outHeaders.set(HttpHeaderNames.CONTENT_LENGTH, ZERO_CONTENT_LENGTH);
            }
            DefaultFullHttpResponse full = new DefaultFullHttpResponse(
                    HttpVersion.HTTP_1_1, status, Unpooled.EMPTY_BUFFER, outHeaders, EmptyHttpHeaders.INSTANCE);
            pendingFlush = false;
            ProxyHeaderSupport.markResponseStarted(exchange.clientCtx, statusCode);
            writeFinalToClient(exchange.clientCtx, full, exchange.options.requestContext());
            client.succeed(exchange, statusCode);
            return;
        }

        exchange.streaming = exchange.grpc || isEventStream(exchange.inbound, statusCode, contentType);
        if (exchange.streaming) {
            client.touchStreamIdleTimeout(exchange);
            if (statusCode < 500) {
                exchange.options.established();
            }
        }
        if (exchange.streaming && !inboundH2) {
            outHeaders.set(HttpHeaderNames.TRANSFER_ENCODING, HttpHeaderValues.CHUNKED);
        } else if (!exchange.streaming) {
            if (contentLength != null) {
                outHeaders.set(HttpHeaderNames.CONTENT_LENGTH, contentLength);
            } else if (!inboundH2) {
                outHeaders.set(HttpHeaderNames.TRANSFER_ENCODING, HttpHeaderValues.CHUNKED);
            }
        }

        DefaultHttpResponse response = new DefaultHttpResponse(HttpVersion.HTTP_1_1, status, outHeaders);
        ProxyHeaderSupport.markResponseStarted(exchange.clientCtx, statusCode);
        // 先 write 入队，若同批随后到达末帧则合并为单次 flush；否则由 channelReadComplete 立即刷出（双向流/SSE 零死锁）
        writeToClientVoid(exchange.clientCtx, response);
        pendingFlush = true;
    }

    private void handleTrailingHeaders(Http2HeadersFrame frame) {
        pendingFlush = false;
        HttpHeaders trailers = copyHttp2Trailers(frame.headers());
        LastHttpContent last = trailers.isEmpty()
                ? LastHttpContent.EMPTY_LAST_CONTENT
                : new DefaultLastHttpContent(Unpooled.EMPTY_BUFFER, trailers);
        writeFinalToClient(exchange.clientCtx, last, exchange.options.requestContext());
        client.succeed(exchange, exchange.statusCode);
    }

    private void handleDataFrame(Http2DataFrame frame) {
        if (!responseHeadersReceived) {
            pendingFlush = false;
            client.fail(exchange, new IOException("upstream HTTP/2 DATA received before HEADERS"));
            return;
        }
        ByteBuf content = frame.content();
        int size = content.readableBytes();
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
        if (frame.isEndStream()) {
            pendingFlush = false;
            LastHttpContent last = size > 0
                    ? new DefaultLastHttpContent(content.retain(), EmptyHttpHeaders.INSTANCE)
                    : LastHttpContent.EMPTY_LAST_CONTENT;
            writeFinalToClient(exchange.clientCtx, last, exchange.options.requestContext());
            client.succeed(exchange, exchange.statusCode);
            return;
        }
        if (size > 0) {
            writeToClientVoid(exchange.clientCtx, new DefaultHttpContent(content.retain()));
            pendingFlush = true;
        }
    }

    private static HttpHeaders copyHttp2Trailers(Http2Headers source) {
        if (source.isEmpty()) {
            return EmptyHttpHeaders.INSTANCE;
        }
        DefaultHttpHeaders trailers = new DefaultHttpHeaders(false);
        for (Map.Entry<CharSequence, CharSequence> entry : source) {
            CharSequence name = entry.getKey();
            if (name == null || name.isEmpty() || name.charAt(0) == ':'
                    || isHttp2ExtensionOrForbidden(name)
                    || HopByHopHeaders.isHopByHop(name)) {
                continue;
            }
            trailers.add(name, entry.getValue());
        }
        return trailers.isEmpty() ? EmptyHttpHeaders.INSTANCE : trailers;
    }

    private static HttpResponseStatus parseStatus(CharSequence statusSeq) {
        if (statusSeq.length() != 3) {
            return null;
        }
        char c0 = statusSeq.charAt(0);
        char c1 = statusSeq.charAt(1);
        char c2 = statusSeq.charAt(2);
        if (c0 == '2' && c1 == '0' && c2 == '0') {
            return HttpResponseStatus.OK;
        }
        if (c0 < '1' || c0 > '5' || c1 < '0' || c1 > '9' || c2 < '0' || c2 > '9') {
            return null;
        }
        int code = (c0 - '0') * 100 + (c1 - '0') * 10 + (c2 - '0');
        return HttpResponseStatus.valueOf(code);
    }

    private static boolean isEventStream(HttpRequest request, int statusCode, CharSequence contentType) {
        if (contentType == null
                || HttpMethod.HEAD.equals(request.method())
                || statusCode < INFORMATIONAL_STATUS_MAX
                || statusCode == 204 || statusCode == 205 || statusCode == 304) {
            return false;
        }
        int start = 0;
        int end = contentType.length();
        while (start < end && contentType.charAt(start) <= ' ') {
            start++;
        }
        int semi = start;
        while (semi < end && contentType.charAt(semi) != ';') {
            semi++;
        }
        int mediaEnd = semi;
        while (mediaEnd > start && contentType.charAt(mediaEnd - 1) <= ' ') {
            mediaEnd--;
        }
        int mediaLen = mediaEnd - start;
        return mediaLen == EVENT_STREAM_MEDIA_TYPE.length()
                && AsciiString.regionMatchesAscii(contentType, true, start, EVENT_STREAM_MEDIA_TYPE, 0, mediaLen);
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

    private static boolean isHttp2ExtensionOrForbidden(CharSequence name) {
        int len = name.length();
        if (len >= HTTP2_EXTENSION_PREFIX.length()
                && AsciiString.regionMatches(name, true, 0, HTTP2_EXTENSION_PREFIX, 0,
                        HTTP2_EXTENSION_PREFIX.length())) {
            return true;
        }
        if (len == PROXY_CONNECTION_HEADER.length() && PROXY_CONNECTION_HEADER.contentEqualsIgnoreCase(name)) {
            return true;
        }
        return len == HTTP2_SETTINGS_HEADER.length() && HTTP2_SETTINGS_HEADER.contentEqualsIgnoreCase(name);
    }

    private static boolean isW3cTraceHeader(CharSequence name) {
        return TRACEPARENT_HEADER.contentEqualsIgnoreCase(name) || TRACESTATE_HEADER.contentEqualsIgnoreCase(name);
    }

    private static boolean isBlank(CharSequence value) {
        if (value == null) {
            return true;
        }
        for (int i = 0; i < value.length(); i++) {
            if (!Character.isWhitespace(value.charAt(i))) {
                return false;
            }
        }
        return true;
    }

    private static void writeToClientVoid(ChannelHandlerContext clientCtx, Object msg) {
        EventLoop loop = clientCtx.channel().eventLoop();
        if (loop == null || loop.inEventLoop()) {
            clientCtx.write(msg, clientCtx.voidPromise());
        } else {
            loop.execute(() -> clientCtx.write(msg, clientCtx.voidPromise()));
        }
    }

    private static void writeFinalToClient(
            ChannelHandlerContext clientCtx, Object msg, GatewayRequestContext requestContext) {
        EventLoop loop = clientCtx.channel().eventLoop();
        if (loop == null || loop.inEventLoop()) {
            releaseInboundSlot(clientCtx, requestContext);
            clientCtx.writeAndFlush(msg, clientCtx.voidPromise());
            return;
        }
        loop.execute(() -> {
            releaseInboundSlot(clientCtx, requestContext);
            clientCtx.writeAndFlush(msg, clientCtx.voidPromise());
        });
    }

    private static void releaseInboundSlot(
            ChannelHandlerContext clientCtx, GatewayRequestContext requestContext) {
        if (requestContext != null) {
            requestContext.releaseInboundSlot();
            return;
        }
        if (clientCtx != null && clientCtx.handler() instanceof GatewayHttpServerHandler serverHandler) {
            serverHandler.releaseActiveSlotBeforeFinalWrite(clientCtx.channel());
        }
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
        int pendingOutboundBytes;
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
