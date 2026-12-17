package com.rover.gateway.core.plugin.ext;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.rover.common.spi.plugin.RoutePlugin;
import com.rover.gateway.core.plugin.builtin.ExtPluginPreReqFactory;
import io.netty.handler.codec.http.DefaultHttpHeaders;
import io.netty.handler.codec.http.HttpHeaders;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

/** 验证 RVRP v1 二进制帧编解码、防 OOM 长度限制、HTTP 帧头保护、端点解析与部分读重装能力。 */
class ExtPluginProtocolTest {

    @Test
    void frameEncodeDecodeFollowsExactTenByteBigEndianLayout() throws Exception {
        byte[] payload = "{\"action\":\"continue\"}".getBytes(StandardCharsets.UTF_8);
        ByteBuffer encoded = ExtPluginProtocol.encodeFrame(ExtPluginProtocol.TYPE_RESP_CALL, payload);

        assertEquals(ExtPluginProtocol.HEADER_BYTES + payload.length, encoded.remaining());
        assertEquals('R', encoded.get(0));
        assertEquals('V', encoded.get(1));
        assertEquals('R', encoded.get(2));
        assertEquals('P', encoded.get(3));
        assertEquals(1, encoded.get(4));
        assertEquals(ExtPluginProtocol.TYPE_RESP_CALL, Byte.toUnsignedInt(encoded.get(5)));
        assertEquals(payload.length, encoded.order(ByteOrder.BIG_ENDIAN).getInt(6));

        ByteBuffer headerOnly = encoded.slice(0, ExtPluginProtocol.HEADER_BYTES);
        ExtPluginProtocol.FrameHeader decoded = ExtPluginProtocol.decodeHeader(headerOnly);
        assertEquals(ExtPluginProtocol.TYPE_RESP_CALL, decoded.type());
        assertEquals(payload.length, decoded.payloadLength());
    }

    @Test
    void decodeHeaderRejectsOversizedUnsignedLengthBadMagicAndWrongVersionBeforeAllocation() {
        // 超过 MAX_FRAME_BYTES（1 MiB + 1）
        ByteBuffer oversized = rawHeader('R', 'V', 'R', 'P', 1, 2, ExtPluginProtocol.MAX_FRAME_BYTES + 1);
        assertThrows(ExtPluginProtocolException.class, () -> ExtPluginProtocol.decodeHeader(oversized));

        // 恶意 uint32 最大值 0xFFFFFFFF（有符号 int 为 -1，必须按无符号校验拒绝）
        ByteBuffer maxUint32 = rawHeader('R', 'V', 'R', 'P', 1, 2, 0xFFFFFFFF);
        assertThrows(ExtPluginProtocolException.class, () -> ExtPluginProtocol.decodeHeader(maxUint32));

        // 错误魔数
        ByteBuffer badMagic = rawHeader('H', 'T', 'T', 'P', 1, 2, 16);
        assertThrows(ExtPluginProtocolException.class, () -> ExtPluginProtocol.decodeHeader(badMagic));

        // 错误版本
        ByteBuffer badVersion = rawHeader('R', 'V', 'R', 'P', 2, 2, 16);
        assertThrows(ExtPluginProtocolException.class, () -> ExtPluginProtocol.decodeHeader(badVersion));

        // 发送端超限同样被拒绝
        byte[] tooBig = new byte[ExtPluginProtocol.MAX_FRAME_BYTES + 1];
        assertThrows(
                ExtPluginProtocolException.class,
                () -> ExtPluginProtocol.encodeFrame(ExtPluginProtocol.TYPE_REQ_CALL, tooBig));
    }

    @Test
    void encodeRequestAndDecodeContinueAndStopResponses() throws Exception {
        ExtPluginRequest request = new ExtPluginRequest(
                List.of(new ExtPluginConf("rust-tag", Map.of("tag", "canary"))),
                "POST",
                "/api/orders",
                "/api/orders?dryRun=1",
                "10.0.0.8",
                Map.of("Host", "api.example.com", "X-Token", "abc"));
        String json = new String(ExtPluginProtocol.encodeRequest(request), StandardCharsets.UTF_8);
        assertTrue(json.contains("\"name\":\"rust-tag\""));
        assertTrue(json.contains("\"method\":\"POST\""));
        assertTrue(json.contains("\"uri\":\"/api/orders?dryRun=1\""));
        assertTrue(json.contains("\"clientIp\":\"10.0.0.8\""));

        String continueJson = """
                {
                  "action": "continue",
                  "setHeaders": {"X-Injected": "yes"},
                  "addHeaders": {"X-Tag": "v2"},
                  "removeHeaders": ["X-Secret"],
                  "rewriteUri": "/v2/orders?dryRun=1",
                  "setRespHeaders": {"X-Resp": "ok"},
                  "addRespHeaders": {"Vary": "X-Resp"},
                  "removeRespHeaders": ["Server"]
                }
                """;
        ExtPluginResponse cont = ExtPluginProtocol.decodeResponse(continueJson.getBytes(StandardCharsets.UTF_8));
        assertFalse(cont.isStop());
        assertEquals("yes", cont.setHeaders().get("X-Injected"));
        assertEquals("v2", cont.addHeaders().get("X-Tag"));
        assertEquals(List.of("X-Secret"), cont.removeHeaders());
        assertEquals("/v2/orders?dryRun=1", cont.rewriteUri());
        assertEquals("ok", cont.setRespHeaders().get("X-Resp"));
        assertEquals("X-Resp", cont.addRespHeaders().get("Vary"));
        assertEquals(List.of("Server"), cont.removeRespHeaders());

        String stopJson = """
                {
                  "action": "stop",
                  "status": 403,
                  "contentType": "application/json; charset=UTF-8",
                  "headers": {"X-Blocked-By": "guard"},
                  "body": "{\\"error\\":\\"denied\\"}"
                }
                """;
        ExtPluginResponse stop = ExtPluginProtocol.decodeResponse(stopJson.getBytes(StandardCharsets.UTF_8));
        assertTrue(stop.isStop());
        assertEquals(403, stop.status());
        assertEquals("application/json; charset=UTF-8", stop.contentType());
        assertEquals("guard", stop.headers().get("X-Blocked-By"));
        assertEquals("{\"error\":\"denied\"}", stop.body());
    }

    @Test
    void decodeResponseRejectsFramingHeadersAndCrlfInjection() {
        List<String> forbiddenPayloads = List.of(
                "{\"action\":\"continue\",\"setRespHeaders\":{\"Content-Length\":\"123\"}}",
                "{\"action\":\"continue\",\"setRespHeaders\":{\"content-length\":\"0\"}}",
                "{\"action\":\"continue\",\"addRespHeaders\":{\"Transfer-Encoding\":\"chunked\"}}",
                "{\"action\":\"continue\",\"removeRespHeaders\":[\"transfer-encoding\"]}",
                "{\"action\":\"stop\",\"status\":200,\"headers\":{\"Content-Length\":\"5\"},\"body\":\"hi\"}",
                "{\"action\":\"stop\",\"status\":200,\"headers\":{\"Transfer-Encoding\":\"chunked\"},\"body\":\"hi\"}",
                "{\"action\":\"continue\",\"setHeaders\":{\"X-Bad\":\"ok\\r\\nInject: 1\"}}",
                "{\"action\":\"continue\",\"rewriteUri\":\"/ok\\r\\nEvil: 1\"}",
                "{\"action\":\"stop\",\"status\":999,\"body\":\"bad status\"}",
                "{\"action\":\"unknown\"}");

        for (String payload : forbiddenPayloads) {
            assertThrows(
                    ExtPluginProtocolException.class,
                    () -> ExtPluginProtocol.decodeResponse(payload.getBytes(StandardCharsets.UTF_8)),
                    "应拒绝非法响应载荷: " + payload);
        }
    }

    @Test
    void endpointParseAndFactoryValidationRejectInvalidConfig() {
        ExtPluginEndpoint unix = ExtPluginEndpoint.parse("unix:///tmp/rover-test.sock");
        assertEquals(ExtPluginEndpoint.Kind.UNIX, unix.kind());
        assertFalse(unix.isTcp());

        ExtPluginEndpoint tcp = ExtPluginEndpoint.parse("tcp://127.0.0.1:19900");
        assertEquals(ExtPluginEndpoint.Kind.TCP, tcp.kind());
        assertTrue(tcp.isTcp());

        ExtPluginEndpoint ipv6 = ExtPluginEndpoint.parse("tcp://[::1]:19900");
        assertEquals(ExtPluginEndpoint.Kind.TCP, ipv6.kind());

        assertThrows(IllegalArgumentException.class, () -> ExtPluginEndpoint.parse(""));
        assertThrows(IllegalArgumentException.class, () -> ExtPluginEndpoint.parse("http://127.0.0.1:80"));
        assertThrows(IllegalArgumentException.class, () -> ExtPluginEndpoint.parse("unix://relative.sock"));
        assertThrows(IllegalArgumentException.class, () -> ExtPluginEndpoint.parse("tcp://127.0.0.1:0"));
        assertThrows(IllegalArgumentException.class, () -> ExtPluginEndpoint.parse("tcp://127.0.0.1:70000"));
        assertThrows(IllegalArgumentException.class, () -> ExtPluginEndpoint.parse("tcp://127.0.0.1:80/path"));

        ExtPluginPreReqFactory factory = new ExtPluginPreReqFactory();
        assertEquals("ext-plugin-pre-req", factory.name());
        assertEquals(250, factory.defaultPriority());
        assertThrows(IllegalArgumentException.class, () -> factory.create(Map.of()));
        assertThrows(IllegalArgumentException.class, () -> factory.create(Map.of("socket", "tcp://127.0.0.1:19900")));
        assertThrows(
                IllegalArgumentException.class,
                () -> factory.create(Map.of("socket", "tcp://127.0.0.1:19900", "conf", List.of())));
        assertThrows(
                IllegalArgumentException.class,
                () -> factory.create(Map.of(
                        "socket", "tcp://127.0.0.1:19900",
                        "conf", List.of(Map.of("name", "  ")))));
        assertThrows(
                IllegalArgumentException.class,
                () -> factory.create(Map.of(
                        "socket", "tcp://127.0.0.1:19900",
                        "conf", List.of(Map.of("name", "p")),
                        "timeoutMillis", 5)));
        assertThrows(
                IllegalArgumentException.class,
                () -> factory.create(Map.of(
                        "socket", "tcp://127.0.0.1:19900",
                        "conf", List.of(Map.of("name", "p")),
                        "poolSize", 0)));

        // 合法配置可成功编译并正常 close
        RoutePlugin plugin = factory.create(Map.of(
                "socket", "tcp://127.0.0.1:19900",
                "conf", List.of(Map.of("name", "rust-tag"))));
        assertNotNull(plugin);
        plugin.close();
    }

    @Test
    void transportPoolHandlesFragmentedReadsByteByByte() throws Exception {
        byte[] respJson = "{\"action\":\"continue\",\"setHeaders\":{\"X-Drip\":\"ok\"}}"
                .getBytes(StandardCharsets.UTF_8);
        ByteBuffer frameBuf = ExtPluginProtocol.encodeFrame(ExtPluginProtocol.TYPE_RESP_CALL, respJson);
        byte[] fullFrame = new byte[frameBuf.remaining()];
        frameBuf.get(fullFrame);

        try (ServerSocket server = new ServerSocket(0, 8, InetAddress.getLoopbackAddress())) {
            Thread serverThread = new Thread(() -> {
                try (Socket client = server.accept()) {
                    InputStream in = client.getInputStream();
                    byte[] reqHeader = in.readNBytes(ExtPluginProtocol.HEADER_BYTES);
                    int len = ByteBuffer.wrap(reqHeader).order(ByteOrder.BIG_ENDIAN).getInt(6);
                    in.readNBytes(len);

                    OutputStream out = client.getOutputStream();
                    // 每次仅刷 1 字节模拟 TCP 分片，验证客户端 readFully 完整重装
                    for (byte b : fullFrame) {
                        out.write(b);
                        out.flush();
                        Thread.sleep(1);
                    }
                } catch (Exception ignored) {
                    // 测试结束
                }
            });
            serverThread.setDaemon(true);
            serverThread.start();

            ExtPluginEndpoint endpoint = ExtPluginEndpoint.parse("tcp://127.0.0.1:" + server.getLocalPort());
            try (ExtPluginClient client = new ExtPluginClient(endpoint, 2_000, 2)) {
                ExtPluginResponse response = client.call(new ExtPluginRequest(
                        List.of(new ExtPluginConf("drip", Map.of())),
                        "GET",
                        "/drip",
                        "/drip",
                        "127.0.0.1",
                        Map.of()));
                assertFalse(response.isStop());
                assertEquals("ok", response.setHeaders().get("X-Drip"));
                assertNull(response.rewriteUri());
            }
            serverThread.join(2_000);
        }
    }

    @Test
    void precompiledConfDirectFrameEncodingMatchesJsonSchemaAndMergesDuplicateHeaders() throws Exception {
        byte[] confPrefix = ExtPluginProtocol.precompileConfPrefix(List.of(
                new ExtPluginConf("py-tag", Map.of("tag", "v\"1\\test", "nested", Map.of("k", "中文🚀")))));
        HttpHeaders httpHeaders = new DefaultHttpHeaders();
        httpHeaders.add("Host", "api.example.com");
        httpHeaders.add("X-Trace", "hop-1");
        httpHeaders.add("X-Trace", "hop-2");
        httpHeaders.add("X-Quote", "a\"b\\c\td");

        ByteBuffer frame = ExtPluginProtocol.encodeRequestFrame(
                confPrefix,
                "POST",
                "/api/v1/中文",
                "/api/v1/中文?q=a\"b",
                "10.0.0.9",
                httpHeaders);

        ExtPluginProtocol.FrameHeader header = ExtPluginProtocol.decodeHeader(
                frame.slice(0, ExtPluginProtocol.HEADER_BYTES));
        assertEquals(ExtPluginProtocol.TYPE_REQ_CALL, header.type());
        assertEquals(frame.remaining() - ExtPluginProtocol.HEADER_BYTES, header.payloadLength());

        byte[] payload = new byte[header.payloadLength()];
        frame.position(ExtPluginProtocol.HEADER_BYTES);
        frame.get(payload);

        JsonNode root = new ObjectMapper().readTree(payload);
        assertEquals("py-tag", root.get("conf").get(0).get("name").asText());
        assertEquals("v\"1\\test", root.get("conf").get(0).get("value").get("tag").asText());
        assertEquals("中文🚀", root.get("conf").get(0).get("value").get("nested").get("k").asText());
        assertEquals("POST", root.get("method").asText());
        assertEquals("/api/v1/中文", root.get("path").asText());
        assertEquals("/api/v1/中文?q=a\"b", root.get("uri").asText());
        assertEquals("10.0.0.9", root.get("clientIp").asText());
        assertEquals("api.example.com", root.get("headers").get("Host").asText());
        assertEquals("hop-1, hop-2", root.get("headers").get("X-Trace").asText());
        assertEquals("a\"b\\c\td", root.get("headers").get("X-Quote").asText());
    }

    @Test
    void streamingResponseDecoderHandlesOutOfOrderFieldsAndLargeFrames() throws Exception {
        // 字段顺序任意（action 在最后）且包含未知扩展字段时流式解码器必须 100% 兼容
        String outOfOrder = """
                {
                  "setHeaders": {"X-One": "1", "X-Two": "2"},
                  "removeHeaders": ["X-Old"],
                  "extraUnknown": {"nested": [1, 2, 3]},
                  "action": "CONTINUE"
                }
                """;
        ExtPluginResponse decoded = ExtPluginProtocol.decodeResponse(outOfOrder.getBytes(StandardCharsets.UTF_8));
        assertFalse(decoded.isStop());
        assertEquals(Map.of("X-One", "1", "X-Two", "2"), decoded.setHeaders());
        assertEquals(List.of("X-Old"), decoded.removeHeaders());

        // ERROR 帧解析优先取 message，回退 error 与纯文本
        assertEquals("boom", ExtPluginProtocol.decodeErrorMessage("{\"error\":\"e\",\"message\":\"boom\"}"
                .getBytes(StandardCharsets.UTF_8)));
        assertEquals("fallback-err", ExtPluginProtocol.decodeErrorMessage("{\"error\":\"fallback-err\"}"
                .getBytes(StandardCharsets.UTF_8)));
        assertEquals("plain-text-error", ExtPluginProtocol.decodeErrorMessage("plain-text-error"
                .getBytes(StandardCharsets.UTF_8)));

        // > 4KiB 响应载荷经连接池大帧路径完整重装与连接复用
        String largeVal = "v".repeat(6_000);
        byte[] largeRespJson = ("{\"action\":\"continue\",\"setHeaders\":{\"X-Large\":\"" + largeVal + "\"}}")
                .getBytes(StandardCharsets.UTF_8);
        ByteBuffer largeFrameBuf = ExtPluginProtocol.encodeFrame(ExtPluginProtocol.TYPE_RESP_CALL, largeRespJson);
        byte[] largeFrame = new byte[largeFrameBuf.remaining()];
        largeFrameBuf.get(largeFrame);

        byte[] smallRespJson = "{\"action\":\"continue\",\"setHeaders\":{\"X-Small\":\"ok\"}}"
                .getBytes(StandardCharsets.UTF_8);
        ByteBuffer smallFrameBuf = ExtPluginProtocol.encodeFrame(ExtPluginProtocol.TYPE_RESP_CALL, smallRespJson);
        byte[] smallFrame = new byte[smallFrameBuf.remaining()];
        smallFrameBuf.get(smallFrame);

        try (ServerSocket server = new ServerSocket(0, 8, InetAddress.getLoopbackAddress())) {
            Thread serverThread = new Thread(() -> {
                try (Socket client = server.accept()) {
                    InputStream in = client.getInputStream();
                    OutputStream out = client.getOutputStream();
                    for (byte[] reply : List.of(largeFrame, smallFrame)) {
                        byte[] reqHeader = in.readNBytes(ExtPluginProtocol.HEADER_BYTES);
                        int len = ByteBuffer.wrap(reqHeader).order(ByteOrder.BIG_ENDIAN).getInt(6);
                        in.readNBytes(len);
                        out.write(reply);
                        out.flush();
                    }
                } catch (Exception ignored) {
                    // 测试结束
                }
            });
            serverThread.setDaemon(true);
            serverThread.start();

            ExtPluginEndpoint endpoint = ExtPluginEndpoint.parse("tcp://127.0.0.1:" + server.getLocalPort());
            try (ExtPluginClient client = new ExtPluginClient(endpoint, 2_000, 1)) {
                ExtPluginRequest req = new ExtPluginRequest(
                        List.of(new ExtPluginConf("large", Map.of())),
                        "GET", "/large", "/large", "127.0.0.1", Map.of());
                ExtPluginResponse r1 = client.call(req);
                assertEquals(largeVal, r1.setHeaders().get("X-Large"));

                ExtPluginResponse r2 = client.call(req);
                assertEquals("ok", r2.setHeaders().get("X-Small"));
                assertEquals(1, client.transportPool().totalCreatedConnections());
            }
            serverThread.join(2_000);
        }
    }

    private static ByteBuffer rawHeader(int b0, int b1, int b2, int b3, int version, int type, int length) {
        ByteBuffer buf = ByteBuffer.allocate(ExtPluginProtocol.HEADER_BYTES).order(ByteOrder.BIG_ENDIAN);
        buf.put((byte) b0);
        buf.put((byte) b1);
        buf.put((byte) b2);
        buf.put((byte) b3);
        buf.put((byte) version);
        buf.put((byte) type);
        buf.putInt(length);
        buf.flip();
        return buf;
    }
}
