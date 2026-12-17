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
import io.netty.handler.codec.EncoderException;
import io.netty.handler.codec.http.FullHttpMessage;
import io.netty.handler.codec.http.FullHttpResponse;
import io.netty.handler.codec.http.HttpContent;
import io.netty.handler.codec.http.HttpHeaderNames;
import io.netty.handler.codec.http.HttpHeaders;
import io.netty.handler.codec.http.HttpObject;
import io.netty.handler.codec.http.HttpResponse;
import io.netty.handler.codec.http.HttpStatusClass;
import io.netty.handler.codec.http.LastHttpContent;
import io.netty.handler.codec.http2.DefaultHttp2DataFrame;
import io.netty.handler.codec.http2.DefaultHttp2Headers;
import io.netty.handler.codec.http2.DefaultHttp2HeadersFrame;
import io.netty.handler.codec.http2.DefaultHttp2WindowUpdateFrame;
import io.netty.handler.codec.http2.Http2FrameCodec;
import io.netty.handler.codec.http2.Http2FrameCodecBuilder;
import io.netty.handler.codec.http2.Http2Headers;
import io.netty.handler.codec.http2.Http2MultiplexHandler;
import io.netty.handler.codec.http2.Http2Settings;
import io.netty.handler.codec.http2.Http2Stream;
import io.netty.handler.codec.http2.Http2StreamFrameToHttpObjectCodec;
import io.netty.handler.codec.http2.HttpConversionUtil;
import io.netty.handler.ssl.ApplicationProtocolNames;
import io.netty.handler.ssl.ApplicationProtocolNegotiationHandler;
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
        private static final int ASCII_CASE_OFFSET = 'a' - 'A';
        private static final AsciiString HTTP2_EXT_PREFIX = AsciiString.cached("x-http2-");
        private static final AsciiString PROXY_CONNECTION = AsciiString.cached("proxy-connection");
        private static final AsciiString HTTP2_SETTINGS = AsciiString.cached("http2-settings");
        private static final AsciiString TE_TRAILERS = AsciiString.cached("trailers");

        FastServerHttp2ObjectCodec() {
            super(true, false);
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
                out.add(toLowerHeaderName(name), value);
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

        private static CharSequence toLowerHeaderName(CharSequence name) {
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
    }
}
