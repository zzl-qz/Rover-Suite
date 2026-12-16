package com.rover.gateway.core.proxy;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.netty.buffer.Unpooled;
import io.netty.channel.embedded.EmbeddedChannel;
import io.netty.handler.codec.http.DefaultFullHttpRequest;
import io.netty.handler.codec.http.DefaultHttpContent;
import io.netty.handler.codec.http.DefaultHttpRequest;
import io.netty.handler.codec.http.DefaultLastHttpContent;
import io.netty.handler.codec.http.HttpHeaderNames;
import io.netty.handler.codec.http.HttpHeaderValues;
import io.netty.handler.codec.http.HttpMethod;
import io.netty.handler.codec.http.HttpVersion;
import io.netty.handler.codec.http.LastHttpContent;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;

/**
 * 目标 URL 快速解析、单步空体出站请求构建与 {@link InboundBodyPipe} 空体快速路径测试。
 */
class OutboundFastPathTest {

    @Test
    void parsedTargetMatchesUriSemanticsAcrossStandardAndEdgeUrls() {
        String[] validUrls = {
                "http://127.0.0.1:8081/api/v1/orders?page=1&size=20",
                "https://backend.svc.local:8443/users/42",
                "http://example.com",
                "https://example.com?foo=bar",
                "http://example.com:80/default-port",
                "https://example.com:443/https-default",
                "HTTP://Example.COM:8080/upper",
                "http://[::1]:8080/ipv6?k=v",
                "http://example.com/a%20b/c#ignored-fragment",
                "http://user:pass@example.com:9000/auth"
        };
        for (String url : validUrls) {
            ParsedTarget parsed = ParsedTarget.parse(url);
            URI uri = URI.create(url);
            boolean expectedTls = "https".equalsIgnoreCase(uri.getScheme());
            int expectedPort = uri.getPort() > 0 ? uri.getPort() : (expectedTls ? 443 : 80);
            assertEquals(uri.getHost(), parsed.host(), url);
            assertEquals(expectedPort, parsed.port(), url);
            assertEquals(expectedTls, parsed.tls(), url);
            assertEquals(ProxyHeaderSupport.requestUri(uri), parsed.requestUri(), url);
            assertEquals(ProxyHeaderSupport.hostHeader(uri.getHost(), expectedPort), parsed.hostHeader(), url);
        }
    }

    @Test
    void parsedTargetRejectsInvalidUrlsIdenticallyToUri() {
        String[] invalidUrls = {
                "",
                "   ",
                "ftp://example.com/file",
                "http:///missing-host",
                "http://999.999.999.999:8080/bad-ipv4",
                "http://bad_host:8080/underscore",
                "http://foo.123:8080/numeric-tld",
                "http://-bad.example.com/dash",
                "http://example.com:99999999999/overflow-port",
                "http://example.com/has space"
        };
        for (String url : invalidUrls) {
            assertThrows(IllegalArgumentException.class, () -> ParsedTarget.parse(url), url);
        }
        assertThrows(NullPointerException.class, () -> ParsedTarget.parse(null));
    }

    @Test
    void buildEmptyOutboundRequestMatchesBuildOutboundRequestHeaders() {
        EmbeddedChannel channel = new EmbeddedChannel();
        try {
            channel.pipeline().addLast("dummy", new io.netty.channel.ChannelInboundHandlerAdapter());
            DefaultHttpRequest inbound = new DefaultHttpRequest(HttpVersion.HTTP_1_1, HttpMethod.GET, "/items?a=1");
            inbound.headers().set(HttpHeaderNames.HOST, "gateway.local:8080");
            inbound.headers().set(HttpHeaderNames.CONNECTION, HttpHeaderValues.CLOSE);
            inbound.headers().set("X-Custom", "value-1");
            inbound.headers().set("X-Request-Id", "req-fast-1");

            String targetUrl = "http://127.0.0.1:9090/items?a=1";
            ParsedTarget target = ParsedTarget.parse(targetUrl);
            URI uri = URI.create(targetUrl);

            assertTrue(ProxyHeaderSupport.isEmptyBodyRequest(inbound));

            DefaultHttpRequest standard = ProxyHeaderSupport.buildOutboundRequest(
                    channel.pipeline().context("dummy"), inbound, uri, 9090, null);
            DefaultFullHttpRequest singleStep = ProxyHeaderSupport.buildEmptyOutboundRequest(
                    channel.pipeline().context("dummy"), inbound, target, null);

            assertEquals(standard.method(), singleStep.method());
            assertEquals(standard.uri(), singleStep.uri());
            assertEquals(0, singleStep.content().readableBytes());
            assertEquals("127.0.0.1:9090", singleStep.headers().get(HttpHeaderNames.HOST));
            assertEquals("0", singleStep.headers().get(HttpHeaderNames.CONTENT_LENGTH));
            assertEquals("value-1", singleStep.headers().get("X-Custom"));
            assertEquals("req-fast-1", singleStep.headers().get("X-Request-Id"));
            assertEquals("gateway.local:8080", singleStep.headers().get("X-Forwarded-Host"));
            List<String> standardEntries = standard.headers().entries().stream()
                    .map(e -> e.getKey() + "=" + e.getValue())
                    .toList();
            List<String> singleStepEntries = singleStep.headers().entries().stream()
                    .map(e -> e.getKey() + "=" + e.getValue())
                    .toList();
            assertEquals(standardEntries, singleStepEntries);
            singleStep.release();

            DefaultHttpRequest chunked = new DefaultHttpRequest(HttpVersion.HTTP_1_1, HttpMethod.POST, "/upload");
            chunked.headers().set(HttpHeaderNames.TRANSFER_ENCODING, HttpHeaderValues.CHUNKED);
            assertFalse(ProxyHeaderSupport.isEmptyBodyRequest(chunked));

            DefaultHttpRequest nonEmpty = new DefaultHttpRequest(HttpVersion.HTTP_1_1, HttpMethod.POST, "/upload");
            nonEmpty.headers().setInt(HttpHeaderNames.CONTENT_LENGTH, 12);
            assertFalse(ProxyHeaderSupport.isEmptyBodyRequest(nonEmpty));
        } finally {
            channel.finishAndReleaseAll();
        }
    }

    @Test
    void inboundBodyPipeEmptyFastPathPreservesAbortReplayAndStreamingSemantics() throws Exception {
        // 1. Pre-completed empty pipe: replayable before attachDiscard, not replayable after, abort still fires.
        InboundBodyPipe emptyPipe = InboundBodyPipe.empty(1024);
        assertTrue(emptyPipe.canReplay());
        assertFalse(emptyPipe.isAborted());
        assertFalse(emptyPipe.overflowed());
        assertArrayEquals(new byte[0], emptyPipe.collectBytes().get(1, TimeUnit.SECONDS));

        AtomicInteger abortCount = new AtomicInteger();
        emptyPipe.whenAborted(abortCount::incrementAndGet);
        emptyPipe.attachDiscard();
        assertFalse(emptyPipe.canReplay());
        assertEquals(0, abortCount.get());
        emptyPipe.abort();
        emptyPipe.abort();
        assertTrue(emptyPipe.isAborted());
        assertEquals(1, abortCount.get());

        // 2. Empty pipe attached to real sink (e.g. HTTP/2) must deliver EMPTY_LAST_CONTENT once.
        InboundBodyPipe h2Empty = InboundBodyPipe.empty(1024);
        List<LastHttpContent> receivedLast = new ArrayList<>();
        h2Empty.attach(chunk -> {
            assertTrue(chunk instanceof LastHttpContent);
            receivedLast.add((LastHttpContent) chunk);
            chunk.release();
        });
        assertEquals(1, receivedLast.size());

        // 3. Trailing headers on zero-byte LastHttpContent (gRPC) must NOT be discarded by empty fast path.
        InboundBodyPipe grpcPipe = new InboundBodyPipe(1024);
        DefaultLastHttpContent withTrailers = new DefaultLastHttpContent(Unpooled.EMPTY_BUFFER);
        withTrailers.trailingHeaders().set("grpc-status", "0");
        assertTrue(grpcPipe.offer(withTrailers));
        List<String> trailers = new ArrayList<>();
        grpcPipe.attach(chunk -> {
            if (chunk instanceof LastHttpContent last) {
                trailers.add(last.trailingHeaders().get("grpc-status"));
            }
            chunk.release();
        });
        assertEquals(List.of("0"), trailers);

        // 4. Streaming overflow (413) triggers abort callback and marks overflowed.
        InboundBodyPipe limited = new InboundBodyPipe(4);
        AtomicInteger overflowAborts = new AtomicInteger();
        limited.whenAborted(overflowAborts::incrementAndGet);
        assertTrue(limited.offer(new DefaultHttpContent(Unpooled.copiedBuffer("abc", StandardCharsets.UTF_8))));
        assertFalse(limited.offer(new DefaultHttpContent(Unpooled.copiedBuffer("de", StandardCharsets.UTF_8))));
        assertTrue(limited.overflowed());
        assertTrue(limited.isAborted());
        assertFalse(limited.canReplay());
        assertEquals(1, overflowAborts.get());

        // 5. Non-empty fromFull collects exact bytes.
        DefaultFullHttpRequest fullReq = new DefaultFullHttpRequest(
                HttpVersion.HTTP_1_1,
                HttpMethod.POST,
                "/echo",
                Unpooled.copiedBuffer("hello", StandardCharsets.UTF_8));
        try {
            InboundBodyPipe fullPipe = InboundBodyPipe.fromFull(fullReq, 1024);
            assertArrayEquals("hello".getBytes(StandardCharsets.UTF_8),
                    fullPipe.collectBytes().get(1, TimeUnit.SECONDS));
            assertNull(fullReq.headers().get(HttpHeaderNames.TRANSFER_ENCODING));
        } finally {
            fullReq.release();
        }
    }
}
