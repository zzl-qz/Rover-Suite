package com.rover.gateway.core.perf;

import com.rover.gateway.core.server.IoTransport;
import io.netty.bootstrap.ServerBootstrap;
import io.netty.buffer.ByteBuf;
import io.netty.buffer.Unpooled;
import io.netty.channel.Channel;
import io.netty.channel.ChannelHandler;
import io.netty.channel.ChannelHandlerContext;
import io.netty.channel.ChannelInitializer;
import io.netty.channel.ChannelOption;
import io.netty.channel.EventLoopGroup;
import io.netty.channel.SimpleChannelInboundHandler;
import io.netty.channel.socket.SocketChannel;
import io.netty.handler.codec.http.DefaultFullHttpResponse;
import io.netty.handler.codec.http.FullHttpResponse;
import io.netty.handler.codec.http.HttpHeaderNames;
import io.netty.handler.codec.http.HttpObject;
import io.netty.handler.codec.http.HttpRequest;
import io.netty.handler.codec.http.HttpResponseStatus;
import io.netty.handler.codec.http.HttpServerCodec;
import io.netty.handler.codec.http.HttpServerKeepAliveHandler;
import io.netty.handler.codec.http.HttpVersion;
import io.netty.handler.codec.http.LastHttpContent;
import io.netty.util.AsciiString;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import java.util.concurrent.atomic.LongAdder;

/**
 * 轻量高速 Netty HTTP/1.1 Keep-Alive 本地回环上游桩：
 * 预分配响应体与头常量，避免上游成为网关数据面压测瓶颈；支持探针路径回显校验插件改写结果。
 */
final class FastNettyUpstreamServer implements AutoCloseable {

    static final String UPSTREAM_SECRET_HEADER = "X-Upstream-Secret";
    static final String UPSTREAM_SECRET_VALUE = "drop-me";
    static final String PROBE_QUERY = "probe=1";

    private static final AsciiString CONTENT_TYPE_JSON = AsciiString.cached("application/json; charset=UTF-8");
    private static final AsciiString HEADER_UPSTREAM_SECRET = AsciiString.cached(UPSTREAM_SECRET_HEADER);
    private static final AsciiString VALUE_UPSTREAM_SECRET = AsciiString.cached(UPSTREAM_SECRET_VALUE);
    private static final ByteBuf STATIC_BODY = Unpooled.unreleasableBuffer(
            Unpooled.directBuffer().writeBytes("{\"ok\":true}".getBytes(StandardCharsets.UTF_8))).asReadOnly();
    private static final int STATIC_BODY_LENGTH = STATIC_BODY.readableBytes();

    private final EventLoopGroup bossGroup;
    private final EventLoopGroup workerGroup;
    private final Channel serverChannel;
    private final int port;
    private final LongAdder hits;
    private final AtomicReference<CapturedRequest> lastProbeRequest;

    private FastNettyUpstreamServer(
            EventLoopGroup bossGroup,
            EventLoopGroup workerGroup,
            Channel serverChannel,
            int port,
            LongAdder hits,
            AtomicReference<CapturedRequest> lastProbeRequest) {
        this.bossGroup = bossGroup;
        this.workerGroup = workerGroup;
        this.serverChannel = serverChannel;
        this.port = port;
        this.hits = hits;
        this.lastProbeRequest = lastProbeRequest;
    }

    static FastNettyUpstreamServer start() throws InterruptedException {
        IoTransport transport = IoTransport.resolve("auto");
        EventLoopGroup boss = transport.newGroup(1);
        int workers = Math.max(2, Math.min(4, Runtime.getRuntime().availableProcessors()));
        EventLoopGroup worker = transport.newGroup(workers);
        LongAdder hitCounter = new LongAdder();
        AtomicReference<CapturedRequest> probeRef = new AtomicReference<>();
        FastUpstreamHandler sharedHandler = new FastUpstreamHandler(hitCounter, probeRef);

        ServerBootstrap bootstrap = new ServerBootstrap()
                .group(boss, worker)
                .channel(transport.serverChannelClass())
                .childOption(ChannelOption.TCP_NODELAY, true)
                .childHandler(new ChannelInitializer<SocketChannel>() {
                    @Override
                    protected void initChannel(SocketChannel ch) {
                        ch.pipeline()
                                .addLast(new HttpServerCodec())
                                .addLast(new HttpServerKeepAliveHandler())
                                .addLast(sharedHandler);
                    }
                });

        Channel channel;
        try {
            channel = bootstrap.bind("127.0.0.1", 0).sync().channel();
        } catch (Throwable err) {
            worker.shutdownGracefully(0, 2, TimeUnit.SECONDS).syncUninterruptibly();
            boss.shutdownGracefully(0, 2, TimeUnit.SECONDS).syncUninterruptibly();
            throw err;
        }
        int boundPort = ((InetSocketAddress) channel.localAddress()).getPort();
        return new FastNettyUpstreamServer(boss, worker, channel, boundPort, hitCounter, probeRef);
    }

    int port() {
        return port;
    }

    long hitCount() {
        return hits.sum();
    }

    CapturedRequest lastProbeRequest() {
        return lastProbeRequest.get();
    }

    @Override
    public void close() {
        serverChannel.close().syncUninterruptibly();
        var workerFuture = workerGroup.shutdownGracefully(0, 2, TimeUnit.SECONDS);
        var bossFuture = bossGroup.shutdownGracefully(0, 2, TimeUnit.SECONDS);
        workerFuture.syncUninterruptibly();
        bossFuture.syncUninterruptibly();
    }

    record CapturedRequest(String uri, Map<String, String> headers) {
        String header(String name) {
            return headers.get(name);
        }
    }

    @ChannelHandler.Sharable
    private static final class FastUpstreamHandler extends SimpleChannelInboundHandler<HttpObject> {

        private final LongAdder hits;
        private final AtomicReference<CapturedRequest> lastProbe;

        private FastUpstreamHandler(LongAdder hits, AtomicReference<CapturedRequest> lastProbe) {
            this.hits = hits;
            this.lastProbe = lastProbe;
        }

        @Override
        protected void channelRead0(ChannelHandlerContext ctx, HttpObject msg) {
            if (msg instanceof HttpRequest req) {
                String uri = req.uri();
                if (uri != null && uri.contains(PROBE_QUERY)) {
                    Map<String, String> capturedHeaders = new LinkedHashMap<>();
                    req.headers().forEach(entry -> capturedHeaders.put(entry.getKey(), entry.getValue()));
                    lastProbe.set(new CapturedRequest(uri, capturedHeaders));
                }
            }
            if (msg instanceof LastHttpContent) {
                hits.increment();
                FullHttpResponse response = new DefaultFullHttpResponse(
                        HttpVersion.HTTP_1_1,
                        HttpResponseStatus.OK,
                        STATIC_BODY.retainedDuplicate());
                response.headers()
                        .set(HttpHeaderNames.CONTENT_TYPE, CONTENT_TYPE_JSON)
                        .set(HEADER_UPSTREAM_SECRET, VALUE_UPSTREAM_SECRET)
                        .setInt(HttpHeaderNames.CONTENT_LENGTH, STATIC_BODY_LENGTH);
                ctx.writeAndFlush(response);
            }
        }
    }
}
