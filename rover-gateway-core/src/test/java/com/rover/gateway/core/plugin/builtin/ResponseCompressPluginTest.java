package com.rover.gateway.core.plugin.builtin;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.rover.common.db.DatabaseConfig;
import com.rover.common.json.JsonCodec;
import com.rover.gateway.core.config.GatewayOptions;
import com.rover.gateway.core.plugin.builtin.StreamingResponseCompressor.ContentTypeMatcher;
import com.rover.gateway.core.plugin.builtin.StreamingResponseCompressor.Encoding;
import com.rover.gateway.core.route.RouteConfig;
import com.rover.gateway.core.server.GatewayHttpServer;
import com.sun.net.httpserver.HttpServer;
import io.netty.buffer.ByteBuf;
import io.netty.buffer.Unpooled;
import io.netty.channel.embedded.EmbeddedChannel;
import io.netty.handler.codec.http.DefaultFullHttpResponse;
import io.netty.handler.codec.http.DefaultHttpContent;
import io.netty.handler.codec.http.DefaultHttpResponse;
import io.netty.handler.codec.http.DefaultLastHttpContent;
import io.netty.handler.codec.http.FullHttpResponse;
import io.netty.handler.codec.http.HttpContent;
import io.netty.handler.codec.http.HttpHeaderNames;
import io.netty.handler.codec.http.HttpHeaderValues;
import io.netty.handler.codec.http.HttpResponse;
import io.netty.handler.codec.http.HttpResponseStatus;
import io.netty.handler.codec.http.HttpVersion;
import io.netty.handler.codec.http.LastHttpContent;
import java.io.BufferedInputStream;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.zip.GZIPInputStream;
import java.util.zip.GZIPOutputStream;
import java.util.zip.InflaterInputStream;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * 流式透明响应压缩插件（{@code response-compress}）单测与真实端到端集成测试：
 * 验证 Accept-Encoding 权重协商、gzip/deflate 流式与整包 100% 字节还原、小包/SSE/已有编码/no-transform/204/304/HEAD 跳过、
 * Vary: Accept-Encoding 设置、Keep-Alive 连续请求压缩与非压缩交替零串包，以及与 access-log 插件协同运行。
 */
class ResponseCompressPluginTest {

    @TempDir
    Path tempDir;

    @Test
    void acceptEncodingNegotiationRespectsQualityWeightsAndDefaults() {
        List<Encoding> both = List.of(Encoding.GZIP, Encoding.DEFLATE);

        assertEquals(Encoding.GZIP, ResponseCompressPluginFactory.negotiateEncoding("gzip, deflate", both));
        assertEquals(Encoding.GZIP, ResponseCompressPluginFactory.negotiateEncoding("deflate, gzip", both));
        assertEquals(Encoding.DEFLATE, ResponseCompressPluginFactory.negotiateEncoding("deflate;q=0.9, gzip;q=0.5", both));
        assertEquals(Encoding.DEFLATE, ResponseCompressPluginFactory.negotiateEncoding("gzip;q=0, deflate;q=0.8", both));
        assertEquals(Encoding.DEFLATE, ResponseCompressPluginFactory.negotiateEncoding("gzip;q=0, *", both));
        assertEquals(Encoding.GZIP, ResponseCompressPluginFactory.negotiateEncoding("x-gzip", both));
        assertEquals(Encoding.GZIP, ResponseCompressPluginFactory.negotiateEncoding("*", both));
        assertNull(ResponseCompressPluginFactory.negotiateEncoding(null, both));
        assertNull(ResponseCompressPluginFactory.negotiateEncoding("   ", both));
        assertNull(ResponseCompressPluginFactory.negotiateEncoding("identity", both));
        assertNull(ResponseCompressPluginFactory.negotiateEncoding("gzip;q=0, identity", both));
        assertNull(ResponseCompressPluginFactory.negotiateEncoding("br, zstd", both));
        assertNull(ResponseCompressPluginFactory.negotiateEncoding("*;q=0", both));
        assertNull(ResponseCompressPluginFactory.negotiateEncoding("gzip;q=0.2, identity;q=1.0", both));

        assertEquals(
                Encoding.DEFLATE,
                ResponseCompressPluginFactory.negotiateEncoding("gzip, deflate", List.of(Encoding.DEFLATE)));
    }

    @Test
    void factoryValidatesConfigParameters() {
        ResponseCompressPluginFactory factory = new ResponseCompressPluginFactory();
        assertEquals("response-compress", factory.name());

        assertThrows(IllegalArgumentException.class, () -> factory.create(Map.of("level", 0)));
        assertThrows(IllegalArgumentException.class, () -> factory.create(Map.of("level", 10)));
        assertThrows(IllegalArgumentException.class, () -> factory.create(Map.of("minLength", -1)));
        assertThrows(IllegalArgumentException.class, () -> factory.create(Map.of("encodings", List.of("br"))));
        assertThrows(IllegalArgumentException.class, () -> factory.create(Map.of("encodings", List.of())));
        assertThrows(IllegalArgumentException.class, () -> factory.create(Map.of("contentTypes", List.of())));
        assertThrows(IllegalArgumentException.class, () -> factory.create(Map.of("contentTypes", List.of("invalid"))));
    }

    @Test
    void embeddedCompressorHandlesFullAndStreamingGzipDeflateAndSkipsIneligibleResponses() throws Exception {
        ContentTypeMatcher matcher = new ContentTypeMatcher(ResponseCompressPluginFactory.DEFAULT_CONTENT_TYPES);
        byte[] payload = repeatPayload("rover-gateway-json-record-", 200);

        // 1. FullHttpResponse 一步压缩 gzip + 精确 Content-Length + 保留原有 Vary: Origin + 自摘除
        EmbeddedChannel fullGzipCh = new EmbeddedChannel();
        fullGzipCh.pipeline().addLast(
                StreamingResponseCompressor.HANDLER_NAME,
                new StreamingResponseCompressor(Encoding.GZIP, 6, 1024, matcher, false));
        DefaultFullHttpResponse fullResp = new DefaultFullHttpResponse(
                HttpVersion.HTTP_1_1, HttpResponseStatus.OK, Unpooled.wrappedBuffer(payload));
        fullResp.headers().set(HttpHeaderNames.CONTENT_TYPE, "application/json; charset=UTF-8");
        fullResp.headers().set(HttpHeaderNames.VARY, "Origin");
        fullResp.headers().setInt(HttpHeaderNames.CONTENT_LENGTH, payload.length);
        fullGzipCh.writeOutbound(fullResp);

        FullHttpResponse compressedFull = fullGzipCh.readOutbound();
        try {
            assertNotNull(compressedFull);
            assertEquals("gzip", compressedFull.headers().get(HttpHeaderNames.CONTENT_ENCODING));
            assertEquals("Origin, Accept-Encoding", compressedFull.headers().get(HttpHeaderNames.VARY));
            assertNull(compressedFull.headers().get(HttpHeaderNames.TRANSFER_ENCODING));
            assertEquals(compressedFull.content().readableBytes(),
                    compressedFull.headers().getInt(HttpHeaderNames.CONTENT_LENGTH));
            assertTrue(compressedFull.content().readableBytes() < payload.length);
            assertArrayEquals(payload, gunzip(toBytes(compressedFull.content())));
            assertNull(fullGzipCh.pipeline().get(StreamingResponseCompressor.HANDLER_NAME), "完成后必须自摘除");
        } finally {
            if (compressedFull != null) {
                compressedFull.release();
            }
            fullGzipCh.finishAndReleaseAll();
        }

        // 2. 流式多帧 deflate 压缩（含直接内存 ByteBuf 与 100-Continue 透传）
        EmbeddedChannel streamDeflateCh = new EmbeddedChannel();
        streamDeflateCh.pipeline().addLast(
                StreamingResponseCompressor.HANDLER_NAME,
                new StreamingResponseCompressor(Encoding.DEFLATE, 6, 1024, matcher, false));
        DefaultFullHttpResponse continueResp = new DefaultFullHttpResponse(
                HttpVersion.HTTP_1_1, HttpResponseStatus.CONTINUE, Unpooled.EMPTY_BUFFER);
        streamDeflateCh.writeOutbound(continueResp);
        FullHttpResponse outContinue = streamDeflateCh.readOutbound();
        assertEquals(100, outContinue.status().code());
        outContinue.release();
        assertNotNull(streamDeflateCh.pipeline().get(StreamingResponseCompressor.HANDLER_NAME), "1xx 后不得提前摘除");

        DefaultHttpResponse headersResp = new DefaultHttpResponse(HttpVersion.HTTP_1_1, HttpResponseStatus.OK);
        headersResp.headers().set(HttpHeaderNames.CONTENT_TYPE, "text/plain; charset=utf-8");
        headersResp.headers().setInt(HttpHeaderNames.CONTENT_LENGTH, payload.length);
        streamDeflateCh.writeOutbound(headersResp);

        int split = payload.length / 3;
        ByteBuf directChunk1 = Unpooled.directBuffer(split).writeBytes(payload, 0, split);
        ByteBuf heapChunk2 = Unpooled.wrappedBuffer(payload, split, split);
        ByteBuf lastChunk = Unpooled.wrappedBuffer(payload, split * 2, payload.length - split * 2);
        streamDeflateCh.writeOutbound(new DefaultHttpContent(directChunk1));
        streamDeflateCh.writeOutbound(new DefaultHttpContent(heapChunk2));
        DefaultLastHttpContent lastFrame = new DefaultLastHttpContent(lastChunk);
        lastFrame.trailingHeaders().set("X-Checksum", "ok");
        streamDeflateCh.writeOutbound(lastFrame);

        HttpResponse outHeaders = streamDeflateCh.readOutbound();
        assertEquals("deflate", outHeaders.headers().get(HttpHeaderNames.CONTENT_ENCODING));
        assertEquals("Accept-Encoding", outHeaders.headers().get(HttpHeaderNames.VARY));
        assertNull(outHeaders.headers().get(HttpHeaderNames.CONTENT_LENGTH));
        assertEquals(HttpHeaderValues.CHUNKED.toString(), outHeaders.headers().get(HttpHeaderNames.TRANSFER_ENCODING));

        ByteArrayOutputStream compressedStream = new ByteArrayOutputStream();
        LastHttpContent seenLast = null;
        Object frame;
        while ((frame = streamDeflateCh.readOutbound()) != null) {
            HttpContent chunk = assertInstanceOf(HttpContent.class, frame);
            compressedStream.writeBytes(toBytes(chunk.content()));
            if (chunk instanceof LastHttpContent last) {
                seenLast = last;
                assertEquals("ok", last.trailingHeaders().get("X-Checksum"));
            }
            chunk.release();
        }
        assertNotNull(seenLast);
        assertArrayEquals(payload, inflate(compressedStream.toByteArray()));
        assertNull(streamDeflateCh.pipeline().get(StreamingResponseCompressor.HANDLER_NAME));
        streamDeflateCh.finishAndReleaseAll();

        // 3. 逐项验证跳过规则：204、304、HEAD、no-transform、SSE、非白名单 MIME、已有 Content-Encoding、小包
        assertSkipped(matcher, HttpResponseStatus.NO_CONTENT, "application/json", null, null, payload, false);
        assertSkipped(matcher, HttpResponseStatus.NOT_MODIFIED, "application/json", null, null, payload, false);
        assertSkipped(matcher, HttpResponseStatus.OK, "application/json", null, null, payload, true);
        assertSkipped(matcher, HttpResponseStatus.OK, "application/json", "gzip", null, payload, false);
        assertSkipped(matcher, HttpResponseStatus.OK, "application/json", null, "public, no-transform", payload, false);
        assertSkipped(matcher, HttpResponseStatus.OK, "text/event-stream; charset=utf-8", null, null, payload, false);
        assertSkipped(matcher, HttpResponseStatus.OK, "image/png", null, null, payload, false);
        assertSkipped(matcher, HttpResponseStatus.OK, "application/json", null, null,
                "{\"tiny\":true}".getBytes(StandardCharsets.UTF_8), false);
    }

    @Test
    void endToEndGzipDeflateStreamingSkipAndKeepAliveAlternation() throws Exception {
        byte[] largeJson = buildLargeJsonPayload(160);
        byte[] hugeStreamingJson = buildLargeJsonPayload(2_400);
        byte[] smallJson = "{\"small\":true}".getBytes(StandardCharsets.UTF_8);
        byte[] precompressedBody = gzip(largeJson);
        byte[] binaryBody = repeatPayload("BIN-DATA-", 200);
        String sseBody = "data: event-1\n\ndata: event-2\n\n";

        HttpServer backend = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        backend.createContext("/api/large", exchange -> {
            exchange.getResponseHeaders().set("Content-Type", "application/json; charset=UTF-8");
            exchange.getResponseHeaders().set("Vary", "Origin");
            exchange.sendResponseHeaders(200, largeJson.length);
            try (OutputStream out = exchange.getResponseBody()) {
                out.write(largeJson);
            }
        });
        backend.createContext("/api/stream", exchange -> {
            exchange.getResponseHeaders().set("Content-Type", "application/json");
            // length=0 触发 chunked 流式响应
            exchange.sendResponseHeaders(200, 0);
            try (OutputStream out = exchange.getResponseBody()) {
                int step = 8192;
                for (int offset = 0; offset < hugeStreamingJson.length; offset += step) {
                    int len = Math.min(step, hugeStreamingJson.length - offset);
                    out.write(hugeStreamingJson, offset, len);
                    out.flush();
                }
            }
        });
        backend.createContext("/api/small", exchange -> {
            exchange.getResponseHeaders().set("Content-Type", "application/json");
            exchange.sendResponseHeaders(200, smallJson.length);
            try (OutputStream out = exchange.getResponseBody()) {
                out.write(smallJson);
            }
        });
        backend.createContext("/api/sse", exchange -> {
            exchange.getResponseHeaders().set("Content-Type", "text/event-stream; charset=UTF-8");
            exchange.sendResponseHeaders(200, 0);
            try (OutputStream out = exchange.getResponseBody()) {
                out.write(sseBody.getBytes(StandardCharsets.UTF_8));
                out.flush();
            }
        });
        backend.createContext("/api/precompressed", exchange -> {
            exchange.getResponseHeaders().set("Content-Type", "application/json");
            exchange.getResponseHeaders().set("Content-Encoding", "gzip");
            exchange.sendResponseHeaders(200, precompressedBody.length);
            try (OutputStream out = exchange.getResponseBody()) {
                out.write(precompressedBody);
            }
        });
        backend.createContext("/api/binary", exchange -> {
            exchange.getResponseHeaders().set("Content-Type", "application/octet-stream");
            exchange.sendResponseHeaders(200, binaryBody.length);
            try (OutputStream out = exchange.getResponseBody()) {
                out.write(binaryBody);
            }
        });
        backend.start();

        int backendPort = backend.getAddress().getPort();
        int gatewayPort = freePort();
        Path accessLogFile = tempDir.resolve("e2e-access.jsonl");

        RouteConfig route = new RouteConfig();
        route.setId("compress-api");
        route.setBusinessPrefix("/api");
        route.setTargetUrl("http://127.0.0.1:" + backendPort);
        Map<String, Map<String, Object>> plugins = new LinkedHashMap<>();
        plugins.put("access-log", Map.of(
                "sink", "file",
                "filePath", accessLogFile.toString(),
                "flushIntervalMs", 20,
                "includeHeaders", List.of("Authorization", "X-Trace-Tag")));
        plugins.put("response-compress", Map.of(
                "level", 6,
                "minLength", 1024));
        route.setPlugins(plugins);

        DatabaseConfig tempStorage = DatabaseConfig.resolve(
                "sqlite", tempDir.resolve("compress-e2e.db").toString(), null, null, null, 1);
        GatewayHttpServer server = GatewayHttpServer.builder(gatewayPort)
                .bindHost("127.0.0.1")
                .routes(List.of(route))
                .adminEnabled(false)
                .routeOverlayPath(tempDir.resolve("compress-routes.overlay.json"))
                .options(GatewayOptions.defaults().toBuilder().storage(tempStorage).build())
                .build();
        server.start();

        HttpClient client = HttpClient.newBuilder()
                .version(HttpClient.Version.HTTP_1_1)
                .connectTimeout(Duration.ofSeconds(5))
                .build();
        String baseUrl = "http://127.0.0.1:" + gatewayPort;
        try {
            // 1. 端到端 gzip 压缩 + Vary 合并 + 字节 100% 还原
            java.net.http.HttpResponse<byte[]> gzipResp = client.send(
                    HttpRequest.newBuilder(URI.create(baseUrl + "/api/large"))
                            .header("Accept-Encoding", "gzip, deflate")
                            .header("Authorization", "Bearer e2e-secret")
                            .header("X-Trace-Tag", "gzip-case")
                            .GET().build(),
                    java.net.http.HttpResponse.BodyHandlers.ofByteArray());
            assertEquals(200, gzipResp.statusCode());
            assertEquals("gzip", gzipResp.headers().firstValue("Content-Encoding").orElse(null));
            String vary = gzipResp.headers().firstValue("Vary").orElse("");
            assertTrue(vary.contains("Origin") && vary.contains("Accept-Encoding"), "Vary 应保留 Origin 并追加 Accept-Encoding: " + vary);
            assertTrue(gzipResp.body().length < largeJson.length);
            assertArrayEquals(largeJson, gunzip(gzipResp.body()));

            // 2. 端到端 deflate 权重协商 + 字节 100% 还原
            java.net.http.HttpResponse<byte[]> deflateResp = client.send(
                    HttpRequest.newBuilder(URI.create(baseUrl + "/api/large"))
                            .header("Accept-Encoding", "deflate;q=0.9, gzip;q=0.4")
                            .GET().build(),
                    java.net.http.HttpResponse.BodyHandlers.ofByteArray());
            assertEquals(200, deflateResp.statusCode());
            assertEquals("deflate", deflateResp.headers().firstValue("Content-Encoding").orElse(null));
            assertArrayEquals(largeJson, inflate(deflateResp.body()));

            // 3. 大包流式 chunked 响应压缩 + 字节 100% 还原
            java.net.http.HttpResponse<byte[]> streamResp = client.send(
                    HttpRequest.newBuilder(URI.create(baseUrl + "/api/stream"))
                            .header("Accept-Encoding", "gzip")
                            .GET().build(),
                    java.net.http.HttpResponse.BodyHandlers.ofByteArray());
            assertEquals(200, streamResp.statusCode());
            assertEquals("gzip", streamResp.headers().firstValue("Content-Encoding").orElse(null));
            assertTrue(streamResp.body().length < hugeStreamingJson.length);
            assertArrayEquals(hugeStreamingJson, gunzip(streamResp.body()));

            // 4. 小包 (< minLength) 跳过压缩
            java.net.http.HttpResponse<byte[]> smallResp = client.send(
                    HttpRequest.newBuilder(URI.create(baseUrl + "/api/small"))
                            .header("Accept-Encoding", "gzip")
                            .GET().build(),
                    java.net.http.HttpResponse.BodyHandlers.ofByteArray());
            assertEquals(200, smallResp.statusCode());
            assertTrue(smallResp.headers().firstValue("Content-Encoding").isEmpty());
            assertArrayEquals(smallJson, smallResp.body());

            // 5. SSE 严格跳过压缩
            java.net.http.HttpResponse<String> sseResp = client.send(
                    HttpRequest.newBuilder(URI.create(baseUrl + "/api/sse"))
                            .header("Accept-Encoding", "gzip")
                            .header("Accept", "text/event-stream")
                            .GET().build(),
                    java.net.http.HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
            assertEquals(200, sseResp.statusCode());
            assertTrue(sseResp.headers().firstValue("Content-Encoding").isEmpty());
            assertEquals(sseBody, sseResp.body());

            // 6. 上游已有 Content-Encoding 不做二次压缩
            java.net.http.HttpResponse<byte[]> preResp = client.send(
                    HttpRequest.newBuilder(URI.create(baseUrl + "/api/precompressed"))
                            .header("Accept-Encoding", "gzip")
                            .GET().build(),
                    java.net.http.HttpResponse.BodyHandlers.ofByteArray());
            assertEquals(200, preResp.statusCode());
            assertEquals("gzip", preResp.headers().firstValue("Content-Encoding").orElse(null));
            assertArrayEquals(precompressedBody, preResp.body());
            assertArrayEquals(largeJson, gunzip(preResp.body()));

            // 7. 单条 Keep-Alive TCP 连接连续交替发送压缩与非压缩请求，验证零串包
            verifyKeepAliveAlternatingOnSingleSocket(gatewayPort, largeJson, smallJson, binaryBody);
        } finally {
            server.shutdown();
            backend.stop(0);
        }

        // 8. 验证端到端 access-log 插件落盘并脱敏 Authorization
        assertTrue(Files.exists(accessLogFile));
        List<String> logLines = Files.readAllLines(accessLogFile, StandardCharsets.UTF_8);
        assertTrue(logLines.size() >= 6, "应采集所有端到端请求访问日志，实际行数: " + logLines.size());
        boolean foundGzipRecord = false;
        for (String line : logLines) {
            assertFalse(line.contains("e2e-secret"), "access-log 文件不得包含明文 Authorization");
            Map<String, Object> record = JsonCodec.parseObjectMap(line);
            assertEquals("compress-api", record.get("routeId"));
            if (line.contains("gzip-case")) {
                foundGzipRecord = true;
                assertTrue(line.contains("[REDACTED]"));
            }
        }
        assertTrue(foundGzipRecord, "应记录带脱敏 Authorization 与保留 X-Trace-Tag 的访问日志");
    }

    private static void verifyKeepAliveAlternatingOnSingleSocket(
            int gatewayPort,
            byte[] largeJson,
            byte[] smallJson,
            byte[] binaryBody) throws Exception {
        try (Socket socket = new Socket("127.0.0.1", gatewayPort)) {
            socket.setSoTimeout(5_000);
            OutputStream out = socket.getOutputStream();
            BufferedInputStream in = new BufferedInputStream(socket.getInputStream());

            // #1 gzip 压缩
            RawHttpResponse r1 = sendRawHttp11(out, in, "/api/large", "gzip");
            assertEquals(200, r1.status);
            assertEquals("gzip", r1.headers.get("content-encoding"));
            assertArrayEquals(largeJson, gunzip(r1.body));

            // #2 无 Accept-Encoding 明文透传
            RawHttpResponse r2 = sendRawHttp11(out, in, "/api/large", null);
            assertEquals(200, r2.status);
            assertNull(r2.headers.get("content-encoding"));
            assertArrayEquals(largeJson, r2.body);

            // #3 deflate 压缩
            RawHttpResponse r3 = sendRawHttp11(out, in, "/api/large", "deflate");
            assertEquals(200, r3.status);
            assertEquals("deflate", r3.headers.get("content-encoding"));
            assertArrayEquals(largeJson, inflate(r3.body));

            // #4 小包跳过压缩
            RawHttpResponse r4 = sendRawHttp11(out, in, "/api/small", "gzip");
            assertEquals(200, r4.status);
            assertNull(r4.headers.get("content-encoding"));
            assertArrayEquals(smallJson, r4.body);

            // #5 非白名单 binary 跳过压缩
            RawHttpResponse r5 = sendRawHttp11(out, in, "/api/binary", "gzip");
            assertEquals(200, r5.status);
            assertNull(r5.headers.get("content-encoding"));
            assertArrayEquals(binaryBody, r5.body);

            // #6 再次 gzip 压缩确认状态机无残留
            RawHttpResponse r6 = sendRawHttp11(out, in, "/api/large", "gzip");
            assertEquals(200, r6.status);
            assertEquals("gzip", r6.headers.get("content-encoding"));
            assertArrayEquals(largeJson, gunzip(r6.body));
        }
    }

    private static void assertSkipped(
            ContentTypeMatcher matcher,
            HttpResponseStatus status,
            String contentType,
            String existingEncoding,
            String cacheControl,
            byte[] payload,
            boolean headRequest) {
        EmbeddedChannel channel = new EmbeddedChannel();
        channel.pipeline().addLast(
                StreamingResponseCompressor.HANDLER_NAME,
                new StreamingResponseCompressor(Encoding.GZIP, 6, 1024, matcher, headRequest));
        DefaultFullHttpResponse resp = new DefaultFullHttpResponse(
                HttpVersion.HTTP_1_1, status, Unpooled.wrappedBuffer(payload));
        if (contentType != null) {
            resp.headers().set(HttpHeaderNames.CONTENT_TYPE, contentType);
        }
        if (existingEncoding != null) {
            resp.headers().set(HttpHeaderNames.CONTENT_ENCODING, existingEncoding);
        }
        if (cacheControl != null) {
            resp.headers().set(HttpHeaderNames.CACHE_CONTROL, cacheControl);
        }
        resp.headers().setInt(HttpHeaderNames.CONTENT_LENGTH, payload.length);
        channel.writeOutbound(resp);

        FullHttpResponse out = channel.readOutbound();
        try {
            assertNotNull(out);
            assertEquals(existingEncoding, out.headers().get(HttpHeaderNames.CONTENT_ENCODING));
            assertArrayEquals(payload, toBytes(out.content()));
            assertNull(channel.pipeline().get(StreamingResponseCompressor.HANDLER_NAME));
        } finally {
            if (out != null) {
                out.release();
            }
            channel.finishAndReleaseAll();
        }
    }

    private record RawHttpResponse(int status, Map<String, String> headers, byte[] body) {
    }

    private static RawHttpResponse sendRawHttp11(
            OutputStream out,
            BufferedInputStream in,
            String path,
            String acceptEncoding) throws IOException {
        StringBuilder req = new StringBuilder();
        req.append("GET ").append(path).append(" HTTP/1.1\r\n");
        req.append("Host: 127.0.0.1\r\n");
        req.append("Connection: keep-alive\r\n");
        if (acceptEncoding != null) {
            req.append("Accept-Encoding: ").append(acceptEncoding).append("\r\n");
        }
        req.append("\r\n");
        out.write(req.toString().getBytes(StandardCharsets.US_ASCII));
        out.flush();

        String statusLine = readAsciiLine(in);
        String[] parts = statusLine.split(" ");
        int status = Integer.parseInt(parts[1]);

        Map<String, String> headers = new LinkedHashMap<>();
        while (true) {
            String line = readAsciiLine(in);
            if (line.isEmpty()) {
                break;
            }
            int colon = line.indexOf(':');
            if (colon > 0) {
                headers.put(line.substring(0, colon).strip().toLowerCase(Locale.ROOT),
                        line.substring(colon + 1).strip());
            }
        }

        byte[] body;
        String te = headers.get("transfer-encoding");
        if (te != null && te.toLowerCase(Locale.ROOT).contains("chunked")) {
            body = readChunkedBody(in);
        } else {
            int len = Integer.parseInt(headers.getOrDefault("content-length", "0"));
            body = readExactBytes(in, len);
        }
        return new RawHttpResponse(status, headers, body);
    }

    private static String readAsciiLine(InputStream in) throws IOException {
        ByteArrayOutputStream buf = new ByteArrayOutputStream();
        int prev = -1;
        while (true) {
            int b = in.read();
            if (b == -1) {
                throw new IOException("Unexpected EOF reading HTTP line");
            }
            if (prev == '\r' && b == '\n') {
                byte[] raw = buf.toByteArray();
                return new String(raw, 0, raw.length - 1, StandardCharsets.US_ASCII);
            }
            buf.write(b);
            prev = b;
        }
    }

    private static byte[] readChunkedBody(InputStream in) throws IOException {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        while (true) {
            String sizeLine = readAsciiLine(in);
            int semi = sizeLine.indexOf(';');
            String hex = (semi >= 0 ? sizeLine.substring(0, semi) : sizeLine).strip();
            int chunkSize = Integer.parseInt(hex, 16);
            if (chunkSize == 0) {
                // 消费尾头直到空行
                while (!readAsciiLine(in).isEmpty()) {
                    // skip trailers
                }
                return out.toByteArray();
            }
            out.writeBytes(readExactBytes(in, chunkSize));
            String crlf = readAsciiLine(in);
            assertEquals("", crlf);
        }
    }

    private static byte[] readExactBytes(InputStream in, int length) throws IOException {
        byte[] data = new byte[length];
        int offset = 0;
        while (offset < length) {
            int read = in.read(data, offset, length - offset);
            if (read == -1) {
                throw new IOException("Unexpected EOF reading HTTP body");
            }
            offset += read;
        }
        return data;
    }

    private static byte[] buildLargeJsonPayload(int count) {
        List<Map<String, Object>> items = new ArrayList<>(count);
        for (int i = 0; i < count; i++) {
            items.add(Map.of(
                    "id", i,
                    "name", "rover-item-" + i,
                    "description", "transparent streaming compression test payload segment #" + i));
        }
        return JsonCodec.toJson(Map.of("items", items)).getBytes(StandardCharsets.UTF_8);
    }

    private static byte[] repeatPayload(String unit, int times) {
        StringBuilder sb = new StringBuilder(unit.length() * times);
        for (int i = 0; i < times; i++) {
            sb.append(unit).append(i).append(';');
        }
        return sb.toString().getBytes(StandardCharsets.UTF_8);
    }

    private static byte[] gzip(byte[] raw) throws IOException {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        try (GZIPOutputStream gz = new GZIPOutputStream(out)) {
            gz.write(raw);
        }
        return out.toByteArray();
    }

    private static byte[] gunzip(byte[] compressed) throws IOException {
        try (GZIPInputStream in = new GZIPInputStream(new ByteArrayInputStream(compressed))) {
            return in.readAllBytes();
        }
    }

    private static byte[] inflate(byte[] compressed) throws IOException {
        try (InflaterInputStream in = new InflaterInputStream(new ByteArrayInputStream(compressed))) {
            return in.readAllBytes();
        }
    }

    private static byte[] toBytes(ByteBuf buf) {
        byte[] bytes = new byte[buf.readableBytes()];
        buf.getBytes(buf.readerIndex(), bytes);
        return bytes;
    }

    private static int freePort() throws IOException {
        try (ServerSocket socket = new ServerSocket(0)) {
            return socket.getLocalPort();
        }
    }
}
