package com.rover.gateway.core.plugin.builtin;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.rover.common.db.DatabaseConfig;
import com.rover.common.spi.plugin.RoutePlugin;
import com.rover.gateway.core.config.GatewayOptions;
import com.rover.gateway.core.filter.GatewayRequestContext;
import com.rover.gateway.core.plugin.builtin.GrpcTranscodePluginFactory.ResponseDecoderHandler;
import com.rover.gateway.core.route.RouteConfig;
import com.rover.gateway.core.server.GatewayHttpServer;
import io.netty.bootstrap.ServerBootstrap;
import io.netty.buffer.ByteBuf;
import io.netty.buffer.Unpooled;
import io.netty.channel.Channel;
import io.netty.channel.ChannelHandlerContext;
import io.netty.channel.ChannelInboundHandlerAdapter;
import io.netty.channel.ChannelInitializer;
import io.netty.channel.EventLoopGroup;
import io.netty.channel.embedded.EmbeddedChannel;
import io.netty.channel.nio.NioEventLoopGroup;
import io.netty.channel.socket.SocketChannel;
import io.netty.channel.socket.nio.NioServerSocketChannel;
import io.netty.handler.codec.http.DefaultFullHttpRequest;
import io.netty.handler.codec.http.DefaultFullHttpResponse;
import io.netty.handler.codec.http.DefaultHttpContent;
import io.netty.handler.codec.http.DefaultHttpResponse;
import io.netty.handler.codec.http.DefaultLastHttpContent;
import io.netty.handler.codec.http.FullHttpResponse;
import io.netty.handler.codec.http.HttpHeaderNames;
import io.netty.handler.codec.http.HttpMethod;
import io.netty.handler.codec.http.HttpResponseStatus;
import io.netty.handler.codec.http.HttpVersion;
import io.netty.handler.codec.http2.DefaultHttp2DataFrame;
import io.netty.handler.codec.http2.DefaultHttp2Headers;
import io.netty.handler.codec.http2.DefaultHttp2HeadersFrame;
import io.netty.handler.codec.http2.Http2DataFrame;
import io.netty.handler.codec.http2.Http2FrameCodecBuilder;
import io.netty.handler.codec.http2.Http2HeadersFrame;
import io.netty.handler.codec.http2.Http2MultiplexHandler;
import io.netty.util.ReferenceCountUtil;
import java.io.ByteArrayOutputStream;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * {@link GrpcTranscodePluginFactory} 单元测试与端到端集成测试：
 * 覆盖 5 字节 gRPC 帧编解码、全量 grpc-status 映射、JSON/Query 入站封装、
 * Trailers/Trailers-Only 响应解码自摘除及真实 GatewayHttpServer 端到端透明转码。
 */
class GrpcTranscodePluginTest {

    private static final ObjectMapper MAPPER = new ObjectMapper();
    private final GrpcTranscodePluginFactory factory = new GrpcTranscodePluginFactory();

    @TempDir
    Path tempDir;

    @Test
    void validatesConfigFrameCodecAndStatusMapping() {
        assertEquals("grpc-transcode", factory.name());
        assertEquals(390, factory.defaultPriority());

        assertThrows(IllegalArgumentException.class, () -> factory.create(Map.of("method", "SayHello")));
        assertThrows(IllegalArgumentException.class, () -> factory.create(Map.of("service", "demo.Greeter")));
        assertThrows(IllegalArgumentException.class, () -> factory.create(Map.of(
                "service", "demo/Greeter", "method", "SayHello")));
        assertThrows(IllegalArgumentException.class, () -> factory.create(Map.of(
                "service", "demo.Greeter", "method", "SayHello", "timeoutMs", 0)));
        assertThrows(IllegalArgumentException.class, () -> factory.create(Map.of(
                "service", "demo.Greeter", "method", "SayHello", "contentType", "application/json")));

        byte[] payload = "{\"name\":\"rover\"}".getBytes(StandardCharsets.UTF_8);
        byte[] framed = GrpcTranscodePluginFactory.encodeGrpcFrame(payload);
        assertEquals(5 + payload.length, framed.length);
        assertEquals(0, framed[0]);
        assertEquals(payload.length, ((framed[1] & 0xFF) << 24)
                | ((framed[2] & 0xFF) << 16)
                | ((framed[3] & 0xFF) << 8)
                | (framed[4] & 0xFF));
        assertArrayEquals(payload, GrpcTranscodePluginFactory.decodeGrpcFrame(framed));

        // 非法或压缩帧抛异常
        assertThrows(IllegalArgumentException.class, () -> GrpcTranscodePluginFactory.decodeGrpcFrame(new byte[]{0, 1}));
        byte[] compressed = framed.clone();
        compressed[0] = 1;
        assertThrows(IllegalArgumentException.class, () -> GrpcTranscodePluginFactory.decodeGrpcFrame(compressed));

        // grpc-status -> HTTP 状态码完整映射
        assertEquals(200, GrpcTranscodePluginFactory.mapGrpcStatusToHttp(0));
        assertEquals(400, GrpcTranscodePluginFactory.mapGrpcStatusToHttp(3));
        assertEquals(504, GrpcTranscodePluginFactory.mapGrpcStatusToHttp(4));
        assertEquals(404, GrpcTranscodePluginFactory.mapGrpcStatusToHttp(5));
        assertEquals(403, GrpcTranscodePluginFactory.mapGrpcStatusToHttp(7));
        assertEquals(401, GrpcTranscodePluginFactory.mapGrpcStatusToHttp(16));
        assertEquals(502, GrpcTranscodePluginFactory.mapGrpcStatusToHttp(2));
        assertEquals(502, GrpcTranscodePluginFactory.mapGrpcStatusToHttp(13));
        assertEquals(502, GrpcTranscodePluginFactory.mapGrpcStatusToHttp(14));
    }

    @Test
    void rewritesRequestPathMethodHeadersAndFramesBodyOrQueryParams() throws Exception {
        RoutePlugin plugin = factory.create(Map.of(
                "service", "demo.Greeter",
                "method", "SayHello",
                "timeoutMs", 2500));

        // 1. POST JSON 正文封装为 5 字节 gRPC 帧
        EmbeddedChannel ch = new EmbeddedChannel(new ChannelInboundHandlerAdapter());
        try {
            byte[] json = "{\"name\":\"Alice\"}".getBytes(StandardCharsets.UTF_8);
            DefaultFullHttpRequest post = new DefaultFullHttpRequest(
                    HttpVersion.HTTP_1_1, HttpMethod.POST, "/api/greet", Unpooled.wrappedBuffer(json));
            post.headers().set(HttpHeaderNames.CONTENT_TYPE, "application/json");
            post.headers().setInt(HttpHeaderNames.CONTENT_LENGTH, json.length);
            GatewayRequestContext gw = new GatewayRequestContext(ch.pipeline().lastContext(), post, "/api/greet");

            plugin.execute(gw, c -> CompletableFuture.completedFuture(null)).join();
            assertEquals("/demo.Greeter/SayHello", gw.requestUri());
            assertEquals(HttpMethod.POST, gw.getRequest().method());
            assertEquals("application/grpc+json", gw.getRequest().headers().get(HttpHeaderNames.CONTENT_TYPE));
            assertEquals("trailers", gw.getRequest().headers().get("te"));
            assertEquals("2500m", gw.getRequest().headers().get("grpc-timeout"));
            assertEquals(5 + json.length, gw.getRequest().headers().getInt(HttpHeaderNames.CONTENT_LENGTH));
            byte[] pipeBytes = gw.getBodyPipe().collectBytes().join();
            assertArrayEquals(json, GrpcTranscodePluginFactory.decodeGrpcFrame(pipeBytes));
            assertNotNull(ch.pipeline().get(GrpcTranscodePluginFactory.RESP_DECODER_HANDLER_NAME));
            post.release();
        } finally {
            ch.finishAndReleaseAll();
        }

        // 2. GET Query 参数转换为 JSON 并封装为 gRPC 帧
        EmbeddedChannel getCh = new EmbeddedChannel(new ChannelInboundHandlerAdapter());
        try {
            DefaultFullHttpRequest get = new DefaultFullHttpRequest(
                    HttpVersion.HTTP_1_1, HttpMethod.GET, "/api/greet?name=Bob&lang=zh");
            GatewayRequestContext gw = new GatewayRequestContext(getCh.pipeline().lastContext(), get, "/api/greet");
            plugin.execute(gw, c -> CompletableFuture.completedFuture(null)).join();

            assertEquals("/demo.Greeter/SayHello", gw.requestUri());
            assertEquals(HttpMethod.POST, gw.getRequest().method());
            byte[] decoded = GrpcTranscodePluginFactory.decodeGrpcFrame(gw.getBodyPipe().collectBytes().join());
            JsonNode node = MAPPER.readTree(decoded);
            assertEquals("Bob", node.get("name").asText());
            assertEquals("zh", node.get("lang").asText());
            get.release();
        } finally {
            getCh.finishAndReleaseAll();
        }
    }

    @Test
    void responseDecoderHandlesStreamingTrailersAndTrailersOnlyErrors() throws Exception {
        // 1. 流式响应分片 + Trailers(grpc-status=0) -> 剥离 5B 帧头返回 HTTP 200 JSON 并自摘除
        EmbeddedChannel okCh = new EmbeddedChannel();
        try {
            okCh.pipeline().addLast(
                    GrpcTranscodePluginFactory.RESP_DECODER_HANDLER_NAME,
                    new ResponseDecoderHandler(65_536));
            byte[] framed = GrpcTranscodePluginFactory.encodeGrpcFrame(
                    "{\"reply\":\"Hello Alice\"}".getBytes(StandardCharsets.UTF_8));
            DefaultHttpResponse head = new DefaultHttpResponse(HttpVersion.HTTP_1_1, HttpResponseStatus.OK);
            head.headers().set(HttpHeaderNames.CONTENT_TYPE, "application/grpc+json");
            okCh.writeOutbound(head);
            okCh.writeOutbound(new DefaultHttpContent(Unpooled.wrappedBuffer(framed, 0, 7)));
            DefaultLastHttpContent last = new DefaultLastHttpContent(
                    Unpooled.wrappedBuffer(framed, 7, framed.length - 7));
            last.trailingHeaders().set("grpc-status", "0");
            okCh.writeOutbound(last);

            FullHttpResponse resp = okCh.readOutbound();
            assertNotNull(resp);
            try {
                assertEquals(200, resp.status().code());
                assertEquals("application/json; charset=UTF-8", resp.headers().get(HttpHeaderNames.CONTENT_TYPE));
                assertEquals("{\"reply\":\"Hello Alice\"}", resp.content().toString(StandardCharsets.UTF_8));
                assertNull(okCh.pipeline().get(GrpcTranscodePluginFactory.RESP_DECODER_HANDLER_NAME));
            } finally {
                resp.release();
            }
        } finally {
            okCh.finishAndReleaseAll();
        }

        // 2. 流式响应 Trailers(grpc-status=5, grpc-message=user%20not%20found) -> HTTP 404 JSON
        EmbeddedChannel notFoundCh = new EmbeddedChannel();
        try {
            notFoundCh.pipeline().addLast(
                    GrpcTranscodePluginFactory.RESP_DECODER_HANDLER_NAME,
                    new ResponseDecoderHandler(65_536));
            DefaultHttpResponse head = new DefaultHttpResponse(HttpVersion.HTTP_1_1, HttpResponseStatus.OK);
            head.headers().set(HttpHeaderNames.CONTENT_TYPE, "application/grpc+json");
            notFoundCh.writeOutbound(head);
            DefaultLastHttpContent last = new DefaultLastHttpContent(Unpooled.EMPTY_BUFFER);
            last.trailingHeaders().set("grpc-status", "5");
            last.trailingHeaders().set("grpc-message", "user%20not%20found");
            notFoundCh.writeOutbound(last);

            FullHttpResponse resp = notFoundCh.readOutbound();
            assertNotNull(resp);
            try {
                assertEquals(404, resp.status().code());
                JsonNode err = MAPPER.readTree(resp.content().toString(StandardCharsets.UTF_8));
                assertEquals(5, err.get("code").asInt());
                assertEquals("user not found", err.get("message").asText());
            } finally {
                resp.release();
            }
        } finally {
            notFoundCh.finishAndReleaseAll();
        }

        // 3. Trailers-Only FullHttpResponse(grpc-status=16) -> HTTP 401 JSON
        EmbeddedChannel unauthCh = new EmbeddedChannel();
        try {
            unauthCh.pipeline().addLast(
                    GrpcTranscodePluginFactory.RESP_DECODER_HANDLER_NAME,
                    new ResponseDecoderHandler(65_536));
            DefaultFullHttpResponse trailersOnly = new DefaultFullHttpResponse(
                    HttpVersion.HTTP_1_1, HttpResponseStatus.OK, Unpooled.EMPTY_BUFFER);
            trailersOnly.headers().set(HttpHeaderNames.CONTENT_TYPE, "application/grpc+json");
            trailersOnly.headers().set("grpc-status", "16");
            trailersOnly.headers().set("grpc-message", "missing%20token");
            unauthCh.writeOutbound(trailersOnly);

            FullHttpResponse resp = unauthCh.readOutbound();
            assertNotNull(resp);
            try {
                assertEquals(401, resp.status().code());
                JsonNode err = MAPPER.readTree(resp.content().toString(StandardCharsets.UTF_8));
                assertEquals(16, err.get("code").asInt());
                assertEquals("missing token", err.get("message").asText());
            } finally {
                resp.release();
            }
        } finally {
            unauthCh.finishAndReleaseAll();
        }
    }

    @Test
    void endToEndGatewayTranscodesHttpJsonPostToGrpcFrameAndDecodesResponse() throws Exception {
        AtomicReference<String> receivedPath = new AtomicReference<>();
        AtomicReference<String> receivedMethod = new AtomicReference<>();
        AtomicReference<String> receivedContentType = new AtomicReference<>();
        AtomicReference<String> receivedTimeout = new AtomicReference<>();
        AtomicReference<String> receivedTe = new AtomicReference<>();

        EventLoopGroup boss = new NioEventLoopGroup(1);
        EventLoopGroup worker = new NioEventLoopGroup(2);
        Channel grpcServer = new ServerBootstrap()
                .group(boss, worker)
                .channel(NioServerSocketChannel.class)
                .childHandler(new ChannelInitializer<SocketChannel>() {
                    @Override
                    protected void initChannel(SocketChannel ch) {
                        ch.pipeline().addLast(Http2FrameCodecBuilder.forServer().build());
                        ch.pipeline().addLast(new Http2MultiplexHandler(new ChannelInitializer<Channel>() {
                            @Override
                            protected void initChannel(Channel streamCh) {
                                streamCh.pipeline().addLast(new ChannelInboundHandlerAdapter() {
                                    private final ByteArrayOutputStream body = new ByteArrayOutputStream();

                                    @Override
                                    public void channelRead(ChannelHandlerContext ctx, Object msg) throws Exception {
                                        try {
                                            if (msg instanceof Http2HeadersFrame hf) {
                                                receivedPath.set(String.valueOf(hf.headers().path()));
                                                receivedMethod.set(String.valueOf(hf.headers().method()));
                                                receivedContentType.set(String.valueOf(hf.headers().get("content-type")));
                                                receivedTimeout.set(String.valueOf(hf.headers().get("grpc-timeout")));
                                                receivedTe.set(String.valueOf(hf.headers().get("te")));
                                                if (hf.isEndStream()) {
                                                    respond(ctx);
                                                }
                                            } else if (msg instanceof Http2DataFrame df) {
                                                ByteBuf data = df.content();
                                                byte[] bytes = new byte[data.readableBytes()];
                                                data.readBytes(bytes);
                                                body.write(bytes, 0, bytes.length);
                                                if (df.isEndStream()) {
                                                    respond(ctx);
                                                }
                                            }
                                        } finally {
                                            ReferenceCountUtil.release(msg);
                                        }
                                    }

                                    private void respond(ChannelHandlerContext ctx) throws Exception {
                                        byte[] decodedReq = GrpcTranscodePluginFactory.decodeGrpcFrame(body.toByteArray());
                                        JsonNode reqJson = MAPPER.readTree(decodedReq);
                                        String name = reqJson.get("name").asText();

                                        DefaultHttp2Headers respHeaders = new DefaultHttp2Headers();
                                        respHeaders.status("200");
                                        respHeaders.set("content-type", "application/grpc+json");

                                        if ("missing".equals(name)) {
                                            respHeaders.set("grpc-status", "5");
                                            respHeaders.set("grpc-message", "unknown%20user");
                                            ctx.writeAndFlush(new DefaultHttp2HeadersFrame(respHeaders, true));
                                            return;
                                        }

                                        byte[] respFrame = GrpcTranscodePluginFactory.encodeGrpcFrame(
                                                ("{\"greeting\":\"Hello, " + name + "\"}")
                                                        .getBytes(StandardCharsets.UTF_8));
                                        DefaultHttp2Headers trailers = new DefaultHttp2Headers();
                                        trailers.set("grpc-status", "0");

                                        ctx.write(new DefaultHttp2HeadersFrame(respHeaders, false));
                                        ctx.write(new DefaultHttp2DataFrame(Unpooled.wrappedBuffer(respFrame), false));
                                        ctx.writeAndFlush(new DefaultHttp2HeadersFrame(trailers, true));
                                    }
                                });
                            }
                        }));
                    }
                })
                .bind("127.0.0.1", 0)
                .sync()
                .channel();

        int grpcPort = ((InetSocketAddress) grpcServer.localAddress()).getPort();
        int gatewayPort = freePort();
        RouteConfig route = new RouteConfig();
        route.setId("grpc-e2e");
        route.setBusinessPrefix("/v1/greet");
        route.setTargetUrl("grpc://127.0.0.1:" + grpcPort);
        route.setPlugins(Map.of("grpc-transcode", Map.of(
                "service", "demo.Greeter",
                "method", "SayHello",
                "timeoutMs", 5000)));

        DatabaseConfig storage = DatabaseConfig.resolve(
                "sqlite", tempDir.resolve("grpc-e2e.db").toString(), null, null, null, 1);
        GatewayHttpServer gateway = GatewayHttpServer.builder(gatewayPort)
                .bindHost("127.0.0.1")
                .routes(List.of(route))
                .adminEnabled(false)
                .dispatchOnEventLoop(true)
                .routeOverlayPath(tempDir.resolve("grpc-routes.overlay.json"))
                .options(GatewayOptions.defaults().toBuilder().storage(storage).build())
                .build();
        try {
            gateway.start();
            HttpClient client = HttpClient.newBuilder()
                    .version(HttpClient.Version.HTTP_1_1)
                    .connectTimeout(Duration.ofSeconds(3))
                    .build();
            URI uri = URI.create("http://127.0.0.1:" + gatewayPort + "/v1/greet");

            HttpResponse<String> ok = client.send(
                    HttpRequest.newBuilder(uri)
                            .header("Content-Type", "application/json")
                            .POST(HttpRequest.BodyPublishers.ofString("{\"name\":\"Rover\"}"))
                            .build(),
                    HttpResponse.BodyHandlers.ofString());
            assertEquals(200, ok.statusCode());
            assertEquals("{\"greeting\":\"Hello, Rover\"}", ok.body());
            assertEquals("/demo.Greeter/SayHello", receivedPath.get());
            assertEquals("POST", receivedMethod.get());
            assertEquals("application/grpc+json", receivedContentType.get());
            assertEquals("5000m", receivedTimeout.get());
            assertEquals("trailers", receivedTe.get());

            HttpResponse<String> notFound = client.send(
                    HttpRequest.newBuilder(uri)
                            .header("Content-Type", "application/json")
                            .POST(HttpRequest.BodyPublishers.ofString("{\"name\":\"missing\"}"))
                            .build(),
                    HttpResponse.BodyHandlers.ofString());
            assertEquals(404, notFound.statusCode());
            JsonNode err = MAPPER.readTree(notFound.body());
            assertEquals(5, err.get("code").asInt());
            assertEquals("unknown user", err.get("message").asText());
        } finally {
            gateway.shutdown();
            grpcServer.close().syncUninterruptibly();
            worker.shutdownGracefully(0, 1, TimeUnit.SECONDS).syncUninterruptibly();
            boss.shutdownGracefully(0, 1, TimeUnit.SECONDS).syncUninterruptibly();
        }
    }

    private static int freePort() throws Exception {
        try (ServerSocket socket = new ServerSocket(0)) {
            return socket.getLocalPort();
        }
    }
}
