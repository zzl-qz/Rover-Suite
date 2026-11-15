package com.rover.gateway.core.proxy;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.netty.handler.codec.http.DefaultHttpRequest;
import io.netty.handler.codec.http.DefaultFullHttpRequest;
import io.netty.handler.codec.http.HttpHeaderNames;
import io.netty.handler.codec.http.HttpMethod;
import io.netty.handler.codec.http.HttpVersion;
import io.netty.buffer.Unpooled;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/**
 * 升级握手的判定规则：哪些请求会被当成 WebSocket 升级。
 *
 * <p>正反两个方向都要覆盖：漏判会让升级请求走普通 HTTP 转发并卡住；
 * 误判会把普通请求塞进 WebSocket 通道。
 */
class WebSocketUpgradeDetectionTest {

    private static DefaultHttpRequest upgrade(String upgrade, String connection) {
        DefaultHttpRequest request = new DefaultHttpRequest(HttpVersion.HTTP_1_1, HttpMethod.GET, "/ws");
        if (upgrade != null) {
            request.headers().set(HttpHeaderNames.UPGRADE, upgrade);
        }
        if (connection != null) {
            request.headers().set(HttpHeaderNames.CONNECTION, connection);
        }
        return request;
    }

    // ---------- 正常路径 ----------

    @Test
    @DisplayName("标准升级请求被识别")
    void standardUpgradeIsDetected() {
        assertTrue(WebSocketProxyClient.isWebSocketRequest(upgrade("websocket", "Upgrade")));
    }

    @Test
    @DisplayName("Connection 里混着其他 token 也能识别")
    void connectionWithExtraTokensIsDetected() {
        assertTrue(WebSocketProxyClient.isWebSocketRequest(upgrade("websocket", "keep-alive, Upgrade")));
        assertTrue(WebSocketProxyClient.isWebSocketRequest(upgrade("websocket", "Upgrade, keep-alive")));
    }

    @Test
    @DisplayName("大小写不敏感")
    void detectionIsCaseInsensitive() {
        assertTrue(WebSocketProxyClient.isWebSocketRequest(upgrade("WebSocket", "UPGRADE")));
        assertTrue(WebSocketProxyClient.isWebSocketRequest(upgrade("WEBSOCKET", "upgrade")));
    }

    @Test
    @DisplayName("Connection 多个 token 的不同写法都能识别")
    void surroundingWhitespaceIsTolerated() {
        // Netty 会校验 header 值，所以这里只用合法写法覆盖 token 组合
        assertTrue(WebSocketProxyClient.isWebSocketRequest(upgrade("websocket", "keep-alive,Upgrade")));
        assertTrue(WebSocketProxyClient.isWebSocketRequest(upgrade("websocket", "Upgrade,keep-alive")));
        assertTrue(WebSocketProxyClient.isWebSocketRequest(upgrade("websocket", "keep-alive, Upgrade, gzip")));
    }

    @Test
    @DisplayName("FullHttpRequest 同样能被识别")
    void fullRequestIsDetected() {
        DefaultFullHttpRequest request = new DefaultFullHttpRequest(
                HttpVersion.HTTP_1_1, HttpMethod.GET, "/ws", Unpooled.EMPTY_BUFFER);
        request.headers().set(HttpHeaderNames.UPGRADE, "websocket");
        request.headers().set(HttpHeaderNames.CONNECTION, "Upgrade");
        assertTrue(WebSocketProxyClient.isWebSocketRequest(request));
    }

    // ---------- 边界：缺失或错误 ----------

    @Test
    @DisplayName("缺少 Upgrade 头不算升级")
    void missingUpgradeHeaderIsNotDetected() {
        assertFalse(WebSocketProxyClient.isWebSocketRequest(upgrade(null, "Upgrade")));
    }

    @Test
    @DisplayName("缺少 Connection: Upgrade 不算升级")
    void missingConnectionUpgradeTokenIsNotDetected() {
        assertFalse(WebSocketProxyClient.isWebSocketRequest(upgrade("websocket", null)));
        assertFalse(WebSocketProxyClient.isWebSocketRequest(upgrade("websocket", "keep-alive")));
    }

    @Test
    @DisplayName("Upgrade 是别的协议时不算 WebSocket")
    void otherUpgradeProtocolIsNotDetected() {
        assertFalse(WebSocketProxyClient.isWebSocketRequest(upgrade("h2c", "Upgrade")));
        assertFalse(WebSocketProxyClient.isWebSocketRequest(upgrade("HTTP/2.0", "Upgrade")));
    }

    @Test
    @DisplayName("null 请求不抛异常")
    void nullRequestIsNotDetected() {
        assertFalse(WebSocketProxyClient.isWebSocketRequest(null));
    }

    @Test
    @DisplayName("普通 GET/POST 不被误判")
    void plainRequestsAreNotDetected() {
        DefaultHttpRequest get = new DefaultHttpRequest(HttpVersion.HTTP_1_1, HttpMethod.GET, "/api/order");
        get.headers().set(HttpHeaderNames.CONNECTION, "keep-alive");
        assertFalse(WebSocketProxyClient.isWebSocketRequest(get));

        DefaultHttpRequest post = new DefaultHttpRequest(HttpVersion.HTTP_1_1, HttpMethod.POST, "/api/order");
        post.headers().set(HttpHeaderNames.UPGRADE, "websocket");
        // 缺 Connection: Upgrade，不能算升级
        assertFalse(WebSocketProxyClient.isWebSocketRequest(post));
    }
}