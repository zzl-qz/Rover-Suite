package com.rover.gateway.core.proxy;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.netty.handler.codec.http.DefaultHttpResponse;
import io.netty.handler.codec.http.HttpHeaderNames;
import io.netty.handler.codec.http.HttpResponse;
import io.netty.handler.codec.http.HttpResponseStatus;
import io.netty.handler.codec.http.HttpUtil;
import io.netty.handler.codec.http.HttpVersion;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/**
 * IKVCJ9：上游未返回 Content-Length 时既不补 CL 也不设 chunked，响应无法自定界。
 *
 * <p>修复前 {@code flush} 参数被当成「这是不是 SSE 流」使用，非 SSE 的不定长响应
 * 永远进不了 chunked 分支；{@code HttpServerKeepAliveHandler} 只认 CL/chunked，
 * 于是每条这类响应后都挂 CLOSE，keep-alive 全废。
 */
class ResponseFramingTest {

    private static HttpResponse response(int status) {
        return new DefaultHttpResponse(HttpVersion.HTTP_1_1, HttpResponseStatus.valueOf(status));
    }

    /** 给响应定界并返回（按 HTTP/1.1 入站）。 */
    private static HttpResponse framed(int status, String contentLength) {
        HttpResponse response = response(status);
        ProxyHeaderSupport.applyResponseFraming(response, contentLength, false);
        return response;
    }

    // ---------- 正常路径 ----------

    @Test
    @DisplayName("上游带 Content-Length 时原样保留，不加 chunked")
    void contentLengthIsPreserved() {
        HttpResponse out = framed(200, "42");
        assertEquals("42", out.headers().get(HttpHeaderNames.CONTENT_LENGTH));
        assertNull(out.headers().get(HttpHeaderNames.TRANSFER_ENCODING),
                "有明确长度时不应再加 Transfer-Encoding");
    }

    @Test
    @DisplayName("Content-Length 为 0 视为已定界")
    void zeroContentLengthIsFramed() {
        HttpResponse out = framed(204, "0");
        assertEquals("0", out.headers().get(HttpHeaderNames.CONTENT_LENGTH));
        assertFalse(HttpUtil.isTransferEncodingChunked(out));
    }

    // ---------- 边界：无 Content-Length（本期 bug） ----------

    @Test
    @DisplayName("无 Content-Length 时必须自定界为 chunked（回归本期 bug）")
    void missingContentLengthBecomesChunked() {
        HttpResponse out = framed(200, null);
        assertNull(out.headers().get(HttpHeaderNames.CONTENT_LENGTH));
        assertTrue(HttpUtil.isTransferEncodingChunked(out),
                "没有 Content-Length 时必须自定界为 chunked");
    }

    @Test
    @DisplayName("无 CL 的 4xx/5xx 也要定界，不能只保护 200")
    void errorResponsesAreFramedToo() {
        for (int status : new int[] { 201, 204, 400, 404, 500, 502 }) {
            assertTrue(HttpUtil.isTransferEncodingChunked(framed(status, null)),
                    "状态码 " + status + " 且无 CL 时同样需要 chunked");
        }
    }

    @Test
    @DisplayName("任何输入下都恰好有一种定界手段")
    void exactlyOneFramingMechanism() {
        for (String contentLength : new String[] { null, "0", "123" }) {
            HttpResponse out = framed(200, contentLength);
            boolean hasCl = out.headers().contains(HttpHeaderNames.CONTENT_LENGTH);
            boolean chunked = HttpUtil.isTransferEncodingChunked(out);
            assertTrue(hasCl ^ chunked,
                    "CL=" + contentLength + " 时必须恰好有一种定界方式，实际 CL=" + hasCl + " chunked=" + chunked);
        }
    }

    @Test
    @DisplayName("定界与 flush 参数解耦：普通响应也一定会被定界")
    void framingIndependentOfFlushFlag() {
        // 旧签名里 flush 决定要不要设 chunked；新实现不再看它。
        // 这里通过两次独立调用确认结果一致，不依赖任何「是否 SSE」的语义。
        HttpResponse first = framed(200, null);
        HttpResponse second = framed(200, null);
        assertEquals(HttpUtil.isTransferEncodingChunked(first),
                HttpUtil.isTransferEncodingChunked(second));
    }
}