package com.rover.gateway.core.proxy;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.rover.gateway.core.config.GatewayRuntimeConfigManager;
import com.rover.gateway.core.discovery.DiscoverySettings;
import com.rover.gateway.core.filter.FilterSettings;
import com.rover.gateway.core.route.RouteConfig;
import com.rover.gateway.core.route.RouteOverlayStore;
import com.rover.gateway.core.runtime.GatewayRuntime;
import com.rover.gateway.core.server.GatewayHttpServerHandler;
import io.netty.bootstrap.ServerBootstrap;
import io.netty.channel.Channel;
import io.netty.channel.ChannelInitializer;
import io.netty.channel.EventLoopGroup;
import io.netty.channel.nio.NioEventLoopGroup;
import io.netty.channel.socket.SocketChannel;
import io.netty.channel.socket.nio.NioServerSocketChannel;
import io.netty.handler.codec.http.HttpObjectAggregator;
import io.netty.handler.codec.http.HttpServerCodec;
import io.netty.handler.codec.http.websocketx.TextWebSocketFrame;
import io.netty.handler.codec.http.websocketx.WebSocketServerProtocolHandler;
import java.io.ByteArrayOutputStream;
import java.io.BufferedInputStream;
import java.io.BufferedOutputStream;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class GatewayStreamingProxyIntegrationTest {

    private static final int MAX_FRAME_PAYLOAD_BYTES = 1_048_576;

    @TempDir
    Path directory;

    @Test
    void sseFlushesEventsBeforeTheUpstreamStreamEnds() throws Exception {
        try (ServerSocket upstream = new ServerSocket(0)) {
            CountDownLatch sent = new CountDownLatch(1);
            Thread upstreamThread = new Thread(() -> serveSse(upstream, sent), "sse-test-upstream");
            upstreamThread.setDaemon(true);
            upstreamThread.start();

            try (GatewayHarness gateway = startGateway(
                    upstream.getLocalPort(), "/events", "", "sse-route");
                    Socket client = new Socket("127.0.0.1", gateway.port())) {
                client.setSoTimeout(5000);
                BufferedOutputStream request = new BufferedOutputStream(client.getOutputStream());
                request.write(("GET /events/live HTTP/1.1\r\n"
                        + "Host: localhost\r\n"
                        + "Accept: text/event-stream\r\n"
                        + "Connection: keep-alive\r\n\r\n").getBytes(StandardCharsets.US_ASCII));
                request.flush();

                String received = readUntil(client, "data: hello\n\n");
                assertTrue(sent.await(2, TimeUnit.SECONDS));
                assertTrue(received.contains("HTTP/1.1 200"), received);
                assertTrue(received.toLowerCase().contains("content-type: text/event-stream"), received);
                assertTrue(received.contains("data: hello\n\n"), received);
            }
        }
    }

    @Test
    void websocketHandshakeAndTextFramesAreRelayedBothWays() throws Exception {
        EventLoopGroup upstreamBoss = new NioEventLoopGroup(1);
        EventLoopGroup upstreamWorkers = new NioEventLoopGroup(2);
        Channel upstream = null;
        try {
            upstream = new ServerBootstrap().group(upstreamBoss, upstreamWorkers)
                    .channel(NioServerSocketChannel.class)
                    .childHandler(new ChannelInitializer<SocketChannel>() {
                        @Override
                        protected void initChannel(SocketChannel channel) {
                            channel.pipeline()
                                    .addLast(new HttpServerCodec())
                                    .addLast(new HttpObjectAggregator(8192))
                                    .addLast(new WebSocketServerProtocolHandler(
                                            "/ws", null, false, MAX_FRAME_PAYLOAD_BYTES))
                                    .addLast(new io.netty.channel.SimpleChannelInboundHandler<TextWebSocketFrame>() {
                                        @Override
                                        protected void channelRead0(
                                                io.netty.channel.ChannelHandlerContext ctx,
                                                TextWebSocketFrame frame) {
                                            ctx.writeAndFlush(new TextWebSocketFrame(frame.text()));
                                        }
                                    });
                        }
                    }).bind("127.0.0.1", 0).sync().channel();

            try (GatewayHarness gateway = startGateway(
                    ((InetSocketAddress) upstream.localAddress()).getPort(),
                    "/socket", "/socket", "ws-route");
                    Socket client = new Socket("127.0.0.1", gateway.port())) {
                client.setSoTimeout(5000);
                BufferedInputStream input = new BufferedInputStream(client.getInputStream());
                BufferedOutputStream output = new BufferedOutputStream(client.getOutputStream());
                output.write(("GET /socket/ws HTTP/1.1\r\n"
                        + "Host: localhost\r\n"
                        + "Connection: keep-alive, Upgrade\r\n"
                        + "Upgrade: websocket\r\n"
                        + "Sec-WebSocket-Version: 13\r\n"
                        + "Sec-WebSocket-Key: dGhlIHNhbXBsZSBub25jZQ==\r\n\r\n")
                        .getBytes(StandardCharsets.US_ASCII));
                output.flush();

                String headers = readHeaders(input);
                assertTrue(headers.startsWith("HTTP/1.1 101"), headers);
                writeMaskedTextFrame(output, "hello");
                assertEquals("hello", readServerTextFrame(input));
            }
        } finally {
            if (upstream != null) upstream.close().syncUninterruptibly();
            upstreamWorkers.shutdownGracefully().syncUninterruptibly();
            upstreamBoss.shutdownGracefully().syncUninterruptibly();
        }
    }

    private GatewayHarness startGateway(int upstreamPort, String prefix, String stripPrefix, String id)
            throws Exception {
        RouteConfig route = new RouteConfig();
        route.setId(id);
        route.setBusinessPrefix(prefix);
        route.setTargetUrl("http://127.0.0.1:" + upstreamPort);
        route.setStripPrefix(stripPrefix);
        GatewayRuntime runtime = new GatewayRuntime(
                0,
                List.of(route),
                1000,
                3000,
                new FilterSettings(),
                DiscoverySettings.staticDefaults(),
                null,
                new GatewayRuntimeConfigManager(),
                null,
                new RouteOverlayStore(directory.resolve(id + "-routes.json")));
        EventLoopGroup boss = new NioEventLoopGroup(1);
        EventLoopGroup workers = new NioEventLoopGroup(4);
        Channel server = new ServerBootstrap().group(boss, workers)
                .channel(NioServerSocketChannel.class)
                .childHandler(new ChannelInitializer<SocketChannel>() {
                    @Override
                    protected void initChannel(SocketChannel channel) {
                        channel.pipeline()
                                .addLast(new HttpServerCodec())
                                .addLast(new GatewayHttpServerHandler(runtime, false));
                    }
                }).bind("127.0.0.1", 0).sync().channel();
        return new GatewayHarness(server, boss, workers, runtime);
    }

    private static void serveSse(ServerSocket server, CountDownLatch sent) {
        try (Socket socket = server.accept()) {
            socket.setSoTimeout(5000);
            BufferedInputStream input = new BufferedInputStream(socket.getInputStream());
            while (!readAsciiLine(input).isEmpty()) {
                // Consume the request headers before sending the response.
            }
            byte[] event = "data: hello\n\n".getBytes(StandardCharsets.UTF_8);
            BufferedOutputStream output = new BufferedOutputStream(socket.getOutputStream());
            output.write(("HTTP/1.1 200 OK\r\n"
                    + "Content-Type: text/event-stream; charset=utf-8\r\n"
                    + "Cache-Control: no-cache\r\n"
                    + "Transfer-Encoding: chunked\r\n"
                    + "Connection: keep-alive\r\n\r\n"
                    + Integer.toHexString(event.length) + "\r\n").getBytes(StandardCharsets.US_ASCII));
            output.write(event);
            output.write("\r\n".getBytes(StandardCharsets.US_ASCII));
            output.flush();
            sent.countDown();
            while (input.read() != -1) {
                // Keep the event stream open until the client disconnects.
            }
        } catch (Exception ignored) {
            sent.countDown();
        }
    }

    private static String readUntil(Socket socket, String marker) throws Exception {
        BufferedInputStream input = new BufferedInputStream(socket.getInputStream());
        ByteArrayOutputStream output = new ByteArrayOutputStream();
        byte[] buffer = new byte[256];
        String value = "";
        while (!value.contains(marker)) {
            int read = input.read(buffer);
            if (read < 0) {
                break;
            }
            output.write(buffer, 0, read);
            value = output.toString(StandardCharsets.UTF_8);
        }
        return value;
    }

    private static String readHeaders(BufferedInputStream input) throws Exception {
        StringBuilder value = new StringBuilder();
        int matched = 0;
        while (matched < 4) {
            int next = input.read();
            if (next < 0) {
                throw new IllegalStateException("Connection ended before HTTP headers completed");
            }
            value.append((char) next);
            matched = switch (matched) {
                case 0 -> next == '\r' ? 1 : 0;
                case 1 -> next == '\n' ? 2 : next == '\r' ? 1 : 0;
                case 2 -> next == '\r' ? 3 : 0;
                default -> next == '\n' ? 4 : 0;
            };
        }
        return value.toString();
    }

    private static String readAsciiLine(BufferedInputStream input) throws Exception {
        ByteArrayOutputStream line = new ByteArrayOutputStream();
        int previous = -1;
        int next;
        while ((next = input.read()) >= 0) {
            if (previous == '\r' && next == '\n') {
                byte[] bytes = line.toByteArray();
                return new String(bytes, 0, Math.max(0, bytes.length - 1), StandardCharsets.US_ASCII);
            }
            line.write(next);
            previous = next;
        }
        return "";
    }

    private static void writeMaskedTextFrame(BufferedOutputStream output, String text) throws Exception {
        byte[] payload = text.getBytes(StandardCharsets.UTF_8);
        byte[] mask = { 3, 7, 11, 19 };
        output.write(0x81);
        output.write(0x80 | payload.length);
        output.write(mask);
        for (int i = 0; i < payload.length; i++) {
            output.write(payload[i] ^ mask[i % mask.length]);
        }
        output.flush();
    }

    private static String readServerTextFrame(BufferedInputStream input) throws Exception {
        int first = input.read();
        int second = input.read();
        if (first < 0 || second < 0 || (first & 0x0f) != 1 || (second & 0x80) != 0) {
            throw new IllegalStateException("Expected an unmasked WebSocket text frame");
        }
        int size = second & 0x7f;
        if (size == 126) {
            size = (input.read() << 8) | input.read();
        } else if (size == 127) {
            throw new IllegalStateException("Unexpected oversized WebSocket test frame");
        }
        byte[] payload = input.readNBytes(size);
        if (payload.length != size) {
            throw new IllegalStateException("Truncated WebSocket frame");
        }
        return new String(payload, StandardCharsets.UTF_8);
    }

    private record GatewayHarness(
            Channel server,
            EventLoopGroup boss,
            EventLoopGroup workers,
            GatewayRuntime runtime) implements AutoCloseable {
        int port() {
            return ((InetSocketAddress) server.localAddress()).getPort();
        }

        @Override
        public void close() {
            server.close().syncUninterruptibly();
            // runtime.close() 释放连接池时要用到出站 EventLoop，
            // 必须在 shutdownGracefully 之前调用，否则 FixedChannelPool.close
            // 会落到已终止的 executor 上抛 RejectedExecutionException。
            runtime.close();
            workers.shutdownGracefully().syncUninterruptibly();
            boss.shutdownGracefully().syncUninterruptibly();
        }
    }
}
