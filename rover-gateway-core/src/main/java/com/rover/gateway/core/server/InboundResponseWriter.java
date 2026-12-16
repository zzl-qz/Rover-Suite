package com.rover.gateway.core.server;

import com.rover.common.constants.HttpConstants;
import io.netty.buffer.Unpooled;
import io.netty.channel.ChannelFutureListener;
import io.netty.channel.ChannelHandlerContext;
import io.netty.handler.codec.http.DefaultFullHttpRequest;
import io.netty.handler.codec.http.DefaultFullHttpResponse;
import io.netty.handler.codec.http.FullHttpRequest;
import io.netty.handler.codec.http.FullHttpResponse;
import io.netty.handler.codec.http.HttpHeaderNames;
import io.netty.handler.codec.http.HttpRequest;
import io.netty.handler.codec.http.HttpResponseStatus;
import io.netty.handler.codec.http.HttpVersion;
import java.nio.charset.StandardCharsets;

/** 入站纯文本响应写出与请求包装工具。 */
final class InboundResponseWriter {

    private InboundResponseWriter() {
    }

    /** 业务路由必须留原始转义，别用 QueryStringDecoder 先解码。 */
    static String rawPath(String uri) {
        if (uri == null || uri.isEmpty()) {
            return "/";
        }
        int end = uri.length();
        int query = uri.indexOf('?');
        if (query >= 0) {
            end = query;
        }
        int hash = uri.indexOf('#');
        if (hash >= 0 && hash < end) {
            end = hash;
        }
        String path = uri.substring(0, end);
        return path.isEmpty() ? "/" : path;
    }

    /** 把请求 body 和 header 封装成一个 FullHttpRequest。 */
    static FullHttpRequest toFull(HttpRequest headers, byte[] body) {
        DefaultFullHttpRequest full = new DefaultFullHttpRequest(
                headers.protocolVersion(),
                headers.method(),
                headers.uri(),
                body.length == 0 ? Unpooled.EMPTY_BUFFER : Unpooled.wrappedBuffer(body));
        full.headers().set(headers.headers());
        return full;
    }

    static void writeText(ChannelHandlerContext ctx, HttpResponseStatus status, String responseBody) {
        writeText(ctx, status, responseBody, false, null);
    }

    static void writeText(
            ChannelHandlerContext ctx,
            HttpResponseStatus status,
            String responseBody,
            boolean closeConnection) {
        writeText(ctx, status, responseBody, closeConnection, null);
    }

    static void writeText(
            ChannelHandlerContext ctx,
            HttpResponseStatus status,
            String responseBody,
            boolean closeConnection,
            String rejectReason) {
        byte[] body = responseBody.getBytes(StandardCharsets.UTF_8);
        FullHttpResponse response = new DefaultFullHttpResponse(
                HttpVersion.HTTP_1_1,
                status,
                Unpooled.wrappedBuffer(body));
        response.headers().set(HttpHeaderNames.CONTENT_TYPE, HttpConstants.MEDIA_TYPE_TEXT_UTF8);
        response.headers().setInt(HttpHeaderNames.CONTENT_LENGTH, body.length);
        if (rejectReason != null && !rejectReason.isBlank()) {
            response.headers().set(HttpConstants.REJECT_REASON_HEADER, rejectReason);
        }
        if (closeConnection) {
            response.headers().set(HttpHeaderNames.CONNECTION, "close");
            ctx.writeAndFlush(response).addListener(ChannelFutureListener.CLOSE);
        } else {
            ctx.writeAndFlush(response);
        }
    }
}
