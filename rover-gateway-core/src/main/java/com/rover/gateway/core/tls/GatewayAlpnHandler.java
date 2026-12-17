package com.rover.gateway.core.tls;

import com.rover.common.util.Checks;
import io.netty.buffer.ByteBuf;
import io.netty.buffer.ByteBufAllocator;
import io.netty.channel.Channel;
import io.netty.channel.ChannelConfig;
import io.netty.channel.ChannelHandler;
import io.netty.channel.ChannelHandlerContext;
import io.netty.channel.ChannelInitializer;
import io.netty.channel.ChannelPipeline;
import io.netty.channel.RecvByteBufAllocator;
import io.netty.handler.codec.DefaultHeaders;
import io.netty.handler.codec.EncoderException;
import io.netty.handler.codec.http.DefaultFullHttpRequest;
import io.netty.handler.codec.http.DefaultHttpContent;
import io.netty.handler.codec.http.DefaultHttpHeaders;
import io.netty.handler.codec.http.DefaultHttpRequest;
import io.netty.handler.codec.http.DefaultLastHttpContent;
import io.netty.handler.codec.http.EmptyHttpHeaders;
import io.netty.handler.codec.http.FullHttpMessage;
import io.netty.handler.codec.http.FullHttpResponse;
import io.netty.handler.codec.http.HttpContent;
import io.netty.handler.codec.http.HttpHeaderNames;
import io.netty.handler.codec.http.HttpHeaderValues;
import io.netty.handler.codec.http.HttpHeaders;
import io.netty.handler.codec.http.HttpMethod;
import io.netty.handler.codec.http.HttpObject;
import io.netty.handler.codec.http.HttpResponse;
import io.netty.handler.codec.http.HttpStatusClass;
import io.netty.handler.codec.http.HttpVersion;
import io.netty.handler.codec.http.LastHttpContent;
import io.netty.handler.codec.http2.DefaultHttp2DataFrame;
import io.netty.handler.codec.http2.DefaultHttp2Headers;
import io.netty.handler.codec.http2.DefaultHttp2HeadersFrame;
import io.netty.handler.codec.http2.DefaultHttp2WindowUpdateFrame;
import io.netty.handler.codec.http2.Http2DataFrame;
import io.netty.handler.codec.http2.Http2FrameCodec;
import io.netty.handler.codec.http2.Http2FrameCodecBuilder;
import io.netty.handler.codec.http2.Http2Headers;
import io.netty.handler.codec.http2.Http2HeadersFrame;
import io.netty.handler.codec.http2.Http2MultiplexHandler;
import io.netty.handler.codec.http2.Http2Settings;
import io.netty.handler.codec.http2.Http2Stream;
import io.netty.handler.codec.http2.Http2StreamFrame;
import io.netty.handler.codec.http2.Http2StreamFrameToHttpObjectCodec;
import io.netty.handler.codec.http2.HttpConversionUtil;
import io.netty.handler.ssl.ApplicationProtocolNames;
import io.netty.handler.ssl.ApplicationProtocolNegotiationHandler;
import io.netty.buffer.Unpooled;
import io.netty.util.AsciiString;
import io.netty.util.UncheckedBooleanSupplier;
import java.util.Iterator;
import java.util.List;
import java.util.Map;
import java.util.function.Consumer;
import lombok.extern.slf4j.Slf4j;

/**
 * TLS 握手完成后的 ALPN 协议分流处理器：
 * <ul>
 *   <li>协商为 {@code h2}：装配 {@code Http2FrameCodec + Http2MultiplexHandler}，每条流复用全局
 *       {@code @Sharable} 单例 {@code Http2StreamFrameToHttpObjectCodec(true)} 接入现有 HTTP 过滤器与代理管道；</li>
 *   <li>协商为 {@code http/1.1} 或对端未发 ALPN：回退至标准 HTTP/1.1 管道。</li>
 * </ul>
 */
@Slf4j
public final class GatewayAlpnHandler extends ApplicationProtocolNegotiationHandler {

    /** 单条入站 HTTP/2 流初始流控窗口：1 MiB（默认 65 KiB 的 16 倍）。 */
    static final int INITIAL_STREAM_WINDOW_BYTES = 1024 * 1024;
    /** 入站 HTTP/2 连接级流控窗口：4 MiB。 */
    static final int CONNECTION_WINDOW_BYTES = 4 * 1024 * 1024;
    /** 入站单帧最大载荷：64 KiB。 */
    static final int MAX_FRAME_SIZE_BYTES = 65_536;
    /** 单连接最大并发流数。 */
    static final long MAX_CONCURRENT_STREAMS = 1024L;

    /** 高频 HTTP/2 与 gRPC 预编译全小写 AsciiString 常量表，消除热路径编解码重复分配。 */
    public static final AsciiString CONTENT_TYPE_GRPC = AsciiString.cached("application/grpc");
    public static final AsciiString TE_TRAILERS = AsciiString.cached("trailers");
    public static final AsciiString GRPC_STATUS_HEADER = AsciiString.cached("grpc-status");
    public static final AsciiString GRPC_STATUS_OK = AsciiString.cached("0");
    public static final AsciiString GRPC_MESSAGE_HEADER = AsciiString.cached("grpc-message");
    public static final AsciiString GRPC_TIMEOUT_HEADER = AsciiString.cached("grpc-timeout");
    public static final AsciiString GRPC_ENCODING_HEADER = AsciiString.cached("grpc-encoding");
    public static final AsciiString GRPC_ACCEPT_ENCODING_HEADER = AsciiString.cached("grpc-accept-encoding");
    public static final AsciiString SCHEME_HTTP = AsciiString.cached("http");
    public static final AsciiString SCHEME_HTTPS = AsciiString.cached("https");
    private static final AsciiString HTTP2_SCHEME_HEADER = HttpConversionUtil.ExtensionHeaderNames.SCHEME.text();
    private static final AsciiString X_API_KEY_HEADER = AsciiString.cached("x-api-key");
    private static final AsciiString X_REQUEST_ID_HEADER = AsciiString.cached("x-request-id");
    private static final int ASCII_CASE_OFFSET = 'a' - 'A';
    private static final int MAX_COMMON_HEADER_LEN = 20;
    private static final AsciiString[] COMMON_LOWER_HEADERS = {
            HttpHeaderNames.TE, HttpHeaderNames.DATE, HttpHeaderNames.RANGE, HttpHeaderNames.ACCEPT,
            HttpHeaderNames.COOKIE, HttpHeaderNames.ORIGIN, HttpHeaderNames.PRAGMA, HttpHeaderNames.SERVER,
            HttpHeaderNames.REFERER, X_API_KEY_HEADER, HttpHeaderNames.USER_AGENT, GRPC_STATUS_HEADER,
            HttpHeaderNames.CONTENT_TYPE, GRPC_TIMEOUT_HEADER, GRPC_MESSAGE_HEADER, X_REQUEST_ID_HEADER,
            HttpHeaderNames.AUTHORIZATION, HttpHeaderNames.CACHE_CONTROL, GRPC_ENCODING_HEADER,
            HttpHeaderNames.IF_NONE_MATCH, HttpHeaderNames.CONTENT_LENGTH, HttpHeaderNames.ACCEPT_LANGUAGE,
            HttpHeaderNames.IF_MODIFIED_SINCE, GRPC_ACCEPT_ENCODING_HEADER
    };
    private static final AsciiString[][] COMMON_LOWER_BY_LEN = buildCommonHeadersByLength();
    private static final DefaultHeaders.ValueValidator<CharSequence> NO_VALUE_VALIDATION = value -> { };
    /**
     * 全局复用 {@code @Sharable} 入站 HTTP/2 <-> HTTP/1.1 帧转换编解码器：
     * <ul>
     *   <li>入站解码关闭二次头校验（前置 {@link Http2FrameCodec} 已完成 RFC 7540 严格校验）；</li>
     *   <li>响应编码直构 {@link DefaultHttp2Headers}{@code (false)}，彻底绕过
     *       {@code HttpConversionUtil.toLowercaseMap} 的无条件 {@code CharSequenceMap} 分配。</li>
     * </ul>
     */
    public static final Http2StreamFrameToHttpObjectCodec SHARED_SERVER_CODEC =
            new FastServerHttp2ObjectCodec();
    /**
     * HTTP/2 子流零分配 {@link RecvByteBufAllocator}：
     * {@code Http2StreamChannel} 从不直接执行 socket {@code read()}，所有网络字节均由父 TCP 连接读取后再分帧，
     * 共享无状态 {@link RecvByteBufAllocator.ExtendedHandle} 单例可彻底消除每条子流分配
     * {@code AdaptiveRecvByteBufAllocator$HandleImpl}。
     */
    public static final RecvByteBufAllocator STREAM_RECV_ALLOCATOR = new ZeroAllocStreamRecvByteBufAllocator();

    private final Consumer<ChannelPipeline> http1PipelineConfigurer;
    private final Consumer<Channel> http2StreamConfigurer;

    public GatewayAlpnHandler(
            Consumer<ChannelPipeline> http1PipelineConfigurer,
            Consumer<Channel> http2StreamConfigurer) {
        super(ApplicationProtocolNames.HTTP_1_1);
        this.http1PipelineConfigurer = Checks.isNotNull(
                http1PipelineConfigurer,
                () -> new IllegalArgumentException("http1PipelineConfigurer 不能为空"));
        this.http2StreamConfigurer = Checks.isNotNull(
                http2StreamConfigurer,
                () -> new IllegalArgumentException("http2StreamConfigurer 不能为空"));
    }

    @Override
    protected void configurePipeline(ChannelHandlerContext ctx, String protocol) {
        if (ApplicationProtocolNames.HTTP_2.equals(protocol)) {
            ChannelPipeline pipeline = ctx.pipeline();
            Http2FrameCodec frameCodec = buildServerFrameCodec();
            pipeline.addLast("h2FrameCodec", frameCodec);
            pipeline.addLast("h2Multiplex", new Http2MultiplexHandler(new ChannelInitializer<Channel>() {
                @Override
                protected void initChannel(Channel streamChannel) {
                    streamChannel.config().setRecvByteBufAllocator(STREAM_RECV_ALLOCATOR);
                    streamChannel.pipeline().addLast("h2ToHttp", SHARED_SERVER_CODEC);
                    http2StreamConfigurer.accept(streamChannel);
                }
            }));
            expandConnectionWindow(pipeline, frameCodec);
            return;
        }
        if (ApplicationProtocolNames.HTTP_1_1.equals(protocol)) {
            http1PipelineConfigurer.accept(ctx.pipeline());
            return;
        }
        throw new IllegalStateException("不支持的 ALPN 协议: " + protocol);
    }

    static Http2FrameCodec buildServerFrameCodec() {
        Http2Settings settings = Http2Settings.defaultSettings()
                .initialWindowSize(INITIAL_STREAM_WINDOW_BYTES)
                .maxFrameSize(MAX_FRAME_SIZE_BYTES)
                .maxConcurrentStreams(MAX_CONCURRENT_STREAMS);
        return Http2FrameCodecBuilder.forServer()
                .initialSettings(settings)
                .build();
    }

    private static void expandConnectionWindow(ChannelPipeline pipeline, Http2FrameCodec frameCodec) {
        Http2Stream connectionStream = frameCodec.connection().connectionStream();
        int currentWindow = frameCodec.connection().local().flowController().initialWindowSize(connectionStream);
        int delta = CONNECTION_WINDOW_BYTES - currentWindow;
        if (delta > 0) {
            pipeline.writeAndFlush(new DefaultHttp2WindowUpdateFrame(delta), pipeline.voidPromise());
        }
    }

    @Override
    protected void handshakeFailure(ChannelHandlerContext ctx, Throwable cause) {
        log.warn("入站 TLS 握手失败: remote={}, reason={}", ctx.channel().remoteAddress(), cause.getMessage());
        ctx.close();
    }

    /** 创建追踪全小写 AsciiString 头名状态的轻量 HttpHeaders，供入/出站 HTTP/2 解码零扫描透传。 */
    public static LowercaseTrackingHttpHeaders newLowercaseTrackingHeaders(int sizeHint) {
        return LowercaseTrackingHttpHeaders.create(sizeHint);
    }

    /** O(1) 判断给定头集合是否全部由已校验全小写 AsciiString 头名组成，命中时可跳过逐字符大写扫描。 */
    public static boolean isAllLowercaseAsciiHeaders(HttpHeaders headers) {
        return headers instanceof LowercaseTrackingHttpHeaders tracked && tracked.isAllLowercaseAscii();
    }

    /**
     * 将头名规范为 HTTP/2 全小写 {@link CharSequence}：
     * 已全小写零分配原样返回；常见 HTTP/2 与 gRPC 混合大小写头零分配命中常量表；其余单次 byte[] 转小写。
     */
    public static CharSequence toLowerCaseHeaderName(CharSequence name) {
        int len = name.length();
        int firstUpper = findFirstAsciiUpper(name, len);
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

    /**
     * 对高频 gRPC 固定头值（{@code content-type: application/grpc}、{@code te: trailers}、
     * {@code grpc-status: 0}）折叠为预编译 {@link AsciiString} 常量，降低 HPACK 编码与内存分配。
     */
    public static CharSequence normalizeCommonHeaderValue(CharSequence lowerName, CharSequence value) {
        if (value == null || value.isEmpty()) {
            return value;
        }
        if (value == CONTENT_TYPE_GRPC || value == TE_TRAILERS || value == GRPC_STATUS_OK) {
            return value;
        }
        int len = lowerName.length();
        if (len == HttpHeaderNames.CONTENT_TYPE.length()
                && value.length() == CONTENT_TYPE_GRPC.length()
                && HttpHeaderNames.CONTENT_TYPE.contentEquals(lowerName)
                && CONTENT_TYPE_GRPC.contentEquals(value)) {
            return CONTENT_TYPE_GRPC;
        }
        if (len == GRPC_STATUS_HEADER.length()
                && value.length() == GRPC_STATUS_OK.length()
                && GRPC_STATUS_HEADER.contentEquals(lowerName)
                && value.charAt(0) == '0') {
            return GRPC_STATUS_OK;
        }
        if (len == HttpHeaderNames.TE.length()
                && value.length() == TE_TRAILERS.length()
                && HttpHeaderNames.TE.contentEquals(lowerName)
                && TE_TRAILERS.contentEqualsIgnoreCase(value)) {
            return TE_TRAILERS;
        }
        return value;
    }

    private static int findFirstAsciiUpper(CharSequence name, int len) {
        if (name instanceof AsciiString ascii) {
            for (int i = 0; i < len; i++) {
                byte b = ascii.byteAt(i);
                if (b >= 'A' && b <= 'Z') {
                    return i;
                }
            }
            return -1;
        }
        for (int i = 0; i < len; i++) {
            char c = name.charAt(i);
            if (c >= 'A' && c <= 'Z') {
                return i;
            }
        }
        return -1;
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

    /**
     * 追踪全小写 {@link AsciiString} 头名的 {@link DefaultHttpHeaders}：
     * HTTP/2 帧解码阶段以可信模式零扫描写入；若后续过滤器/插件追加或改写任意头，自动退回安全逐字符检查。
     */
    public static final class LowercaseTrackingHttpHeaders extends DefaultHttpHeaders {
        private final LowercaseState state;

        private LowercaseTrackingHttpHeaders(LowercaseState state, int sizeHint) {
            super(state, NO_VALUE_VALIDATION, sizeHint);
            this.state = state;
        }

        static LowercaseTrackingHttpHeaders create(int sizeHint) {
            return new LowercaseTrackingHttpHeaders(new LowercaseState(), Math.max(4, sizeHint));
        }

        /** 在可信 HTTP/2 解码阶段写入已校验全小写头名；非 AsciiString 自动撤销快路径标记。 */
        public void addTrustedLowercase(CharSequence name, CharSequence value) {
            if (!(name instanceof AsciiString)) {
                state.allLowercaseAscii = false;
            }
            super.add(name, value);
        }

        /** 以受控全小写 AsciiString 常量覆写头（如 content-length / transfer-encoding），不破坏快路径标记。 */
        public void setTrustedLowercase(AsciiString name, CharSequence value) {
            boolean previous = state.trustedWrite;
            state.trustedWrite = true;
            try {
                super.set(name, value);
            } finally {
                state.trustedWrite = previous;
            }
        }

        /** 结束可信解码写入；此后任意外部 add/set 均会自动取消全小写快路径以保证 RFC 7540 合规。 */
        public void finishTrustedWrite() {
            state.trustedWrite = false;
        }

        public boolean isAllLowercaseAscii() {
            return state.allLowercaseAscii;
        }

        private static final class LowercaseState implements DefaultHeaders.NameValidator<CharSequence> {
            boolean trustedWrite = true;
            boolean allLowercaseAscii = true;

            @Override
            public void validateName(CharSequence name) {
                if (!trustedWrite && allLowercaseAscii) {
                    allLowercaseAscii = false;
                }
            }
        }
    }

    private static final class ZeroAllocStreamRecvByteBufAllocator implements RecvByteBufAllocator {
        private static final int DEFAULT_GUESS_BYTES = 1024;
        private static final ExtendedHandle SHARED_HANDLE = new ExtendedHandle() {
            @Override
            public ByteBuf allocate(ByteBufAllocator alloc) {
                return alloc.ioBuffer(DEFAULT_GUESS_BYTES);
            }

            @Override
            public int guess() {
                return DEFAULT_GUESS_BYTES;
            }

            @Override
            public void reset(ChannelConfig config) {
                // 无状态全局单例句柄，无需按流重置
            }

            @Override
            public void incMessagesRead(int numMessages) {
                // 子流由父 TCP 连接控制单次读取批量
            }

            @Override
            public void lastBytesRead(int bytes) {
                // 子流不做 socket read 窗口自适应
            }

            @Override
            public int lastBytesRead() {
                return 0;
            }

            @Override
            public void attemptedBytesRead(int bytes) {
                // 子流不做 socket read 窗口自适应
            }

            @Override
            public int attemptedBytesRead() {
                return 0;
            }

            @Override
            public boolean continueReading() {
                return true;
            }

            @Override
            public boolean continueReading(UncheckedBooleanSupplier maybeMoreDataSupplier) {
                return maybeMoreDataSupplier.get();
            }

            @Override
            public void readComplete() {
                // 无状态全局单例句柄
            }
        };

        @Override
        public Handle newHandle() {
            return SHARED_HANDLE;
        }
    }

    @ChannelHandler.Sharable
    private static final class FastServerHttp2ObjectCodec extends Http2StreamFrameToHttpObjectCodec {
        private static final AsciiString HTTP2_EXT_PREFIX = AsciiString.cached("x-http2-");
        private static final AsciiString PROXY_CONNECTION = AsciiString.cached("proxy-connection");
        private static final AsciiString HTTP2_SETTINGS = AsciiString.cached("http2-settings");
        private static final AsciiString PSEUDO_AUTHORITY = Http2Headers.PseudoHeaderName.AUTHORITY.value();
        private static final AsciiString PSEUDO_SCHEME = Http2Headers.PseudoHeaderName.SCHEME.value();

        FastServerHttp2ObjectCodec() {
            super(true, false);
        }

        @Override
        protected void decode(ChannelHandlerContext ctx, Http2StreamFrame frame, List<Object> out) throws Exception {
            if (frame instanceof Http2DataFrame dataFrame) {
                decodeDataFrameFast(dataFrame, out);
                return;
            }
            if (frame instanceof Http2HeadersFrame headersFrame) {
                Http2Headers h2Headers = headersFrame.headers();
                CharSequence methodSeq = h2Headers.method();
                CharSequence statusSeq = h2Headers.status();
                if (headersFrame.isEndStream() && methodSeq == null && statusSeq == null) {
                    decodeRequestTrailersFast(h2Headers, out);
                    return;
                }
                if (methodSeq != null && statusSeq == null && decodeRequestHeadersFast(headersFrame, h2Headers, methodSeq, out)) {
                    return;
                }
            }
            super.decode(ctx, frame, out);
        }

        private static void decodeDataFrameFast(Http2DataFrame dataFrame, List<Object> out) {
            ByteBuf content = dataFrame.content();
            if (dataFrame.isEndStream()) {
                out.add(content.isReadable()
                        ? new DefaultLastHttpContent(content.retain(), EmptyHttpHeaders.INSTANCE)
                        : LastHttpContent.EMPTY_LAST_CONTENT);
                return;
            }
            out.add(new DefaultHttpContent(content.retain()));
        }

        private static void decodeRequestTrailersFast(Http2Headers h2Headers, List<Object> out) {
            LowercaseTrackingHttpHeaders trailers = LowercaseTrackingHttpHeaders.create(h2Headers.size());
            for (Map.Entry<CharSequence, CharSequence> entry : h2Headers) {
                CharSequence name = entry.getKey();
                if (name == null || name.isEmpty() || name.charAt(0) == ':') {
                    continue;
                }
                trailers.addTrustedLowercase(name, normalizeCommonHeaderValue(name, entry.getValue()));
            }
            trailers.finishTrustedWrite();
            out.add(new DefaultLastHttpContent(Unpooled.EMPTY_BUFFER, trailers));
        }

        private static boolean decodeRequestHeadersFast(
                Http2HeadersFrame frame, Http2Headers h2Headers, CharSequence methodSeq, List<Object> out) {
            HttpMethod method = resolveHttpMethod(methodSeq);
            if (HttpMethod.CONNECT.equals(method)) {
                return false;
            }
            CharSequence pathSeq = h2Headers.path();
            if (pathSeq == null || pathSeq.isEmpty()) {
                return false;
            }
            LowercaseTrackingHttpHeaders httpHeaders = LowercaseTrackingHttpHeaders.create(h2Headers.size() + 2);
            CharSequence authority = null;
            CharSequence scheme = null;
            CharSequence firstCookie = null;
            StringBuilder mergedCookies = null;
            boolean hasHost = false;
            boolean hasContentLength = false;

            for (Map.Entry<CharSequence, CharSequence> entry : h2Headers) {
                CharSequence name = entry.getKey();
                if (name == null || name.isEmpty()) {
                    continue;
                }
                CharSequence value = entry.getValue();
                if (name.charAt(0) == ':') {
                    if (PSEUDO_AUTHORITY.contentEquals(name)) {
                        authority = value;
                    } else if (PSEUDO_SCHEME.contentEquals(name)) {
                        scheme = normalizeScheme(value);
                    }
                    continue;
                }
                if (HttpHeaderNames.COOKIE.contentEquals(name)) {
                    if (firstCookie == null) {
                        firstCookie = value;
                    } else {
                        if (mergedCookies == null) {
                            mergedCookies = new StringBuilder(firstCookie.length() + value.length() + 2);
                            mergedCookies.append(firstCookie);
                        }
                        mergedCookies.append("; ").append(value);
                    }
                    continue;
                }
                if (HttpHeaderNames.HOST.contentEquals(name)) {
                    hasHost = true;
                } else if (HttpHeaderNames.CONTENT_LENGTH.contentEquals(name)) {
                    hasContentLength = true;
                }
                httpHeaders.addTrustedLowercase(name, normalizeCommonHeaderValue(name, value));
            }
            if (authority != null) {
                if (hasHost) {
                    httpHeaders.setTrustedLowercase(HttpHeaderNames.HOST, authority);
                } else {
                    httpHeaders.addTrustedLowercase(HttpHeaderNames.HOST, authority);
                }
            }
            if (scheme != null) {
                httpHeaders.addTrustedLowercase(HTTP2_SCHEME_HEADER, scheme);
            }
            if (mergedCookies != null) {
                httpHeaders.addTrustedLowercase(HttpHeaderNames.COOKIE, mergedCookies.toString());
            } else if (firstCookie != null) {
                httpHeaders.addTrustedLowercase(HttpHeaderNames.COOKIE, firstCookie);
            }
            if (!frame.isEndStream() && !hasContentLength) {
                httpHeaders.addTrustedLowercase(HttpHeaderNames.TRANSFER_ENCODING, HttpHeaderValues.CHUNKED);
            }
            httpHeaders.finishTrustedWrite();

            String path = pathSeq.toString();
            if (frame.isEndStream()) {
                out.add(new DefaultFullHttpRequest(
                        HttpVersion.HTTP_1_1, method, path, Unpooled.EMPTY_BUFFER, httpHeaders, EmptyHttpHeaders.INSTANCE));
            } else {
                out.add(new DefaultHttpRequest(HttpVersion.HTTP_1_1, method, path, httpHeaders));
            }
            return true;
        }

        private static HttpMethod resolveHttpMethod(CharSequence method) {
            if (HttpMethod.POST.asciiName().contentEquals(method)) {
                return HttpMethod.POST;
            }
            if (HttpMethod.GET.asciiName().contentEquals(method)) {
                return HttpMethod.GET;
            }
            if (HttpMethod.PUT.asciiName().contentEquals(method)) {
                return HttpMethod.PUT;
            }
            if (HttpMethod.DELETE.asciiName().contentEquals(method)) {
                return HttpMethod.DELETE;
            }
            if (HttpMethod.HEAD.asciiName().contentEquals(method)) {
                return HttpMethod.HEAD;
            }
            if (HttpMethod.OPTIONS.asciiName().contentEquals(method)) {
                return HttpMethod.OPTIONS;
            }
            if (HttpMethod.PATCH.asciiName().contentEquals(method)) {
                return HttpMethod.PATCH;
            }
            if (HttpMethod.CONNECT.asciiName().contentEquals(method)) {
                return HttpMethod.CONNECT;
            }
            return HttpMethod.valueOf(method.toString());
        }

        private static CharSequence normalizeScheme(CharSequence scheme) {
            if (SCHEME_HTTPS.contentEquals(scheme)) {
                return SCHEME_HTTPS;
            }
            if (SCHEME_HTTP.contentEquals(scheme)) {
                return SCHEME_HTTP;
            }
            return scheme;
        }

        @Override
        protected void encode(ChannelHandlerContext ctx, HttpObject obj, List<Object> out) throws Exception {
            if (obj instanceof HttpResponse response) {
                int code = response.status().code();
                if (response.status().codeClass() == HttpStatusClass.INFORMATIONAL && code != 101) {
                    if (response instanceof FullHttpResponse) {
                        out.add(new DefaultHttp2HeadersFrame(toResponseHttp2Headers(response), false));
                        return;
                    }
                    throw new EncoderException(response.status() + " must be a FullHttpResponse");
                }
                if (response.headers().contains(HttpHeaderNames.CONNECTION)) {
                    super.encode(ctx, obj, out);
                    return;
                }
                Http2Headers h2Headers = toResponseHttp2Headers(response);
                boolean endStream = obj instanceof FullHttpMessage full
                        && !full.content().isReadable()
                        && full.trailingHeaders().isEmpty();
                out.add(new DefaultHttp2HeadersFrame(h2Headers, endStream));
            }
            if (obj instanceof LastHttpContent last) {
                encodeLastContentFast(last, out);
            } else if (obj instanceof HttpContent content) {
                out.add(new DefaultHttp2DataFrame(content.content().retain(), false));
            } else if (!(obj instanceof HttpResponse)) {
                super.encode(ctx, obj, out);
            }
        }

        private static void encodeLastContentFast(LastHttpContent last, List<Object> out) {
            HttpHeaders trailing = last.trailingHeaders();
            boolean trailersEmpty = trailing.isEmpty();
            boolean needFiller = !(last instanceof FullHttpMessage) && trailersEmpty;
            if (last.content().isReadable() || needFiller) {
                out.add(new DefaultHttp2DataFrame(last.content().retain(), trailersEmpty));
            }
            if (!trailersEmpty) {
                Http2Headers h2Trailers = trailing.contains(HttpHeaderNames.CONNECTION)
                        ? HttpConversionUtil.toHttp2Headers(trailing, false)
                        : toTrailerHttp2Headers(trailing);
                out.add(new DefaultHttp2HeadersFrame(h2Trailers, true));
            }
        }

        private static Http2Headers toResponseHttp2Headers(HttpResponse response) {
            HttpHeaders in = response.headers();
            DefaultHttp2Headers out = new DefaultHttp2Headers(false, Math.max(4, in.size() + 1));
            out.status(response.status().codeAsText());
            copyToHttp2Headers(in, out);
            return out;
        }

        private static Http2Headers toTrailerHttp2Headers(HttpHeaders trailing) {
            DefaultHttp2Headers out = new DefaultHttp2Headers(false, Math.max(4, trailing.size()));
            copyToHttp2Headers(trailing, out);
            return out;
        }

        private static void copyToHttp2Headers(HttpHeaders in, DefaultHttp2Headers out) {
            boolean trustedLowercase = isAllLowercaseAsciiHeaders(in);
            Iterator<Map.Entry<CharSequence, CharSequence>> it = in.iteratorCharSequence();
            while (it.hasNext()) {
                Map.Entry<CharSequence, CharSequence> entry = it.next();
                CharSequence name = entry.getKey();
                if (name == null || name.isEmpty() || name.charAt(0) == ':' || isForbiddenResponseHeader(name)) {
                    continue;
                }
                CharSequence value = entry.getValue();
                if (HttpHeaderNames.TE.contentEqualsIgnoreCase(name)
                        && !TE_TRAILERS.contentEqualsIgnoreCase(value)) {
                    continue;
                }
                CharSequence lowerName = trustedLowercase ? name : toLowerCaseHeaderName(name);
                out.add(lowerName, normalizeCommonHeaderValue(lowerName, value));
            }
        }

        private static boolean isForbiddenResponseHeader(CharSequence name) {
            return HttpHeaderNames.KEEP_ALIVE.contentEqualsIgnoreCase(name)
                    || HttpHeaderNames.TRANSFER_ENCODING.contentEqualsIgnoreCase(name)
                    || HttpHeaderNames.UPGRADE.contentEqualsIgnoreCase(name)
                    || PROXY_CONNECTION.contentEqualsIgnoreCase(name)
                    || HTTP2_SETTINGS.contentEqualsIgnoreCase(name)
                    || (name.length() >= HTTP2_EXT_PREFIX.length()
                            && AsciiString.regionMatches(name, true, 0, HTTP2_EXT_PREFIX, 0,
                                    HTTP2_EXT_PREFIX.length()));
        }
    }
}
