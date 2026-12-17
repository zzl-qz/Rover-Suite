package com.rover.gateway.core.plugin.builtin;

import com.rover.common.util.Checks;
import io.netty.buffer.ByteBuf;
import io.netty.buffer.Unpooled;
import io.netty.channel.ChannelHandlerContext;
import io.netty.channel.ChannelOutboundHandlerAdapter;
import io.netty.channel.ChannelPromise;
import io.netty.handler.codec.http.DefaultFullHttpResponse;
import io.netty.handler.codec.http.DefaultHttpContent;
import io.netty.handler.codec.http.DefaultLastHttpContent;
import io.netty.handler.codec.http.EmptyHttpHeaders;
import io.netty.handler.codec.http.FullHttpResponse;
import io.netty.handler.codec.http.HttpContent;
import io.netty.handler.codec.http.HttpHeaderNames;
import io.netty.handler.codec.http.HttpHeaderValues;
import io.netty.handler.codec.http.HttpHeaders;
import io.netty.handler.codec.http.HttpResponse;
import io.netty.handler.codec.http.HttpResponseStatus;
import io.netty.handler.codec.http.HttpUtil;
import io.netty.handler.codec.http.LastHttpContent;
import io.netty.handler.codec.http2.Http2StreamChannel;
import io.netty.util.AsciiString;
import java.nio.ByteBuffer;
import java.util.List;
import java.util.Locale;
import java.util.NoSuchElementException;
import java.util.zip.CRC32;
import java.util.zip.Deflater;

/**
 * 一次性请求级流式透明响应压缩处理器（Netty {@link ChannelOutboundHandlerAdapter}）。
 *
 * <p>生命周期严格绑定单笔 HTTP 响应：
 * <ul>
 *   <li>拦截上游写回客户端的 {@link FullHttpResponse} 或 {@link HttpResponse} + {@link HttpContent} 帧；</li>
 *   <li>单帧 {@link FullHttpResponse} 一步压缩并更新精确 {@code Content-Length}；</li>
 *   <li>流式响应逐块压缩写入池化 {@link ByteBuf}，HTTP/1.1 自动切换 {@code Transfer-Encoding: chunked}，
 *       HTTP/2 保持无 {@code Transfer-Encoding} 原生流帧，零全量缓冲；</li>
 *   <li>对 1xx/204/304、HEAD、已有 {@code Content-Encoding}、{@code Cache-Control: no-transform}、
 *       SSE（{@code text/event-stream}）、非白名单 {@code Content-Type} 或已知 {@code Content-Length < minLength}
 *       严格透传并在首个响应头判定后立即自摘除；</li>
 *   <li>完成 {@link LastHttpContent} 写出或连接关闭时立即释放 {@link Deflater} 本地内存并自摘除，
 *       保证 Keep-Alive 连续请求零串包、零内存泄漏。</li>
 * </ul>
 */
public final class StreamingResponseCompressor extends ChannelOutboundHandlerAdapter {

    /** 管线中注册的固定处理器名称，确保同一连接同一时刻仅挂载一个请求级压缩器。 */
    public static final String HANDLER_NAME = "rover-response-compressor";

    private static final int STATUS_INFO_MIN = 100;
    private static final int STATUS_INFO_MAX_EXCLUSIVE = 200;
    private static final int STATUS_NO_CONTENT = HttpResponseStatus.NO_CONTENT.code();
    private static final int STATUS_NOT_MODIFIED = HttpResponseStatus.NOT_MODIFIED.code();
    private static final String SSE_MEDIA_TYPE = "text/event-stream";
    private static final String NO_TRANSFORM_DIRECTIVE = "no-transform";
    private static final AsciiString VARY_ACCEPT_ENCODING = AsciiString.cached("Accept-Encoding");
    private static final int SCRATCH_BUFFER_SIZE = 4096;
    private static final int INITIAL_OUT_BUFFER_MIN = 128;
    private static final int GZIP_HEADER_AND_TRAILER_BYTES = 18;

    /** RFC 1952 标准 10 字节 GZIP 文件头（CM=8 deflate, OS=255 unknown）。 */
    private static final byte[] GZIP_HEADER = {
            (byte) 0x1f, (byte) 0x8b,
            (byte) 0x08,
            (byte) 0x00,
            (byte) 0x00, (byte) 0x00, (byte) 0x00, (byte) 0x00,
            (byte) 0x00,
            (byte) 0xff
    };

    /** 支持的响应压缩编码。 */
    public enum Encoding {
        GZIP("gzip", HttpHeaderValues.GZIP),
        DEFLATE("deflate", HttpHeaderValues.DEFLATE);

        private final String token;
        private final AsciiString headerValue;

        Encoding(String token, AsciiString headerValue) {
            this.token = token;
            this.headerValue = headerValue;
        }

        public String token() {
            return token;
        }

        public AsciiString headerValue() {
            return headerValue;
        }

        public static Encoding parse(String raw) {
            if (raw == null || raw.isBlank()) {
                throw new IllegalArgumentException("压缩编码名称不能为空");
            }
            String lower = raw.strip().toLowerCase(Locale.ROOT);
            return switch (lower) {
                case "gzip", "x-gzip" -> GZIP;
                case "deflate" -> DEFLATE;
                default -> throw new IllegalArgumentException(
                        "配置项 'encodings' 仅支持 gzip / deflate: " + raw);
            };
        }
    }

    /** 预编译的 Content-Type 匹配规则。 */
    static final class ContentTypeMatcher {

        private final String[] exactTypes;
        private final String[] prefixTypes;
        private final boolean matchAll;

        ContentTypeMatcher(List<String> patterns) {
            Checks.isTrue(
                    patterns != null && !patterns.isEmpty(),
                    () -> new IllegalArgumentException("配置项 'contentTypes' 不能为空"));
            java.util.List<String> exact = new java.util.ArrayList<>(patterns.size());
            java.util.List<String> prefix = new java.util.ArrayList<>();
            boolean all = false;
            for (String raw : patterns) {
                String normalized = Checks.isNotBlank(
                        raw,
                        () -> new IllegalArgumentException("配置项 'contentTypes' 不能包含空白项"))
                        .toLowerCase(Locale.ROOT);
                int semi = normalized.indexOf(';');
                if (semi >= 0) {
                    normalized = normalized.substring(0, semi).strip();
                }
                Checks.isTrue(
                        normalized.contains("/"),
                        () -> new IllegalArgumentException("配置项 'contentTypes' 包含非法 MIME 类型: " + raw));
                if ("*/*".equals(normalized)) {
                    all = true;
                } else if (normalized.endsWith("/*")) {
                    prefix.add(normalized.substring(0, normalized.length() - 1));
                } else {
                    exact.add(normalized);
                }
            }
            this.exactTypes = exact.toArray(new String[0]);
            this.prefixTypes = prefix.toArray(new String[0]);
            this.matchAll = all;
        }

        boolean matches(String contentTypeHeader) {
            if (contentTypeHeader == null || contentTypeHeader.isBlank()) {
                return false;
            }
            int semicolon = contentTypeHeader.indexOf(';');
            String mediaType = (semicolon < 0
                    ? contentTypeHeader
                    : contentTypeHeader.substring(0, semicolon))
                    .strip()
                    .toLowerCase(Locale.ROOT);
            if (mediaType.isEmpty() || SSE_MEDIA_TYPE.equals(mediaType)) {
                return false;
            }
            if (matchAll) {
                return true;
            }
            for (int i = 0; i < exactTypes.length; i++) {
                if (exactTypes[i].equals(mediaType)) {
                    return true;
                }
            }
            for (int i = 0; i < prefixTypes.length; i++) {
                if (mediaType.startsWith(prefixTypes[i])) {
                    return true;
                }
            }
            return false;
        }
    }

    private enum State {
        WAITING_HEADERS,
        COMPRESSING,
        PASSTHROUGH,
        FINISHED
    }

    private final Encoding encoding;
    private final int level;
    private final int minLength;
    private final ContentTypeMatcher contentTypeMatcher;
    private final boolean headRequest;

    private State state = State.WAITING_HEADERS;
    private boolean removed;
    private Deflater deflater;
    private CRC32 crc32;
    private long uncompressedBytes;
    private boolean gzipHeaderWritten;
    private byte[] scratch;

    StreamingResponseCompressor(
            Encoding encoding,
            int level,
            int minLength,
            ContentTypeMatcher contentTypeMatcher,
            boolean headRequest) {
        this.encoding = Checks.isNotNull(encoding, () -> new IllegalArgumentException("encoding 不能为空"));
        this.level = level;
        this.minLength = minLength;
        this.contentTypeMatcher = Checks.isNotNull(
                contentTypeMatcher, () -> new IllegalArgumentException("contentTypeMatcher 不能为空"));
        this.headRequest = headRequest;
    }

    @Override
    public void write(ChannelHandlerContext ctx, Object msg, ChannelPromise promise) throws Exception {
        if (state == State.FINISHED || state == State.PASSTHROUGH) {
            ctx.write(msg, promise);
            return;
        }

        if (msg instanceof FullHttpResponse fullResponse) {
            handleFullResponse(ctx, fullResponse, promise);
            return;
        }

        if (msg instanceof HttpResponse response) {
            handleStreamingHeaders(ctx, response, promise);
            return;
        }

        if (msg instanceof HttpContent content) {
            handleStreamingContent(ctx, content, promise);
            return;
        }

        ctx.write(msg, promise);
    }

    @Override
    public void handlerRemoved(ChannelHandlerContext ctx) {
        removed = true;
        endDeflater();
    }

    private void handleFullResponse(
            ChannelHandlerContext ctx,
            FullHttpResponse fullResponse,
            ChannelPromise promise) {
        int statusCode = fullResponse.status().code();
        if (isInformational(statusCode)) {
            ctx.write(fullResponse, promise);
            return;
        }

        int bodyLength = fullResponse.content().readableBytes();
        if (!isCompressible(fullResponse, bodyLength)) {
            state = State.FINISHED;
            ctx.write(fullResponse, promise);
            removeSelf(ctx);
            return;
        }

        ByteBuf compressedBuf = compressFullContent(ctx, fullResponse.content());
        FullHttpResponse compressedResponse;
        try {
            HttpHeaders trailingHeaders = fullResponse.trailingHeaders().isEmpty()
                    ? EmptyHttpHeaders.INSTANCE
                    : fullResponse.trailingHeaders().copy();
            compressedResponse = new DefaultFullHttpResponse(
                    fullResponse.protocolVersion(),
                    fullResponse.status(),
                    compressedBuf,
                    fullResponse.headers().copy(),
                    trailingHeaders);
            HttpHeaders headers = compressedResponse.headers();
            headers.set(HttpHeaderNames.CONTENT_ENCODING, encoding.headerValue());
            appendVaryAcceptEncoding(headers);
            headers.remove(HttpHeaderNames.TRANSFER_ENCODING);
            headers.setInt(HttpHeaderNames.CONTENT_LENGTH, compressedBuf.readableBytes());
        } catch (RuntimeException err) {
            compressedBuf.release();
            fullResponse.release();
            state = State.FINISHED;
            removeSelf(ctx);
            throw err;
        }
        fullResponse.release();
        state = State.FINISHED;
        ctx.write(compressedResponse, promise);
        removeSelf(ctx);
    }

    private void handleStreamingHeaders(
            ChannelHandlerContext ctx,
            HttpResponse response,
            ChannelPromise promise) {
        int statusCode = response.status().code();
        if (isInformational(statusCode)) {
            ctx.write(response, promise);
            return;
        }

        long knownLength = HttpUtil.getContentLength(response, -1L);
        if (!isCompressible(response, knownLength)) {
            state = State.PASSTHROUGH;
            ctx.write(response, promise);
            removeSelf(ctx);
            return;
        }

        HttpHeaders headers = response.headers();
        headers.set(HttpHeaderNames.CONTENT_ENCODING, encoding.headerValue());
        appendVaryAcceptEncoding(headers);
        headers.remove(HttpHeaderNames.CONTENT_LENGTH);
        if (!(ctx.channel() instanceof Http2StreamChannel)) {
            headers.set(HttpHeaderNames.TRANSFER_ENCODING, HttpHeaderValues.CHUNKED);
        }

        initDeflater();
        state = State.COMPRESSING;
        ctx.write(response, promise);
    }

    private void handleStreamingContent(
            ChannelHandlerContext ctx,
            HttpContent content,
            ChannelPromise promise) {
        if (state != State.COMPRESSING) {
            ctx.write(content, promise);
            return;
        }

        boolean isLast = content instanceof LastHttpContent;
        if (!isLast) {
            ByteBuf input = content.content();
            if (!input.isReadable()) {
                content.release();
                succeedNonVoid(promise);
                return;
            }
            ByteBuf outBuf = compressStreamingChunk(ctx, input);
            content.release();
            if (!outBuf.isReadable()) {
                outBuf.release();
                succeedNonVoid(promise);
                return;
            }
            ctx.write(new DefaultHttpContent(outBuf), promise);
            return;
        }

        LastHttpContent last = (LastHttpContent) content;
        ByteBuf outBuf;
        HttpHeaders trailers;
        try {
            outBuf = compressStreamingFinal(ctx, last.content());
            trailers = last.trailingHeaders().isEmpty()
                    ? EmptyHttpHeaders.INSTANCE
                    : last.trailingHeaders().copy();
        } finally {
            last.release();
            endDeflater();
        }
        state = State.FINISHED;
        LastHttpContent outLast = new DefaultLastHttpContent(
                outBuf.isReadable() ? outBuf : Unpooled.EMPTY_BUFFER,
                trailers);
        if (!outBuf.isReadable()) {
            outBuf.release();
        }
        ctx.write(outLast, promise);
        removeSelf(ctx);
    }

    private boolean isCompressible(HttpResponse response, long knownContentLength) {
        if (headRequest) {
            return false;
        }
        int statusCode = response.status().code();
        if (isInformational(statusCode) || statusCode == STATUS_NO_CONTENT || statusCode == STATUS_NOT_MODIFIED) {
            return false;
        }
        HttpHeaders headers = response.headers();
        String existingEncoding = headers.get(HttpHeaderNames.CONTENT_ENCODING);
        if (existingEncoding != null && !existingEncoding.isBlank()) {
            return false;
        }
        if (hasNoTransformDirective(headers)) {
            return false;
        }
        String contentType = headers.get(HttpHeaderNames.CONTENT_TYPE);
        if (!contentTypeMatcher.matches(contentType)) {
            return false;
        }
        if (knownContentLength == 0L || (knownContentLength > 0L && knownContentLength < minLength)) {
            return false;
        }
        return true;
    }

    private ByteBuf compressFullContent(ChannelHandlerContext ctx, ByteBuf input) {
        initDeflater();
        int initialCapacity = Math.max(
                INITIAL_OUT_BUFFER_MIN,
                (input.readableBytes() >> 1) + GZIP_HEADER_AND_TRAILER_BYTES);
        ByteBuf out = ctx.alloc().buffer(initialCapacity);
        try {
            writeGzipHeaderIfNeeded(out);
            feedInput(input, out);
            finishDeflaterInto(out);
            return out;
        } catch (RuntimeException err) {
            out.release();
            throw err;
        } finally {
            endDeflater();
        }
    }

    private ByteBuf compressStreamingChunk(ChannelHandlerContext ctx, ByteBuf input) {
        int initialCapacity = Math.max(INITIAL_OUT_BUFFER_MIN, input.readableBytes() >> 1);
        ByteBuf out = ctx.alloc().buffer(initialCapacity);
        try {
            writeGzipHeaderIfNeeded(out);
            feedInput(input, out);
            drainSyncFlush(out);
            return out;
        } catch (RuntimeException err) {
            out.release();
            throw err;
        }
    }

    private ByteBuf compressStreamingFinal(ChannelHandlerContext ctx, ByteBuf input) {
        int initialCapacity = Math.max(
                INITIAL_OUT_BUFFER_MIN,
                (input.readableBytes() >> 1) + GZIP_HEADER_AND_TRAILER_BYTES);
        ByteBuf out = ctx.alloc().buffer(initialCapacity);
        try {
            writeGzipHeaderIfNeeded(out);
            if (input.isReadable()) {
                feedInput(input, out);
            }
            finishDeflaterInto(out);
            return out;
        } catch (RuntimeException err) {
            out.release();
            throw err;
        }
    }

    private void initDeflater() {
        boolean rawDeflate = encoding == Encoding.GZIP;
        this.deflater = new Deflater(level, rawDeflate);
        this.crc32 = rawDeflate ? new CRC32() : null;
        this.uncompressedBytes = 0L;
        this.gzipHeaderWritten = false;
        if (this.scratch == null) {
            this.scratch = new byte[SCRATCH_BUFFER_SIZE];
        }
    }

    private void writeGzipHeaderIfNeeded(ByteBuf out) {
        if (encoding == Encoding.GZIP && !gzipHeaderWritten) {
            out.writeBytes(GZIP_HEADER);
            gzipHeaderWritten = true;
        }
    }

    private void feedInput(ByteBuf input, ByteBuf out) {
        int readable = input.readableBytes();
        if (readable == 0) {
            return;
        }
        uncompressedBytes += readable;
        if (input.hasArray()) {
            byte[] array = input.array();
            int offset = input.arrayOffset() + input.readerIndex();
            if (crc32 != null) {
                crc32.update(array, offset, readable);
            }
            deflater.setInput(array, offset, readable);
            drainNoFlush(out);
            return;
        }
        if (input.nioBufferCount() == 1) {
            ByteBuffer nio = input.nioBuffer();
            if (crc32 != null) {
                crc32.update(nio.duplicate());
            }
            deflater.setInput(nio);
            drainNoFlush(out);
            return;
        }
        for (ByteBuffer nio : input.nioBuffers()) {
            if (!nio.hasRemaining()) {
                continue;
            }
            if (crc32 != null) {
                crc32.update(nio.duplicate());
            }
            deflater.setInput(nio);
            drainNoFlush(out);
        }
    }

    private void drainNoFlush(ByteBuf out) {
        while (!deflater.needsInput()) {
            int produced = deflater.deflate(scratch, 0, scratch.length, Deflater.NO_FLUSH);
            if (produced > 0) {
                out.writeBytes(scratch, 0, produced);
            } else {
                break;
            }
        }
    }

    private void drainSyncFlush(ByteBuf out) {
        while (true) {
            int produced = deflater.deflate(scratch, 0, scratch.length, Deflater.SYNC_FLUSH);
            if (produced > 0) {
                out.writeBytes(scratch, 0, produced);
            }
            // SYNC_FLUSH 在返回字节数小于缓冲长度时说明全部压缩数据与同步块均已吐出，必须立刻停止。
            if (produced < scratch.length) {
                break;
            }
        }
    }

    private void finishDeflaterInto(ByteBuf out) {
        deflater.finish();
        while (!deflater.finished()) {
            int produced = deflater.deflate(scratch, 0, scratch.length);
            if (produced > 0) {
                out.writeBytes(scratch, 0, produced);
            } else {
                break;
            }
        }
        if (encoding == Encoding.GZIP) {
            int crcValue = (int) crc32.getValue();
            int isize = (int) uncompressedBytes;
            out.writeIntLE(crcValue);
            out.writeIntLE(isize);
        }
    }

    private void endDeflater() {
        Deflater current = this.deflater;
        this.deflater = null;
        this.crc32 = null;
        if (current != null) {
            current.end();
        }
    }

    private void removeSelf(ChannelHandlerContext ctx) {
        if (removed) {
            return;
        }
        removed = true;
        try {
            if (ctx.pipeline().context(this) != null) {
                ctx.pipeline().remove(this);
            }
        } catch (NoSuchElementException ignored) {
            // 通道已关闭或已被并发摘除时忽略。
        }
    }

    private static void succeedNonVoid(ChannelPromise promise) {
        if (promise != null && !promise.isVoid()) {
            promise.trySuccess();
        }
    }

    private static boolean isInformational(int statusCode) {
        return statusCode >= STATUS_INFO_MIN && statusCode < STATUS_INFO_MAX_EXCLUSIVE;
    }

    static boolean hasNoTransformDirective(HttpHeaders headers) {
        List<String> values = headers.getAll(HttpHeaderNames.CACHE_CONTROL);
        if (values == null || values.isEmpty()) {
            return false;
        }
        for (int i = 0; i < values.size(); i++) {
            String headerValue = values.get(i);
            if (headerValue == null || headerValue.isBlank()) {
                continue;
            }
            for (String directive : headerValue.split(",")) {
                String trimmed = directive.strip();
                int eq = trimmed.indexOf('=');
                String name = eq >= 0 ? trimmed.substring(0, eq).strip() : trimmed;
                if (NO_TRANSFORM_DIRECTIVE.equalsIgnoreCase(name)) {
                    return true;
                }
            }
        }
        return false;
    }

    /** 追加 {@code Vary: Accept-Encoding}，保留原有 Vary 项且避免重复叠加。 */
    static void appendVaryAcceptEncoding(HttpHeaders headers) {
        List<String> existing = headers.getAll(HttpHeaderNames.VARY);
        if (existing == null || existing.isEmpty()) {
            headers.set(HttpHeaderNames.VARY, VARY_ACCEPT_ENCODING);
            return;
        }
        StringBuilder merged = new StringBuilder();
        for (int i = 0; i < existing.size(); i++) {
            String value = existing.get(i);
            if (value == null || value.isBlank()) {
                continue;
            }
            for (String token : value.split(",")) {
                String trimmed = token.strip();
                if (trimmed.isEmpty()) {
                    continue;
                }
                if ("*".equals(trimmed) || VARY_ACCEPT_ENCODING.contentEqualsIgnoreCase(trimmed)) {
                    return;
                }
                if (!merged.isEmpty()) {
                    merged.append(", ");
                }
                merged.append(trimmed);
            }
        }
        if (merged.isEmpty()) {
            headers.set(HttpHeaderNames.VARY, VARY_ACCEPT_ENCODING);
        } else {
            merged.append(", Accept-Encoding");
            headers.set(HttpHeaderNames.VARY, merged.toString());
        }
    }
}
