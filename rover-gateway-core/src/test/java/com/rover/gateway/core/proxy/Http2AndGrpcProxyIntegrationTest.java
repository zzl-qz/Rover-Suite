package com.rover.gateway.core.proxy;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.rover.common.constants.HttpConstants;
import com.rover.gateway.core.config.GatewayOptions;
import com.rover.gateway.core.discovery.DiscoveryType;
import com.rover.gateway.core.route.RouteConfig;
import com.rover.gateway.core.route.RouteValidator;
import com.rover.gateway.core.server.GatewayHttpServer;
import com.rover.gateway.core.tls.TestPemCerts;
import com.rover.gateway.core.tls.TlsContextFactory;
import com.rover.gateway.core.tls.TlsSettings;
import com.rover.gateway.core.trace.W3cTraceContext;
import io.netty.bootstrap.Bootstrap;
import io.netty.bootstrap.ServerBootstrap;
import io.netty.buffer.ByteBuf;
import io.netty.buffer.Unpooled;
import io.netty.channel.Channel;
import io.netty.channel.ChannelHandlerContext;
import io.netty.channel.ChannelInboundHandlerAdapter;
import io.netty.channel.ChannelInitializer;
import io.netty.channel.EventLoopGroup;
import io.netty.channel.nio.NioEventLoopGroup;
import io.netty.channel.socket.SocketChannel;
import io.netty.channel.socket.nio.NioServerSocketChannel;
import io.netty.channel.socket.nio.NioSocketChannel;
import io.netty.handler.codec.http2.DefaultHttp2DataFrame;
import io.netty.handler.codec.http2.DefaultHttp2GoAwayFrame;
import io.netty.handler.codec.http2.DefaultHttp2Headers;
import io.netty.handler.codec.http2.DefaultHttp2HeadersFrame;
import io.netty.handler.codec.http2.DefaultHttp2ResetFrame;
import io.netty.handler.codec.http2.Http2DataFrame;
import io.netty.handler.codec.http2.Http2Error;
import io.netty.handler.codec.http2.Http2FrameCodecBuilder;
import io.netty.handler.codec.http2.Http2Headers;
import io.netty.handler.codec.http2.Http2HeadersFrame;
import io.netty.handler.codec.http2.Http2MultiplexHandler;
import io.netty.handler.codec.http2.Http2StreamChannel;
import io.netty.handler.codec.http2.Http2StreamChannelBootstrap;
import io.netty.handler.ssl.SslContext;
import io.netty.util.ReferenceCountUtil;
import java.io.ByteArrayOutputStream;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * 端到端 HTTP/2（h2/h2c）与 gRPC（grpc/grpcs）代理集成测试：
 * 覆盖多路复用、TLS ALPN h2、Trailing Headers、Trailers-Only 错误帧、双向流、插件链联动、GOAWAY 重连及 HTTP/1.1 共存。
 */
class Http2AndGrpcProxyIntegrationTest {

    @TempDir
    Path tempDir;

    @Test
    void endToEndCleartextH2cMultiplexingAndHttp1Coexistence() throws Exception {
        AtomicInteger upstreamConnections = new AtomicInteger();
        H2TestServer upstream = startH2Server(null, upstreamConnections, (ctx, headers, body) -> {
            byte[] resp = ("h2c-echo:" + headers.path() + ":" + new String(body, StandardCharsets.UTF_8))
                    .getBytes(StandardCharsets.UTF_8);
            Http2Headers respHeaders = new DefaultHttp2Headers()
                    .status("200")
                    .set("content-type", "text/plain")
                    .set("x-upstream-proto", "h2c");
            ctx.write(new DefaultHttp2HeadersFrame(respHeaders, false));
            ctx.writeAndFlush(new DefaultHttp2DataFrame(Unpooled.wrappedBuffer(resp), true));
        });

        int gwPort = freePort();
        RouteConfig route = route("h2c-route", "/h2", "h2c://127.0.0.1:" + upstream.port());
        GatewayHttpServer gateway = buildGateway(gwPort, List.of(route), TlsSettings.disabled());
        H2TestClient client = null;
        try {
            gateway.start();
            client = connectH2Client("127.0.0.1", gwPort, null);

            // 1. 单条 h2c TCP 连接并发复用 20 条 HTTP/2 流
            List<CompletableFuture<H2Reply>> futures = new ArrayList<>();
            for (int i = 0; i < 20; i++) {
                Http2Headers hdrs = new DefaultHttp2Headers()
                        .method("POST")
                        .scheme("http")
                        .authority("127.0.0.1:" + gwPort)
                        .path("/h2/item/" + i);
                futures.add(client.sendUnary(hdrs, ("payload-" + i).getBytes(StandardCharsets.UTF_8)));
            }
            for (int i = 0; i < 20; i++) {
                H2Reply reply = futures.get(i).get(5, TimeUnit.SECONDS);
                assertEquals("200", reply.status());
                assertEquals("h2c", reply.headers().get("x-upstream-proto"));
                assertEquals("h2c-echo:/h2/item/" + i + ":payload-" + i,
                        new String(reply.body(), StandardCharsets.UTF_8));
            }
            assertEquals(1, upstreamConnections.get(), "20 条并发流应复用同一条出站 HTTP/2 父连接");

            // 2. 同一个明文端口同时接受 HTTP/1.1 请求转发到 h2c 上游（跨协议互操作）
            HttpClient http1 = HttpClient.newBuilder()
                    .version(HttpClient.Version.HTTP_1_1)
                    .connectTimeout(Duration.ofSeconds(3))
                    .build();
            HttpResponse<String> r1 = http1.send(
                    HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + gwPort + "/h2/from-h1"))
                            .POST(HttpRequest.BodyPublishers.ofString("hello-h1"))
                            .build(),
                    HttpResponse.BodyHandlers.ofString());
            assertEquals(200, r1.statusCode());
            assertEquals("h2c-echo:/h2/from-h1:hello-h1", r1.body());
        } finally {
            if (client != null) {
                client.close();
            }
            gateway.shutdown();
            upstream.close();
        }
    }

    @Test
    void endToEndTlsGrpcsWithPluginsW3cTraceAndTrailers() throws Exception {
        TestPemCerts.Material gwCert = TestPemCerts.generate(
                tempDir, "gw-grpcs", "127.0.0.1", "ip:127.0.0.1,dns:localhost");
        TestPemCerts.Material upCert = TestPemCerts.generate(
                tempDir, "up-grpcs", "127.0.0.1", "ip:127.0.0.1,dns:localhost");

        SslContext upSsl = TlsContextFactory.buildServerContext(
                upCert.certPem().toString(), upCert.keyPem().toString(), null, true, TlsSettings.DEFAULT_PROTOCOLS);

        Map<String, String> seenAtUpstream = new LinkedHashMap<>();
        H2TestServer upstream = startH2Server(upSsl, new AtomicInteger(), (ctx, headers, body) -> {
            headers.forEach(e -> seenAtUpstream.put(e.getKey().toString(), e.getValue().toString()));
            byte[] decoded = unwrapGrpcFrame(body);
            byte[] replyFrame = wrapGrpcFrame(("grpc-ok:" + new String(decoded, StandardCharsets.UTF_8))
                    .getBytes(StandardCharsets.UTF_8));

            Http2Headers initHeaders = new DefaultHttp2Headers()
                    .status("200")
                    .set("content-type", HttpConstants.MEDIA_TYPE_GRPC);
            Http2Headers trailers = new DefaultHttp2Headers()
                    .set(HttpConstants.GRPC_STATUS_HEADER, "0")
                    .set(HttpConstants.GRPC_MESSAGE_HEADER, "ok")
                    .set("x-grpc-trailer", "verified-v1");
            ctx.write(new DefaultHttp2HeadersFrame(initHeaders, false));
            ctx.write(new DefaultHttp2DataFrame(Unpooled.wrappedBuffer(replyFrame), false));
            ctx.writeAndFlush(new DefaultHttp2HeadersFrame(trailers, true));
        });

        int gwPort = freePort();
        RouteConfig grpcRoute = route("grpcs-route", "/demo.EchoService", "grpcs://127.0.0.1:" + upstream.port());
        grpcRoute.setPlugins(Map.of(
                "key-auth", Map.of(
                        "header", "x-api-key",
                        "consumerHeader", "x-consumer",
                        "keys", Map.of("grpc-secret", "alice")),
                "header-rewrite", Map.of("set", Map.of("x-gw-stage", "grpcs-e2e")),
                "response-rewrite", Map.of("set", Map.of("x-resp-tag", "rover-h2"))));

        TlsSettings gwTls = TlsSettings.builder()
                .enabled(true)
                .certPath(gwCert.certPem())
                .keyPath(gwCert.keyPem())
                .http2Enabled(true)
                .outboundTrustCertPath(upCert.certPem())
                .build();
        GatewayHttpServer gateway = buildGateway(gwPort, List.of(grpcRoute), gwTls);
        SslContext clientSsl = TlsContextFactory.buildHttp2ClientContext(
                TlsSettings.builder().outboundTrustCertPath(gwCert.certPem()).build());
        H2TestClient client = null;
        try {
            gateway.start();
            client = connectH2Client("127.0.0.1", gwPort, clientSsl);

            // 1. 合法 gRPC 请求携带 key-auth + W3C traceparent -> 完整透传载荷、响应头与 Trailing Headers
            String inboundTraceId = "4bf92f3577b34da6a3ce929d0e0e4736";
            String inboundParentSpan = "00f067aa0ba902b7";
            Http2Headers reqHeaders = new DefaultHttp2Headers()
                    .method("POST")
                    .scheme("https")
                    .authority("127.0.0.1:" + gwPort)
                    .path("/demo.EchoService/SayHello")
                    .set("content-type", HttpConstants.MEDIA_TYPE_GRPC)
                    .set("te", "trailers")
                    .set("x-api-key", "grpc-secret")
                    .set(W3cTraceContext.TRACEPARENT_HEADER, "00-" + inboundTraceId + "-" + inboundParentSpan + "-01");

            H2Reply reply = client.sendUnary(reqHeaders, wrapGrpcFrame("world".getBytes(StandardCharsets.UTF_8)))
                    .get(5, TimeUnit.SECONDS);

            assertEquals("200", reply.status());
            assertEquals(HttpConstants.MEDIA_TYPE_GRPC, reply.headers().get("content-type"));
            assertEquals("rover-h2", reply.headers().get("x-resp-tag"));
            assertEquals("grpc-ok:world", new String(unwrapGrpcFrame(reply.body()), StandardCharsets.UTF_8));
            assertEquals("0", reply.trailers().get(HttpConstants.GRPC_STATUS_HEADER));
            assertEquals("ok", reply.trailers().get(HttpConstants.GRPC_MESSAGE_HEADER));
            assertEquals("verified-v1", reply.trailers().get("x-grpc-trailer"));

            // 验证上游收到的 gRPC 协议头、插件注入头与 W3C traceparent
            assertEquals("trailers", seenAtUpstream.get("te"));
            assertEquals("alice", seenAtUpstream.get("x-consumer"));
            assertEquals("grpcs-e2e", seenAtUpstream.get("x-gw-stage"));
            String outTp = seenAtUpstream.get(W3cTraceContext.TRACEPARENT_HEADER);
            assertNotNull(outTp);
            String[] tpParts = outTp.split("-");
            assertEquals(inboundTraceId, tpParts[1]);
            assertNotEquals(inboundParentSpan, tpParts[2]);
            assertEquals("01", tpParts[3]);

            // 2. 缺少 key-auth 凭证时被插件直接拦截为 401
            Http2Headers unauth = new DefaultHttp2Headers()
                    .method("POST")
                    .scheme("https")
                    .authority("127.0.0.1:" + gwPort)
                    .path("/demo.EchoService/SayHello")
                    .set("content-type", HttpConstants.MEDIA_TYPE_GRPC)
                    .set("te", "trailers");
            H2Reply rejected = client.sendUnary(unauth, wrapGrpcFrame("nope".getBytes(StandardCharsets.UTF_8)))
                    .get(5, TimeUnit.SECONDS);
            assertEquals("401", rejected.status());
        } finally {
            if (client != null) {
                client.close();
            }
            gateway.shutdown();
            upstream.close();
        }
    }

    @Test
    void grpcTrailersOnlyErrorAndUpstreamDownReturnStandardGrpcStatus() throws Exception {
        H2TestServer upstream = startH2Server(null, new AtomicInteger(), (ctx, headers, body) -> {
            // Trailers-Only gRPC 立即错误帧（单帧 HEADERS + END_STREAM）
            Http2Headers trailersOnly = new DefaultHttp2Headers()
                    .status("200")
                    .set("content-type", HttpConstants.MEDIA_TYPE_GRPC)
                    .set(HttpConstants.GRPC_STATUS_HEADER, "7")
                    .set(HttpConstants.GRPC_MESSAGE_HEADER, "permission%20denied");
            ctx.writeAndFlush(new DefaultHttp2HeadersFrame(trailersOnly, true));
        });

        int deadPort = freePort();
        int gwPort = freePort();
        RouteConfig okRoute = route("grpc-err", "/demo.Auth", "grpc://127.0.0.1:" + upstream.port());
        RouteConfig deadRoute = route("grpc-dead", "/demo.Dead", "grpc://127.0.0.1:" + deadPort);
        GatewayHttpServer gateway = buildGateway(gwPort, List.of(okRoute, deadRoute), TlsSettings.disabled());
        H2TestClient client = null;
        try {
            gateway.start();
            client = connectH2Client("127.0.0.1", gwPort, null);

            Http2Headers h1 = new DefaultHttp2Headers()
                    .method("POST")
                    .scheme("http")
                    .authority("127.0.0.1:" + gwPort)
                    .path("/demo.Auth/Check")
                    .set("content-type", HttpConstants.MEDIA_TYPE_GRPC)
                    .set("te", "trailers");
            H2Reply r1 = client.sendUnary(h1, wrapGrpcFrame("x".getBytes(StandardCharsets.UTF_8)))
                    .get(5, TimeUnit.SECONDS);
            assertEquals("200", r1.status());
            assertEquals("7", r1.effectiveGrpcStatus());
            assertEquals("permission%20denied", r1.effectiveHeader(HttpConstants.GRPC_MESSAGE_HEADER));

            Http2Headers h2 = new DefaultHttp2Headers()
                    .method("POST")
                    .scheme("http")
                    .authority("127.0.0.1:" + gwPort)
                    .path("/demo.Dead/Ping")
                    .set("content-type", HttpConstants.MEDIA_TYPE_GRPC)
                    .set("te", "trailers");
            H2Reply r2 = client.sendUnary(h2, wrapGrpcFrame("x".getBytes(StandardCharsets.UTF_8)))
                    .get(5, TimeUnit.SECONDS);
            assertEquals("200", r2.status());
            assertEquals("14", r2.effectiveGrpcStatus(), "上游不可达时 gRPC 应返回 UNAVAILABLE(14)");
        } finally {
            if (client != null) {
                client.close();
            }
            gateway.shutdown();
            upstream.close();
        }
    }

    @Test
    void grpcBidirectionalStreamingFlowsIncrementallyWithoutDeadlock() throws Exception {
        H2TestServer upstream = startStreamingBidiGrpcServer();
        int gwPort = freePort();
        RouteConfig bidiRoute = route("grpc-bidi", "/demo.Chat", "grpc://127.0.0.1:" + upstream.port());
        GatewayHttpServer gateway = buildGateway(gwPort, List.of(bidiRoute), TlsSettings.disabled());
        H2TestClient client = null;
        try {
            gateway.start();
            client = connectH2Client("127.0.0.1", gwPort, null);

            BlockingQueue<byte[]> incomingFrames = new LinkedBlockingQueue<>();
            CompletableFuture<Map<String, String>> trailersFuture = new CompletableFuture<>();
            Http2StreamChannel stream = client.openBidiStream(
                    new DefaultHttp2Headers()
                            .method("POST")
                            .scheme("http")
                            .authority("127.0.0.1:" + gwPort)
                            .path("/demo.Chat/Talk")
                            .set("content-type", HttpConstants.MEDIA_TYPE_GRPC)
                            .set("te", "trailers"),
                    incomingFrames,
                    trailersFuture);

            // 逐帧发送并等待服务端实时回帧后再发下一帧：若网关整包缓冲必然死锁超时
            for (int i = 1; i <= 3; i++) {
                byte[] frame = wrapGrpcFrame(("msg-" + i).getBytes(StandardCharsets.UTF_8));
                stream.writeAndFlush(new DefaultHttp2DataFrame(Unpooled.wrappedBuffer(frame), i == 3)).sync();
                byte[] echoed = incomingFrames.poll(5, TimeUnit.SECONDS);
                assertNotNull(echoed, "双向流第 " + i + " 帧未实时收到回包");
                assertEquals("bidi-ack:msg-" + i, new String(unwrapGrpcFrame(echoed), StandardCharsets.UTF_8));
            }
            Map<String, String> trailers = trailersFuture.get(5, TimeUnit.SECONDS);
            assertEquals("0", trailers.get(HttpConstants.GRPC_STATUS_HEADER));
            assertEquals("3", trailers.get("x-bidi-count"));
        } finally {
            if (client != null) {
                client.close();
            }
            gateway.shutdown();
            upstream.close();
        }
    }

    @Test
    void autoDetectsGrpcOnPlainHttpSchemeAndReconnectsAfterGoAway() throws Exception {
        AtomicInteger upstreamConnections = new AtomicInteger();
        AtomicInteger callSeq = new AtomicInteger();
        H2TestServer upstream = startH2Server(null, upstreamConnections, (ctx, headers, body) -> {
            int n = callSeq.incrementAndGet();
            Http2Headers init = new DefaultHttp2Headers()
                    .status("200")
                    .set("content-type", HttpConstants.MEDIA_TYPE_GRPC);
            Http2Headers trailers = new DefaultHttp2Headers()
                    .set(HttpConstants.GRPC_STATUS_HEADER, "0")
                    .set("x-call-seq", Integer.toString(n));
            ctx.write(new DefaultHttp2HeadersFrame(init, false));
            ctx.write(new DefaultHttp2DataFrame(
                    Unpooled.wrappedBuffer(wrapGrpcFrame(("seq-" + n).getBytes(StandardCharsets.UTF_8))), false));
            ctx.writeAndFlush(new DefaultHttp2HeadersFrame(trailers, true));
            if (n == 1) {
                // 首次响应完成后由上游主动发送 GOAWAY，验证网关自动摘除旧连接并平滑建新连接
                ctx.channel().parent().writeAndFlush(new DefaultHttp2GoAwayFrame(Http2Error.NO_ERROR));
            }
        });

        int gwPort = freePort();
        // 故意写普通 http:// scheme：遇到 application/grpc 请求应自动走 h2c 多路复用出站
        RouteConfig autoRoute = route("grpc-auto", "/demo.Auto", "http://127.0.0.1:" + upstream.port());
        GatewayHttpServer gateway = buildGateway(gwPort, List.of(autoRoute), TlsSettings.disabled());
        H2TestClient client = null;
        try {
            gateway.start();
            client = connectH2Client("127.0.0.1", gwPort, null);

            Http2Headers req = new DefaultHttp2Headers()
                    .method("POST")
                    .scheme("http")
                    .authority("127.0.0.1:" + gwPort)
                    .path("/demo.Auto/Call")
                    .set("content-type", HttpConstants.MEDIA_TYPE_GRPC)
                    .set("te", "trailers");
            H2Reply r1 = client.sendUnary(req, wrapGrpcFrame("first".getBytes(StandardCharsets.UTF_8)))
                    .get(5, TimeUnit.SECONDS);
            assertEquals("0", r1.trailers().get(HttpConstants.GRPC_STATUS_HEADER));
            assertEquals("seq-1", new String(unwrapGrpcFrame(r1.body()), StandardCharsets.UTF_8));

            // 等待 GOAWAY 到达网关父连接并触发摘除
            Thread.sleep(150L);

            H2Reply r2 = client.sendUnary(req, wrapGrpcFrame("second".getBytes(StandardCharsets.UTF_8)))
                    .get(5, TimeUnit.SECONDS);
            assertEquals("0", r2.trailers().get(HttpConstants.GRPC_STATUS_HEADER));
            assertEquals("seq-2", new String(unwrapGrpcFrame(r2.body()), StandardCharsets.UTF_8));
            assertTrue(upstreamConnections.get() >= 2, "收到 GOAWAY 后应建立新的出站 HTTP/2 父连接");
        } finally {
            if (client != null) {
                client.close();
            }
            gateway.shutdown();
            upstream.close();
        }
    }

    @Test
    void emptyGetUsesSingleHeadersEndStreamFrameAndLargePayloadTransfersCleanly() throws Exception {
        AtomicInteger upstreamConnections = new AtomicInteger();
        AtomicInteger emptyGetHeadersEndStream = new AtomicInteger();
        AtomicInteger emptyGetDataFrames = new AtomicInteger();
        EventLoopGroup boss = new NioEventLoopGroup(1);
        EventLoopGroup worker = new NioEventLoopGroup(2);
        Channel serverChannel = new ServerBootstrap()
                .group(boss, worker)
                .channel(NioServerSocketChannel.class)
                .childHandler(new ChannelInitializer<SocketChannel>() {
                    @Override
                    protected void initChannel(SocketChannel socket) {
                        upstreamConnections.incrementAndGet();
                        socket.pipeline()
                                .addLast(Http2FrameCodecBuilder.forServer().build())
                                .addLast(new Http2MultiplexHandler(new ChannelInitializer<Channel>() {
                                    @Override
                                    protected void initChannel(Channel stream) {
                                        stream.pipeline().addLast(new ChannelInboundHandlerAdapter() {
                                            private Http2Headers reqHeaders;
                                            private final ByteArrayOutputStream body = new ByteArrayOutputStream();

                                            @Override
                                            public void channelRead(ChannelHandlerContext ctx, Object msg) {
                                                try {
                                                    if (msg instanceof Http2HeadersFrame hf) {
                                                        reqHeaders = hf.headers();
                                                        if ("GET".contentEquals(reqHeaders.method())
                                                                && hf.isEndStream()) {
                                                            emptyGetHeadersEndStream.incrementAndGet();
                                                        }
                                                        if (hf.isEndStream()) {
                                                            reply(ctx, reqHeaders, body.toByteArray());
                                                        }
                                                    } else if (msg instanceof Http2DataFrame df) {
                                                        if (reqHeaders != null
                                                                && "GET".contentEquals(reqHeaders.method())) {
                                                            emptyGetDataFrames.incrementAndGet();
                                                        }
                                                        ByteBuf content = df.content();
                                                        byte[] bytes = new byte[content.readableBytes()];
                                                        content.readBytes(bytes);
                                                        body.writeBytes(bytes);
                                                        if (df.isEndStream()) {
                                                            reply(ctx, reqHeaders, body.toByteArray());
                                                        }
                                                    }
                                                } finally {
                                                    ReferenceCountUtil.release(msg);
                                                }
                                            }

                                            private void reply(
                                                    ChannelHandlerContext ctx, Http2Headers headers, byte[] payload) {
                                                byte[] resp = "GET".contentEquals(headers.method())
                                                        ? ("ok:" + headers.path()).getBytes(StandardCharsets.UTF_8)
                                                        : payload;
                                                Http2Headers rh = new DefaultHttp2Headers()
                                                        .status("200")
                                                        .set("content-type", "application/octet-stream");
                                                ctx.write(new DefaultHttp2HeadersFrame(rh, false));
                                                ctx.writeAndFlush(new DefaultHttp2DataFrame(
                                                        Unpooled.wrappedBuffer(resp), true));
                                            }
                                        });
                                    }
                                }));
                    }
                })
                .bind("127.0.0.1", 0)
                .sync()
                .channel();
        H2TestServer upstream = new H2TestServer(boss, worker, serverChannel);

        int gwPort = freePort();
        RouteConfig route = route("h2c-fast", "/fast", "h2c://127.0.0.1:" + upstream.port());
        GatewayHttpServer gateway = buildGateway(gwPort, List.of(route), TlsSettings.disabled());
        H2TestClient client = null;
        try {
            gateway.start();
            client = connectH2Client("127.0.0.1", gwPort, null);

            // 1. 连续 + 并发空体 GET：命中缓存父连接同步快路径，上游仅收到单帧 HEADERS(END_STREAM)，零 DATA 帧
            for (int i = 0; i < 15; i++) {
                Http2Headers hdrs = new DefaultHttp2Headers()
                        .method("GET")
                        .scheme("http")
                        .authority("127.0.0.1:" + gwPort)
                        .path("/fast/get/" + i);
                H2Reply reply = client.sendEmpty(hdrs).get(5, TimeUnit.SECONDS);
                assertEquals("200", reply.status());
                assertEquals("ok:/fast/get/" + i, new String(reply.body(), StandardCharsets.UTF_8));
            }
            assertEquals(15, emptyGetHeadersEndStream.get(), "每个空体 GET 都应以单帧 HEADERS(END_STREAM) 到达上游");
            assertEquals(0, emptyGetDataFrames.get(), "空体 GET 不应产生额外空 DATA 帧");
            assertEquals(1, upstreamConnections.get());

            // 2. 大包 POST（256 KiB，超过默认 65 KiB 流控窗口）：验证放大后的 1 MiB 流窗口与 4 MiB 连接窗口无停顿透传
            byte[] largePayload = new byte[256 * 1024];
            for (int i = 0; i < largePayload.length; i++) {
                largePayload[i] = (byte) (i * 31 + 7);
            }
            Http2Headers postHdrs = new DefaultHttp2Headers()
                    .method("POST")
                    .scheme("http")
                    .authority("127.0.0.1:" + gwPort)
                    .path("/fast/large");
            H2Reply largeReply = client.sendUnary(postHdrs, largePayload).get(10, TimeUnit.SECONDS);
            assertEquals("200", largeReply.status());
            assertArrayEquals(largePayload, largeReply.body());
        } finally {
            if (client != null) {
                client.close();
            }
            gateway.shutdown();
            upstream.close();
        }
    }

    @Test
    void sharedTimeoutWheelEnforcesHttp2AndGrpcDeadlines() throws Exception {
        // 永不响应的上游，验证共享时间轮及时触发 HTTP/2 504 与 gRPC DEADLINE_EXCEEDED(4)
        H2TestServer hangingUpstream = startH2Server(null, new AtomicInteger(), (ctx, headers, body) -> {
            // intentionally do not reply
        });

        int gwPort = freePort();
        RouteConfig h2Route = route("h2-timeout", "/slow-h2", "h2c://127.0.0.1:" + hangingUpstream.port());
        h2Route.setRequestTimeoutMillis(200);
        RouteConfig grpcRoute = route("grpc-timeout", "/demo.Slow", "grpc://127.0.0.1:" + hangingUpstream.port());
        grpcRoute.setRequestTimeoutMillis(200);

        GatewayHttpServer gateway = buildGateway(gwPort, List.of(h2Route, grpcRoute), TlsSettings.disabled());
        H2TestClient client = null;
        try {
            gateway.start();
            client = connectH2Client("127.0.0.1", gwPort, null);

            H2Reply h2Timeout = client.sendEmpty(new DefaultHttp2Headers()
                    .method("GET")
                    .scheme("http")
                    .authority("127.0.0.1:" + gwPort)
                    .path("/slow-h2/ping")).get(5, TimeUnit.SECONDS);
            assertEquals("504", h2Timeout.status());

            H2Reply grpcTimeout = client.sendUnary(new DefaultHttp2Headers()
                            .method("POST")
                            .scheme("http")
                            .authority("127.0.0.1:" + gwPort)
                            .path("/demo.Slow/Call")
                            .set("content-type", HttpConstants.MEDIA_TYPE_GRPC)
                            .set("te", "trailers"),
                    wrapGrpcFrame("wait".getBytes(StandardCharsets.UTF_8))).get(5, TimeUnit.SECONDS);
            assertEquals("200", grpcTimeout.status());
            assertEquals("4", grpcTimeout.effectiveGrpcStatus(), "gRPC 超时应返回 DEADLINE_EXCEEDED(4)");
        } finally {
            if (client != null) {
                client.close();
            }
            gateway.shutdown();
            hangingUpstream.close();
        }
    }

    @Test
    void upstreamRstStreamCleanlyFailsHttp2AndGrpcWithoutPoisoningParentConnection() throws Exception {
        AtomicInteger callCount = new AtomicInteger();
        H2TestServer upstream = startH2Server(null, new AtomicInteger(), (ctx, headers, body) -> {
            if (headers.path().toString().contains("/reset")) {
                ctx.writeAndFlush(new DefaultHttp2ResetFrame(Http2Error.INTERNAL_ERROR));
                return;
            }
            int seq = callCount.incrementAndGet();
            Http2Headers resp = new DefaultHttp2Headers().status("200").set("content-type", "text/plain");
            ctx.write(new DefaultHttp2HeadersFrame(resp, false));
            ctx.writeAndFlush(new DefaultHttp2DataFrame(
                    Unpooled.wrappedBuffer(("ok-" + seq).getBytes(StandardCharsets.UTF_8)), true));
        });

        int gwPort = freePort();
        RouteConfig h2Route = route("h2-rst", "/rst-h2", "h2c://127.0.0.1:" + upstream.port());
        RouteConfig grpcRoute = route("grpc-rst", "/demo.Rst", "grpc://127.0.0.1:" + upstream.port());
        GatewayHttpServer gateway = buildGateway(gwPort, List.of(h2Route, grpcRoute), TlsSettings.disabled());
        H2TestClient client = null;
        try {
            gateway.start();
            client = connectH2Client("127.0.0.1", gwPort, null);

            H2Reply h2Reset = client.sendEmpty(new DefaultHttp2Headers()
                    .method("GET")
                    .scheme("http")
                    .authority("127.0.0.1:" + gwPort)
                    .path("/rst-h2/reset")).get(5, TimeUnit.SECONDS);
            assertEquals("502", h2Reset.status());

            H2Reply grpcReset = client.sendUnary(new DefaultHttp2Headers()
                            .method("POST")
                            .scheme("http")
                            .authority("127.0.0.1:" + gwPort)
                            .path("/demo.Rst/reset")
                            .set("content-type", HttpConstants.MEDIA_TYPE_GRPC)
                            .set("te", "trailers"),
                    wrapGrpcFrame("boom".getBytes(StandardCharsets.UTF_8))).get(5, TimeUnit.SECONDS);
            assertEquals("200", grpcReset.status());
            assertEquals("14", grpcReset.effectiveGrpcStatus(), "上游 RST_STREAM 时 gRPC 应返回 UNAVAILABLE(14)");

            // 父连接在单流 RST_STREAM 后仍保持健康可复用
            H2Reply okReply = client.sendEmpty(new DefaultHttp2Headers()
                    .method("GET")
                    .scheme("http")
                    .authority("127.0.0.1:" + gwPort)
                    .path("/rst-h2/healthy")).get(5, TimeUnit.SECONDS);
            assertEquals("200", okReply.status());
            assertEquals("ok-1", new String(okReply.body(), StandardCharsets.UTF_8));
        } finally {
            if (client != null) {
                client.close();
            }
            gateway.shutdown();
            upstream.close();
        }
    }

    @Test
    void routeValidatorAcceptsHttp2AndGrpcSchemesOnNettyAndRejectsOnJdk() {
        RouteValidator nettyValidator = new RouteValidator(DiscoveryType.STATIC, "netty");
        for (String scheme : List.of("h2", "h2c", "grpc", "grpcs")) {
            RouteConfig cfg = route("r-" + scheme, "/" + scheme, scheme + "://127.0.0.1:9090");
            List<RouteConfig> validated = nettyValidator.normalizeAndValidate(List.of(cfg));
            assertEquals(1, validated.size());
            assertEquals(scheme + "://127.0.0.1:9090", validated.get(0).getTargetUrl());
        }

        RouteValidator jdkValidator = new RouteValidator(DiscoveryType.STATIC, "jdk");
        RouteConfig grpcOnJdk = route("bad", "/grpc", "grpc://127.0.0.1:9090");
        assertThrows(IllegalArgumentException.class, () -> jdkValidator.normalizeAndValidate(List.of(grpcOnJdk)));
    }

    private GatewayHttpServer buildGateway(int port, List<RouteConfig> routes, TlsSettings tls) {
        return GatewayHttpServer.builder(port)
                .bindHost("127.0.0.1")
                .adminEnabled(false)
                .routes(routes)
                .routeOverlayPath(tempDir.resolve("h2-overlay-" + port + ".json"))
                .options(GatewayOptions.builder().proxyOutbound("netty").build())
                .tls(tls)
                .build();
    }

    private static RouteConfig route(String id, String prefix, String targetUrl) {
        RouteConfig cfg = new RouteConfig();
        cfg.setId(id);
        cfg.setBusinessPrefix(prefix);
        cfg.setTargetUrl(targetUrl);
        return cfg;
    }

    /** 构造标准 5 字节长度前缀 gRPC 帧（compressed=0 + 4 字节大端长度 + 载荷）。 */
    private static byte[] wrapGrpcFrame(byte[] payload) {
        ByteBuffer buf = ByteBuffer.allocate(5 + payload.length);
        buf.put((byte) 0);
        buf.putInt(payload.length);
        buf.put(payload);
        return buf.array();
    }

    /** 解包标准 5 字节长度前缀 gRPC 帧并校验长度。 */
    private static byte[] unwrapGrpcFrame(byte[] framed) {
        assertTrue(framed.length >= 5, "非法 gRPC 帧长度: " + framed.length);
        ByteBuffer buf = ByteBuffer.wrap(framed);
        assertEquals(0, buf.get());
        int len = buf.getInt();
        byte[] payload = new byte[len];
        buf.get(payload);
        assertArrayEquals(wrapGrpcFrame(payload), framed);
        return payload;
    }

    private static int freePort() throws Exception {
        try (ServerSocket socket = new ServerSocket(0, 50, InetAddress.getByName("127.0.0.1"))) {
            socket.setReuseAddress(true);
            return socket.getLocalPort();
        }
    }

    @FunctionalInterface
    private interface UnaryH2Handler {
        void handle(ChannelHandlerContext ctx, Http2Headers headers, byte[] body);
    }

    private static H2TestServer startH2Server(SslContext ssl, AtomicInteger connCounter, UnaryH2Handler handler)
            throws Exception {
        EventLoopGroup boss = new NioEventLoopGroup(1);
        EventLoopGroup worker = new NioEventLoopGroup(2);
        Channel ch = new ServerBootstrap()
                .group(boss, worker)
                .channel(NioServerSocketChannel.class)
                .childHandler(new ChannelInitializer<SocketChannel>() {
                    @Override
                    protected void initChannel(SocketChannel socket) {
                        connCounter.incrementAndGet();
                        if (ssl != null) {
                            socket.pipeline().addLast(ssl.newHandler(socket.alloc()));
                        }
                        socket.pipeline()
                                .addLast(Http2FrameCodecBuilder.forServer().build())
                                .addLast(new Http2MultiplexHandler(new ChannelInitializer<Channel>() {
                                    @Override
                                    protected void initChannel(Channel stream) {
                                        stream.pipeline().addLast(new ChannelInboundHandlerAdapter() {
                                            private Http2Headers reqHeaders;
                                            private final ByteArrayOutputStream body = new ByteArrayOutputStream();

                                            @Override
                                            public void channelRead(ChannelHandlerContext ctx, Object msg) {
                                                try {
                                                    if (msg instanceof Http2HeadersFrame hf) {
                                                        reqHeaders = hf.headers();
                                                        if (hf.isEndStream()) {
                                                            handler.handle(ctx, reqHeaders, body.toByteArray());
                                                        }
                                                    } else if (msg instanceof Http2DataFrame df) {
                                                        ByteBuf content = df.content();
                                                        byte[] bytes = new byte[content.readableBytes()];
                                                        content.readBytes(bytes);
                                                        body.writeBytes(bytes);
                                                        if (df.isEndStream()) {
                                                            handler.handle(ctx, reqHeaders, body.toByteArray());
                                                        }
                                                    }
                                                } finally {
                                                    ReferenceCountUtil.release(msg);
                                                }
                                            }
                                        });
                                    }
                                }));
                    }
                })
                .bind("127.0.0.1", 0)
                .sync()
                .channel();
        return new H2TestServer(boss, worker, ch);
    }

    private static H2TestServer startStreamingBidiGrpcServer() throws Exception {
        EventLoopGroup boss = new NioEventLoopGroup(1);
        EventLoopGroup worker = new NioEventLoopGroup(2);
        Channel ch = new ServerBootstrap()
                .group(boss, worker)
                .channel(NioServerSocketChannel.class)
                .childHandler(new ChannelInitializer<SocketChannel>() {
                    @Override
                    protected void initChannel(SocketChannel socket) {
                        socket.pipeline()
                                .addLast(Http2FrameCodecBuilder.forServer().build())
                                .addLast(new Http2MultiplexHandler(new ChannelInitializer<Channel>() {
                                    @Override
                                    protected void initChannel(Channel stream) {
                                        stream.pipeline().addLast(new ChannelInboundHandlerAdapter() {
                                            private boolean headersSent;
                                            private int frames;

                                            @Override
                                            public void channelRead(ChannelHandlerContext ctx, Object msg) {
                                                try {
                                                    if (msg instanceof Http2HeadersFrame) {
                                                        if (!headersSent) {
                                                            headersSent = true;
                                                            Http2Headers init = new DefaultHttp2Headers()
                                                                    .status("200")
                                                                    .set("content-type", HttpConstants.MEDIA_TYPE_GRPC);
                                                            ctx.writeAndFlush(new DefaultHttp2HeadersFrame(init, false));
                                                        }
                                                    } else if (msg instanceof Http2DataFrame df) {
                                                        ByteBuf content = df.content();
                                                        if (content.readableBytes() > 0) {
                                                            byte[] raw = new byte[content.readableBytes()];
                                                            content.readBytes(raw);
                                                            frames++;
                                                            String text = new String(
                                                                    unwrapGrpcFrame(raw), StandardCharsets.UTF_8);
                                                            byte[] ack = wrapGrpcFrame(
                                                                    ("bidi-ack:" + text)
                                                                            .getBytes(StandardCharsets.UTF_8));
                                                            ctx.writeAndFlush(new DefaultHttp2DataFrame(
                                                                    Unpooled.wrappedBuffer(ack), false));
                                                        }
                                                        if (df.isEndStream()) {
                                                            Http2Headers trailers = new DefaultHttp2Headers()
                                                                    .set(HttpConstants.GRPC_STATUS_HEADER, "0")
                                                                    .set("x-bidi-count", Integer.toString(frames));
                                                            ctx.writeAndFlush(
                                                                    new DefaultHttp2HeadersFrame(trailers, true));
                                                        }
                                                    }
                                                } finally {
                                                    ReferenceCountUtil.release(msg);
                                                }
                                            }
                                        });
                                    }
                                }));
                    }
                })
                .bind("127.0.0.1", 0)
                .sync()
                .channel();
        return new H2TestServer(boss, worker, ch);
    }

    private static H2TestClient connectH2Client(String host, int port, SslContext ssl) throws Exception {
        EventLoopGroup group = new NioEventLoopGroup(1);
        Channel parent = new Bootstrap()
                .group(group)
                .channel(NioSocketChannel.class)
                .handler(new ChannelInitializer<SocketChannel>() {
                    @Override
                    protected void initChannel(SocketChannel ch) {
                        if (ssl != null) {
                            ch.pipeline().addLast(ssl.newHandler(ch.alloc(), host, port));
                        }
                        ch.pipeline()
                                .addLast(Http2FrameCodecBuilder.forClient().build())
                                .addLast(new Http2MultiplexHandler(new ChannelInboundHandlerAdapter() {
                                    @Override
                                    public void channelRead(ChannelHandlerContext ctx, Object msg) {
                                        ReferenceCountUtil.release(msg);
                                    }
                                }));
                    }
                })
                .connect(host, port)
                .sync()
                .channel();
        return new H2TestClient(group, parent);
    }

    private record H2TestServer(EventLoopGroup boss, EventLoopGroup worker, Channel channel) {
        int port() {
            return ((InetSocketAddress) channel.localAddress()).getPort();
        }

        void close() {
            channel.close().syncUninterruptibly();
            worker.shutdownGracefully(0, 1, TimeUnit.SECONDS);
            boss.shutdownGracefully(0, 1, TimeUnit.SECONDS);
        }
    }

    private record H2TestClient(EventLoopGroup group, Channel parent) {
        CompletableFuture<H2Reply> sendEmpty(Http2Headers headers) throws Exception {
            CompletableFuture<H2Reply> replyFuture = new CompletableFuture<>();
            Http2StreamChannel stream = openUnaryReplyStream(replyFuture);
            stream.writeAndFlush(new DefaultHttp2HeadersFrame(headers, true));
            return replyFuture;
        }

        CompletableFuture<H2Reply> sendUnary(Http2Headers headers, byte[] body) throws Exception {
            CompletableFuture<H2Reply> replyFuture = new CompletableFuture<>();
            Http2StreamChannel stream = openUnaryReplyStream(replyFuture);
            stream.write(new DefaultHttp2HeadersFrame(headers, false));
            stream.writeAndFlush(new DefaultHttp2DataFrame(Unpooled.wrappedBuffer(body), true));
            return replyFuture;
        }

        private Http2StreamChannel openUnaryReplyStream(CompletableFuture<H2Reply> replyFuture) throws Exception {
            return new Http2StreamChannelBootstrap(parent)
                    .handler(new ChannelInitializer<Channel>() {
                        @Override
                        protected void initChannel(Channel ch) {
                            ch.pipeline().addLast(new ChannelInboundHandlerAdapter() {
                                private String status;
                                private final Map<String, String> initHeaders = new LinkedHashMap<>();
                                private final Map<String, String> trailers = new LinkedHashMap<>();
                                private final ByteArrayOutputStream data = new ByteArrayOutputStream();

                                @Override
                                public void channelRead(ChannelHandlerContext ctx, Object msg) {
                                    try {
                                        if (msg instanceof Http2HeadersFrame hf) {
                                            if (status == null && hf.headers().status() != null) {
                                                status = hf.headers().status().toString();
                                                hf.headers().forEach(e -> initHeaders.put(
                                                        e.getKey().toString(), e.getValue().toString()));
                                            } else {
                                                hf.headers().forEach(e -> trailers.put(
                                                        e.getKey().toString(), e.getValue().toString()));
                                            }
                                            if (hf.isEndStream()) {
                                                replyFuture.complete(
                                                        new H2Reply(status, initHeaders, trailers, data.toByteArray()));
                                            }
                                        } else if (msg instanceof Http2DataFrame df) {
                                            ByteBuf content = df.content();
                                            byte[] chunk = new byte[content.readableBytes()];
                                            content.readBytes(chunk);
                                            data.writeBytes(chunk);
                                            if (df.isEndStream()) {
                                                replyFuture.complete(
                                                        new H2Reply(status, initHeaders, trailers, data.toByteArray()));
                                            }
                                        }
                                    } finally {
                                        ReferenceCountUtil.release(msg);
                                    }
                                }

                                @Override
                                public void exceptionCaught(ChannelHandlerContext ctx, Throwable cause) {
                                    replyFuture.completeExceptionally(cause);
                                }
                            });
                        }
                    })
                    .open()
                    .sync()
                    .getNow();
        }

        Http2StreamChannel openBidiStream(
                Http2Headers headers,
                BlockingQueue<byte[]> framesOut,
                CompletableFuture<Map<String, String>> trailersFuture) throws Exception {
            Http2StreamChannel stream = new Http2StreamChannelBootstrap(parent)
                    .handler(new ChannelInitializer<Channel>() {
                        @Override
                        protected void initChannel(Channel ch) {
                            ch.pipeline().addLast(new ChannelInboundHandlerAdapter() {
                                private boolean gotInitial;
                                private final Map<String, String> trailers = new LinkedHashMap<>();

                                @Override
                                public void channelRead(ChannelHandlerContext ctx, Object msg) {
                                    try {
                                        if (msg instanceof Http2HeadersFrame hf) {
                                            if (!gotInitial && hf.headers().status() != null) {
                                                gotInitial = true;
                                            } else {
                                                hf.headers().forEach(e -> trailers.put(
                                                        e.getKey().toString(), e.getValue().toString()));
                                            }
                                            if (hf.isEndStream()) {
                                                trailersFuture.complete(trailers);
                                            }
                                        } else if (msg instanceof Http2DataFrame df) {
                                            ByteBuf content = df.content();
                                            if (content.readableBytes() > 0) {
                                                byte[] chunk = new byte[content.readableBytes()];
                                                content.readBytes(chunk);
                                                framesOut.offer(chunk);
                                            }
                                            if (df.isEndStream()) {
                                                trailersFuture.complete(trailers);
                                            }
                                        }
                                    } finally {
                                        ReferenceCountUtil.release(msg);
                                    }
                                }
                            });
                        }
                    })
                    .open()
                    .sync()
                    .getNow();
            stream.writeAndFlush(new DefaultHttp2HeadersFrame(headers, false)).sync();
            return stream;
        }

        void close() {
            parent.close().syncUninterruptibly();
            group.shutdownGracefully(0, 1, TimeUnit.SECONDS);
        }
    }

    private record H2Reply(
            String status,
            Map<String, String> headers,
            Map<String, String> trailers,
            byte[] body) {

        String effectiveGrpcStatus() {
            return effectiveHeader(HttpConstants.GRPC_STATUS_HEADER);
        }

        String effectiveHeader(String name) {
            String fromTrailers = trailers.get(name);
            return fromTrailers != null ? fromTrailers : headers.get(name);
        }
    }
}
