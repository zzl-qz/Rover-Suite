package com.rover.gateway.core.plugin.builtin;

import com.rover.common.json.JsonCodec;
import com.rover.common.spi.filter.FilterChain;
import com.rover.common.spi.filter.RequestContext;
import com.rover.common.spi.plugin.PluginConfigReader;
import com.rover.common.spi.plugin.PluginMetadata;
import com.rover.common.spi.plugin.RoutePlugin;
import com.rover.common.spi.plugin.RoutePluginConstants;
import com.rover.common.spi.plugin.RoutePluginFactory;
import com.rover.common.util.Checks;
import com.rover.gateway.core.filter.GatewayRequestContext;
import io.netty.buffer.ByteBuf;
import io.netty.buffer.Unpooled;
import io.netty.channel.ChannelHandlerContext;
import io.netty.channel.ChannelInboundHandlerAdapter;
import io.netty.channel.ChannelOutboundHandlerAdapter;
import io.netty.channel.ChannelPipeline;
import io.netty.channel.ChannelPromise;
import io.netty.handler.codec.http.DefaultFullHttpResponse;
import io.netty.handler.codec.http.DefaultHttpHeaders;
import io.netty.handler.codec.http.DefaultLastHttpContent;
import io.netty.handler.codec.http.EmptyHttpHeaders;
import io.netty.handler.codec.http.FullHttpRequest;
import io.netty.handler.codec.http.FullHttpResponse;
import io.netty.handler.codec.http.HttpContent;
import io.netty.handler.codec.http.HttpHeaderNames;
import io.netty.handler.codec.http.HttpHeaders;
import io.netty.handler.codec.http.HttpMethod;
import io.netty.handler.codec.http.HttpRequest;
import io.netty.handler.codec.http.HttpResponse;
import io.netty.handler.codec.http.HttpResponseStatus;
import io.netty.handler.codec.http.HttpUtil;
import io.netty.handler.codec.http.HttpVersion;
import io.netty.handler.codec.http.LastHttpContent;
import io.netty.handler.codec.http.QueryStringDecoder;
import io.netty.util.ReferenceCountUtil;
import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.NoSuchElementException;
import java.util.Set;
import java.util.concurrent.CompletableFuture;

/**
 * 内置 HTTP/JSON ↔ gRPC 透明转码插件（{@code grpc-transcode}）：
 * <ul>
 *   <li>请求侧：将入站 HTTP JSON 正文（或 Query 参数拼装成的 JSON）封装为标准 gRPC 5 字节长度前缀帧
 *       {@code [compressed=0, 4B big-endian length, payload]}，重写路径为 {@code /{service}/{method}}、
 *       方法为 {@code POST}，并注入 {@code content-type}、{@code te: trailers} 与可选 {@code grpc-timeout}；</li>
 *   <li>响应侧：在客户端管线挂载一次性解码处理器，剥离 gRPC 5 字节帧头并将 {@code grpc-status} /
 *       {@code grpc-message}（支持 Trailers 与 Trailers-Only 两种格式）准确映射为 HTTP 状态码与 JSON 响应体。</li>
 * </ul>
 */
public final class GrpcTranscodePluginFactory implements RoutePluginFactory {

    public static final String NAME = "grpc-transcode";
    public static final int DEFAULT_PRIORITY = 390;

    public static final String DEFAULT_CONTENT_TYPE = "application/grpc+json";
    public static final int DEFAULT_MAX_BODY_BYTES = 1_048_576;
    public static final int MAX_ALLOWED_BODY_BYTES = 16 * 1024 * 1024;
    public static final String REQ_FRAMER_HANDLER_NAME = "rover-grpc-transcode-req";
    public static final String RESP_DECODER_HANDLER_NAME = "rover-grpc-transcode-resp";
    public static final String ATTR_TRANSCODED_FRAME = "rover.plugin.grpc_transcode.frame";

    static final int GRPC_FRAME_HEADER_BYTES = 5;
    private static final String HEADER_TE = "te";
    private static final String TE_TRAILERS = "trailers";
    private static final String HEADER_GRPC_TIMEOUT = "grpc-timeout";
    private static final String HEADER_GRPC_STATUS = "grpc-status";
    private static final String HEADER_GRPC_MESSAGE = "grpc-message";
    private static final String JSON_CONTENT_TYPE = "application/json; charset=UTF-8";
    private static final byte[] EMPTY_JSON_OBJECT = "{}".getBytes(StandardCharsets.UTF_8);

    private static final Set<String> STRIPPED_GRPC_RESP_HEADERS = Set.of(
            "content-type", "content-length", "transfer-encoding",
            "grpc-status", "grpc-message", "grpc-encoding", "grpc-accept-encoding", "trailer");

    private static final PluginMetadata METADATA = PluginMetadata.of(
            NAME, DEFAULT_PRIORITY,
            "HTTP/JSON 与 gRPC 透明转码插件，自动封装/剥离 5 字节 gRPC 帧头并映射 grpc-status 到 HTTP 状态码",
            RoutePluginConstants.SOURCE_BUILTIN);

    @Override
    public String name() {
        return NAME;
    }

    @Override
    public int defaultPriority() {
        return DEFAULT_PRIORITY;
    }

    @Override
    public PluginMetadata metadata() {
        return METADATA;
    }

    @Override
    public RoutePlugin create(Map<String, Object> config) {
        Map<String, Object> safe = config == null ? Map.of() : config;
        String service = validateIdentifier(PluginConfigReader.requiredString(safe, "service"), "service");
        String method = validateIdentifier(PluginConfigReader.requiredString(safe, "method"), "method");
        Integer timeoutMs = null;
        if (safe.containsKey("timeoutMs") && safe.get("timeoutMs") != null) {
            int parsed = Checks.isPositive(
                    PluginConfigReader.intValue(safe, "timeoutMs", 0),
                    () -> new IllegalArgumentException("配置项 'timeoutMs' 必须大于 0"));
            timeoutMs = parsed;
        }
        String contentType = Checks.isNotBlank(
                PluginConfigReader.string(safe, "contentType", DEFAULT_CONTENT_TYPE),
                () -> new IllegalArgumentException("配置项 'contentType' 不能为空"));
        BuiltinPluginSupport.validateHeaderValue(contentType, "contentType");
        Checks.isTrue(
                contentType.toLowerCase(Locale.ROOT).startsWith("application/grpc"),
                () -> new IllegalArgumentException(
                        "配置项 'contentType' 必须以 'application/grpc' 开头: " + contentType));
        int maxBodyBytes = Checks.inRange(
                PluginConfigReader.intValue(safe, "maxBodyBytes", DEFAULT_MAX_BODY_BYTES),
                1,
                MAX_ALLOWED_BODY_BYTES,
                () -> new IllegalArgumentException(
                        "配置项 'maxBodyBytes' 必须位于 1.." + MAX_ALLOWED_BODY_BYTES + " 之间"));

        String grpcPath = "/" + service + "/" + method;
        return new GrpcTranscodePlugin(grpcPath, timeoutMs, contentType, maxBodyBytes);
    }

    /** 将载荷字节数组封装为标准 gRPC 5 字节长度前缀帧（compressed=0）。 */
    public static byte[] encodeGrpcFrame(byte[] payload) {
        byte[] safe = payload == null ? new byte[0] : payload;
        int len = safe.length;
        byte[] frame = new byte[GRPC_FRAME_HEADER_BYTES + len];
        frame[0] = 0;
        frame[1] = (byte) (len >>> 24);
        frame[2] = (byte) (len >>> 16);
        frame[3] = (byte) (len >>> 8);
        frame[4] = (byte) len;
        if (len > 0) {
            System.arraycopy(safe, 0, frame, GRPC_FRAME_HEADER_BYTES, len);
        }
        return frame;
    }

    /** 剥离标准 gRPC 5 字节长度前缀帧并提取原始载荷；若帧损坏或声明压缩不支持则抛出异常。 */
    public static byte[] decodeGrpcFrame(byte[] framed) {
        if (framed == null || framed.length == 0) {
            return EMPTY_JSON_OBJECT;
        }
        if (framed.length < GRPC_FRAME_HEADER_BYTES) {
            throw new IllegalArgumentException("gRPC 响应帧长度不足 5 字节: " + framed.length);
        }
        int compressed = framed[0] & 0xFF;
        if (compressed != 0) {
            throw new IllegalArgumentException("暂不支持压缩标志为 " + compressed + " 的 gRPC 响应帧");
        }
        int msgLen = ((framed[1] & 0xFF) << 24)
                | ((framed[2] & 0xFF) << 16)
                | ((framed[3] & 0xFF) << 8)
                | (framed[4] & 0xFF);
        if (msgLen < 0 || GRPC_FRAME_HEADER_BYTES + msgLen > framed.length) {
            throw new IllegalArgumentException(
                    "gRPC 响应帧长度越界: declared=" + msgLen + ", actual=" + (framed.length - GRPC_FRAME_HEADER_BYTES));
        }
        byte[] payload = new byte[msgLen];
        System.arraycopy(framed, GRPC_FRAME_HEADER_BYTES, payload, 0, msgLen);
        return payload;
    }

    /** 将标准 gRPC 状态码映射为 HTTP 状态码（0→200, 3→400, 4→504, 5→404, 7→403, 16→401, 其他→502）。 */
    public static int mapGrpcStatusToHttp(int grpcStatus) {
        return switch (grpcStatus) {
            case 0 -> HttpResponseStatus.OK.code();
            case 3 -> HttpResponseStatus.BAD_REQUEST.code();
            case 4 -> HttpResponseStatus.GATEWAY_TIMEOUT.code();
            case 5 -> HttpResponseStatus.NOT_FOUND.code();
            case 7 -> HttpResponseStatus.FORBIDDEN.code();
            case 16 -> HttpResponseStatus.UNAUTHORIZED.code();
            default -> HttpResponseStatus.BAD_GATEWAY.code();
        };
    }

    /** 按 gRPC HTTP/2 规范对 {@code grpc-message} 进行百分号解码。 */
    static String percentDecodeGrpcMessage(String raw) {
        if (raw == null || raw.isEmpty() || raw.indexOf('%') < 0) {
            return raw == null ? "" : raw;
        }
        ByteArrayOutputStream out = new ByteArrayOutputStream(raw.length());
        int len = raw.length();
        for (int i = 0; i < len; i++) {
            char ch = raw.charAt(i);
            if (ch == '%' && i + 2 < len) {
                int hi = Character.digit(raw.charAt(i + 1), 16);
                int lo = Character.digit(raw.charAt(i + 2), 16);
                if (hi >= 0 && lo >= 0) {
                    out.write((hi << 4) | lo);
                    i += 2;
                    continue;
                }
            }
            byte[] encoded = String.valueOf(ch).getBytes(StandardCharsets.UTF_8);
            out.write(encoded, 0, encoded.length);
        }
        return out.toString(StandardCharsets.UTF_8);
    }

    /** 将查询字符串参数转换为 UTF-8 JSON 对象字节数组（无参数时返回 {@code {}}）。 */
    static byte[] queryParamsToJsonBytes(String uri) {
        if (uri == null || uri.indexOf('?') < 0) {
            return EMPTY_JSON_OBJECT;
        }
        Map<String, List<String>> params = new QueryStringDecoder(uri).parameters();
        if (params.isEmpty()) {
            return EMPTY_JSON_OBJECT;
        }
        Map<String, Object> jsonObj = new LinkedHashMap<>(params.size());
        for (Map.Entry<String, List<String>> entry : params.entrySet()) {
            List<String> values = entry.getValue();
            if (values == null || values.isEmpty()) {
                jsonObj.put(entry.getKey(), "");
            } else if (values.size() == 1) {
                jsonObj.put(entry.getKey(), values.get(0));
            } else {
                jsonObj.put(entry.getKey(), values);
            }
        }
        return JsonCodec.toJson(jsonObj).getBytes(StandardCharsets.UTF_8);
    }

    private static String validateIdentifier(String raw, String field) {
        String trimmed = Checks.isNotBlank(
                raw, () -> new IllegalArgumentException("配置项 '" + field + "' 不能为空"));
        for (int i = 0; i < trimmed.length(); i++) {
            char ch = trimmed.charAt(i);
            if (ch <= 0x20 || ch >= 0x7F || ch == '/' || ch == '?' || ch == '#') {
                throw new IllegalArgumentException("配置项 '" + field + "' 包含非法字符: " + trimmed);
            }
        }
        return trimmed;
    }

    static final class GrpcTranscodePlugin implements RoutePlugin {

        private final String grpcPath;
        private final Integer timeoutMs;
        private final String contentType;
        private final int maxBodyBytes;

        GrpcTranscodePlugin(String grpcPath, Integer timeoutMs, String contentType, int maxBodyBytes) {
            this.grpcPath = grpcPath;
            this.timeoutMs = timeoutMs;
            this.contentType = contentType;
            this.maxBodyBytes = maxBodyBytes;
        }

        @Override
        public CompletableFuture<Void> execute(RequestContext context, FilterChain chain) {
            if (context.isCompleted()) {
                return CompletableFuture.completedFuture(null);
            }
            String originalUri = context.requestUri();

            if (context instanceof GatewayRequestContext gw && gw.getRequest() != null) {
                HttpRequest request = gw.getRequest();
                long declaredLen = HttpUtil.getContentLength(request, -1L);
                if (declaredLen > maxBodyBytes) {
                    writeJsonError(gw, HttpResponseStatus.REQUEST_ENTITY_TOO_LARGE.code(),
                            "request_too_large", "Request body exceeds maxBodyBytes " + maxBodyBytes);
                    return CompletableFuture.completedFuture(null);
                }

                if (request instanceof FullHttpRequest fullReq) {
                    ByteBuf content = fullReq.content();
                    int readable = content == null ? 0 : content.readableBytes();
                    if (readable > maxBodyBytes) {
                        writeJsonError(gw, HttpResponseStatus.REQUEST_ENTITY_TOO_LARGE.code(),
                                "request_too_large", "Request body exceeds maxBodyBytes " + maxBodyBytes);
                        return CompletableFuture.completedFuture(null);
                    }
                    byte[] payload = readable > 0
                            ? readBytesNonMutating(content)
                            : queryParamsToJsonBytes(originalUri);
                    applyFramedRequest(gw, payload);
                    installResponseDecoder(gw);
                    return chain.doFilter(context);
                }

                boolean hasStreamingBody = declaredLen > 0L
                        || request.headers().contains(HttpHeaderNames.TRANSFER_ENCODING);
                if (hasStreamingBody) {
                    ChannelHandlerContext channelCtx = gw.getChannelContext();
                    if (channelCtx != null && !channelCtx.isRemoved()
                            && channelCtx.channel() != null && channelCtx.channel().isActive()
                            && channelCtx.executor().inEventLoop()) {
                        return interceptAndFrameStreamingBody(gw, channelCtx, originalUri, chain);
                    }
                }

                byte[] payload = queryParamsToJsonBytes(originalUri);
                applyFramedRequest(gw, payload);
                installResponseDecoder(gw);
                return chain.doFilter(context);
            }

            // 非 GatewayRequestContext（如轻量单测桩）同样完成 URI/头改写与帧属性记录
            byte[] payload = queryParamsToJsonBytes(originalUri);
            byte[] framed = encodeGrpcFrame(payload);
            context.setAttribute(ATTR_TRANSCODED_FRAME, framed);
            context.setRequestUri(grpcPath);
            context.setRequestHeader(HttpHeaderNames.CONTENT_TYPE.toString(), contentType);
            context.setRequestHeader(HEADER_TE, TE_TRAILERS);
            context.setRequestHeader(HttpHeaderNames.CONTENT_LENGTH.toString(), Integer.toString(framed.length));
            context.removeRequestHeader(HttpHeaderNames.TRANSFER_ENCODING.toString());
            if (timeoutMs != null) {
                context.setRequestHeader(HEADER_GRPC_TIMEOUT, timeoutMs + "m");
            }
            return chain.doFilter(context);
        }

        private void applyFramedRequest(GatewayRequestContext gw, byte[] jsonPayload) {
            byte[] effectivePayload = (jsonPayload == null || jsonPayload.length == 0)
                    ? EMPTY_JSON_OBJECT
                    : jsonPayload;
            byte[] framed = encodeGrpcFrame(effectivePayload);
            gw.setAttribute(ATTR_TRANSCODED_FRAME, framed);
            gw.setRequestUri(grpcPath);
            HttpRequest request = gw.getRequest();
            request.setMethod(HttpMethod.POST);
            HttpHeaders headers = request.headers();
            headers.set(HttpHeaderNames.CONTENT_TYPE, contentType);
            headers.set(HEADER_TE, TE_TRAILERS);
            headers.remove(HttpHeaderNames.TRANSFER_ENCODING);
            headers.setInt(HttpHeaderNames.CONTENT_LENGTH, framed.length);
            if (timeoutMs != null) {
                headers.set(HEADER_GRPC_TIMEOUT, timeoutMs + "m");
            }
            gw.getBodyPipe().offer(new DefaultLastHttpContent(
                    Unpooled.wrappedBuffer(framed), EmptyHttpHeaders.INSTANCE));
        }

        private void installResponseDecoder(GatewayRequestContext gw) {
            ChannelHandlerContext channelCtx = gw.getChannelContext();
            if (channelCtx == null || channelCtx.isRemoved()
                    || channelCtx.channel() == null || !channelCtx.channel().isActive()) {
                return;
            }
            ChannelPipeline pipeline = channelCtx.pipeline();
            ResponseDecoderHandler decoder = new ResponseDecoderHandler(maxBodyBytes);
            try {
                if (pipeline.get(RESP_DECODER_HANDLER_NAME) != null) {
                    pipeline.remove(RESP_DECODER_HANDLER_NAME);
                }
                pipeline.addBefore(channelCtx.name(), RESP_DECODER_HANDLER_NAME, decoder);
            } catch (NoSuchElementException ignored) {
                // 通道并发关闭时跳过
            }
        }

        private CompletableFuture<Void> interceptAndFrameStreamingBody(
                GatewayRequestContext gw, ChannelHandlerContext channelCtx, String originalUri, FilterChain chain) {
            CompletableFuture<Void> result = new CompletableFuture<>();
            ChannelPipeline pipeline = channelCtx.pipeline();
            RequestFramerHandler framer = new RequestFramerHandler(gw, originalUri, chain, result);
            try {
                if (pipeline.get(REQ_FRAMER_HANDLER_NAME) != null) {
                    pipeline.remove(REQ_FRAMER_HANDLER_NAME);
                }
                pipeline.addBefore(channelCtx.name(), REQ_FRAMER_HANDLER_NAME, framer);
            } catch (NoSuchElementException ex) {
                result.completeExceptionally(ex);
            }
            return result;
        }

        private static byte[] readBytesNonMutating(ByteBuf buf) {
            int len = buf.readableBytes();
            byte[] out = new byte[len];
            buf.getBytes(buf.readerIndex(), out, 0, len);
            return out;
        }

        private static void writeJsonError(RequestContext ctx, int status, String error, String message) {
            Map<String, Object> body = new LinkedHashMap<>(2);
            body.put("error", error);
            body.put("message", message);
            ctx.writeResponse(status, JSON_CONTENT_TYPE, Map.of(), JsonCodec.toJson(body));
        }

        /** 一次性有界入站体收集器：用于 HTTP/1.1 流式 POST JSON 请求封装 gRPC 帧。 */
        private final class RequestFramerHandler extends ChannelInboundHandlerAdapter {

            private final GatewayRequestContext gw;
            private final String originalUri;
            private final FilterChain chain;
            private final CompletableFuture<Void> result;
            private final ByteArrayOutputStream buffer = new ByteArrayOutputStream(256);
            private boolean overflow;
            private boolean finished;

            RequestFramerHandler(
                    GatewayRequestContext gw, String originalUri, FilterChain chain, CompletableFuture<Void> result) {
                this.gw = gw;
                this.originalUri = originalUri;
                this.chain = chain;
                this.result = result;
            }

            @Override
            public void channelRead(ChannelHandlerContext ctx, Object msg) throws Exception {
                if (finished || !(msg instanceof HttpContent content)) {
                    ctx.fireChannelRead(msg);
                    return;
                }
                boolean isLast = content instanceof LastHttpContent;
                try {
                    ByteBuf data = content.content();
                    int readable = data.readableBytes();
                    if (!overflow && buffer.size() + readable > maxBodyBytes) {
                        overflow = true;
                        buffer.reset();
                    } else if (!overflow && readable > 0) {
                        byte[] chunk = new byte[readable];
                        data.getBytes(data.readerIndex(), chunk);
                        buffer.write(chunk, 0, chunk.length);
                    }
                } finally {
                    ReferenceCountUtil.safeRelease(content);
                }
                if (!isLast) {
                    return;
                }
                finished = true;
                removeHandler(ctx, this);
                if (overflow) {
                    writeJsonError(gw, HttpResponseStatus.REQUEST_ENTITY_TOO_LARGE.code(),
                            "request_too_large", "Request body exceeds maxBodyBytes " + maxBodyBytes);
                    result.complete(null);
                    return;
                }
                byte[] rawBody = buffer.size() > 0 ? buffer.toByteArray() : queryParamsToJsonBytes(originalUri);
                applyFramedRequest(gw, rawBody);
                installResponseDecoder(gw);
                forwardAndComplete(gw, chain, result);
            }

            @Override
            public void channelInactive(ChannelHandlerContext ctx) throws Exception {
                if (!finished) {
                    finished = true;
                    result.complete(null);
                }
                super.channelInactive(ctx);
            }
        }
    }

    private static void forwardAndComplete(
            GatewayRequestContext gw, FilterChain chain, CompletableFuture<Void> result) {
        try {
            CompletableFuture<Void> next = chain.doFilter(gw);
            if (next == null || (next.isDone() && !next.isCompletedExceptionally())) {
                result.complete(null);
                return;
            }
            next.whenComplete((ignored, err) -> {
                if (err != null) {
                    result.completeExceptionally(err);
                } else {
                    result.complete(null);
                }
            });
        } catch (Throwable ex) {
            result.completeExceptionally(ex);
        }
    }

    private static void removeHandler(ChannelHandlerContext ctx, io.netty.channel.ChannelHandler handler) {
        try {
            if (ctx.pipeline().context(handler) != null) {
                ctx.pipeline().remove(handler);
            }
        } catch (NoSuchElementException ignored) {
            // 忽略并发摘除
        }
    }

    /**
     * 一次性出站 gRPC 响应解码处理器：
     * 汇聚 gRPC DATA 帧与尾部 Trailers（或单帧 {@link FullHttpResponse}），剥离 5 字节长度前缀帧头，
     * 按 {@code grpc-status} / {@code grpc-message} 转换为标准 HTTP JSON 响应后立即自摘除。
     */
    static final class ResponseDecoderHandler extends ChannelOutboundHandlerAdapter {

        private final int maxBodyBytes;

        private boolean finished;
        private boolean removed;
        private boolean passthrough;
        private boolean buffering;
        private boolean overflow;
        private HttpVersion protocolVersion = HttpVersion.HTTP_1_1;
        private int upstreamHttpStatus = 200;
        private HttpHeaders initialHeaders;
        private ByteArrayOutputStream buffer;

        ResponseDecoderHandler(int maxBodyBytes) {
            this.maxBodyBytes = maxBodyBytes;
        }

        @Override
        public void write(ChannelHandlerContext ctx, Object msg, ChannelPromise promise) throws Exception {
            if (finished || passthrough) {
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
            buffer = null;
            initialHeaders = null;
        }

        private void handleFullResponse(
                ChannelHandlerContext ctx, FullHttpResponse fullResponse, ChannelPromise promise) {
            int code = fullResponse.status().code();
            if (code >= 100 && code < 200) {
                ctx.write(fullResponse, promise);
                return;
            }
            String grpcStatusRaw = findHeader(fullResponse.trailingHeaders(), fullResponse.headers(), HEADER_GRPC_STATUS);
            String contentType = fullResponse.headers().get(HttpHeaderNames.CONTENT_TYPE);
            if (grpcStatusRaw == null && code >= 400 && !isGrpcContentType(contentType)) {
                finished = true;
                ctx.write(fullResponse, promise);
                removeSelf(ctx);
                return;
            }

            String grpcMessageRaw = findHeader(
                    fullResponse.trailingHeaders(), fullResponse.headers(), HEADER_GRPC_MESSAGE);
            byte[] rawBody = readBytes(fullResponse.content());
            HttpHeaders copiedHeaders = copyNonGrpcHeaders(fullResponse.headers());
            HttpVersion version = fullResponse.protocolVersion();
            fullResponse.release();

            FullHttpResponse decoded = buildDecodedHttpResponse(
                    version, code, copiedHeaders, grpcStatusRaw, grpcMessageRaw, rawBody, false);
            finished = true;
            ctx.write(decoded, promise);
            removeSelf(ctx);
        }

        private void handleStreamingHeaders(
                ChannelHandlerContext ctx, HttpResponse response, ChannelPromise promise) {
            int code = response.status().code();
            if (code >= 100 && code < 200) {
                ctx.write(response, promise);
                return;
            }
            String grpcStatusRaw = response.headers().get(HEADER_GRPC_STATUS);
            String contentType = response.headers().get(HttpHeaderNames.CONTENT_TYPE);
            if (grpcStatusRaw == null && code >= 400 && !isGrpcContentType(contentType)) {
                passthrough = true;
                ctx.write(response, promise);
                removeSelf(ctx);
                return;
            }

            this.protocolVersion = response.protocolVersion();
            this.upstreamHttpStatus = code;
            this.initialHeaders = response.headers().copy();
            this.buffer = new ByteArrayOutputStream(256);
            this.buffering = true;
            succeedNonVoid(promise);
        }

        private void handleStreamingContent(
                ChannelHandlerContext ctx, HttpContent content, ChannelPromise promise) {
            if (!buffering) {
                ctx.write(content, promise);
                return;
            }
            boolean isLast = content instanceof LastHttpContent;
            HttpHeaders trailers = isLast ? ((LastHttpContent) content).trailingHeaders() : EmptyHttpHeaders.INSTANCE;
            try {
                ByteBuf data = content.content();
                int readable = data.readableBytes();
                if (!overflow && buffer.size() + readable > maxBodyBytes) {
                    overflow = true;
                    buffer = null;
                } else if (!overflow && readable > 0) {
                    byte[] chunk = new byte[readable];
                    data.getBytes(data.readerIndex(), chunk);
                    buffer.write(chunk, 0, chunk.length);
                }
            } finally {
                content.release();
            }
            if (!isLast) {
                succeedNonVoid(promise);
                return;
            }

            String grpcStatusRaw = findHeader(trailers, initialHeaders, HEADER_GRPC_STATUS);
            String grpcMessageRaw = findHeader(trailers, initialHeaders, HEADER_GRPC_MESSAGE);
            byte[] rawBody = overflow || buffer == null ? new byte[0] : buffer.toByteArray();
            HttpHeaders copiedHeaders = copyNonGrpcHeaders(initialHeaders);
            buffer = null;
            initialHeaders = null;

            FullHttpResponse decoded = buildDecodedHttpResponse(
                    protocolVersion, upstreamHttpStatus, copiedHeaders,
                    grpcStatusRaw, grpcMessageRaw, rawBody, overflow);
            finished = true;
            ctx.write(decoded, promise);
            removeSelf(ctx);
        }

        private FullHttpResponse buildDecodedHttpResponse(
                HttpVersion version, int upstreamStatus, HttpHeaders baseHeaders,
                String grpcStatusRaw, String grpcMessageRaw, byte[] rawBody, boolean bodyOverflow) {
            if (bodyOverflow) {
                return jsonResponse(version, HttpResponseStatus.BAD_GATEWAY, baseHeaders,
                        errorJson(13, "gRPC response exceeds maxBodyBytes " + maxBodyBytes));
            }

            int grpcStatus = 0;
            if (grpcStatusRaw != null && !grpcStatusRaw.isBlank()) {
                try {
                    grpcStatus = Integer.parseInt(grpcStatusRaw.strip());
                } catch (NumberFormatException ignored) {
                    grpcStatus = 2; // UNKNOWN -> 502
                }
            } else if (upstreamStatus >= 400) {
                return jsonResponse(version, HttpResponseStatus.valueOf(upstreamStatus), baseHeaders,
                        errorJson(2, "Upstream returned HTTP " + upstreamStatus));
            }

            int httpStatus = mapGrpcStatusToHttp(grpcStatus);
            if (grpcStatus != 0) {
                String message = percentDecodeGrpcMessage(grpcMessageRaw);
                if (message.isEmpty()) {
                    message = "gRPC error status " + grpcStatus;
                }
                return jsonResponse(version, HttpResponseStatus.valueOf(httpStatus), baseHeaders,
                        errorJson(grpcStatus, message));
            }

            byte[] payload;
            try {
                payload = decodeGrpcFrame(rawBody);
            } catch (IllegalArgumentException ex) {
                return jsonResponse(version, HttpResponseStatus.BAD_GATEWAY, baseHeaders,
                        errorJson(13, ex.getMessage()));
            }
            if (payload.length == 0) {
                payload = EMPTY_JSON_OBJECT;
            }
            return jsonResponse(version, HttpResponseStatus.valueOf(httpStatus), baseHeaders, payload);
        }

        private static FullHttpResponse jsonResponse(
                HttpVersion version, HttpResponseStatus status, HttpHeaders baseHeaders, byte[] jsonBytes) {
            ByteBuf buf = jsonBytes.length == 0 ? Unpooled.EMPTY_BUFFER : Unpooled.wrappedBuffer(jsonBytes);
            DefaultFullHttpResponse out = new DefaultFullHttpResponse(
                    version, status, buf, baseHeaders, EmptyHttpHeaders.INSTANCE);
            out.headers().set(HttpHeaderNames.CONTENT_TYPE, JSON_CONTENT_TYPE);
            out.headers().remove(HttpHeaderNames.TRANSFER_ENCODING);
            out.headers().setInt(HttpHeaderNames.CONTENT_LENGTH, jsonBytes.length);
            return out;
        }

        private static byte[] errorJson(int grpcCode, String message) {
            Map<String, Object> map = new LinkedHashMap<>(2);
            map.put("code", grpcCode);
            map.put("message", message);
            return JsonCodec.toJson(map).getBytes(StandardCharsets.UTF_8);
        }

        private static HttpHeaders copyNonGrpcHeaders(HttpHeaders source) {
            DefaultHttpHeaders out = new DefaultHttpHeaders(false);
            if (source == null) {
                return out;
            }
            for (Map.Entry<String, String> entry : source) {
                String name = entry.getKey();
                if (name == null || STRIPPED_GRPC_RESP_HEADERS.contains(name.toLowerCase(Locale.ROOT))) {
                    continue;
                }
                out.add(name, entry.getValue());
            }
            return out;
        }

        private static byte[] readBytes(ByteBuf buf) {
            int len = buf == null ? 0 : buf.readableBytes();
            if (len == 0) {
                return new byte[0];
            }
            byte[] out = new byte[len];
            buf.getBytes(buf.readerIndex(), out, 0, len);
            return out;
        }

        private static String findHeader(HttpHeaders primary, HttpHeaders fallback, String name) {
            String val = primary == null ? null : primary.get(name);
            return val != null ? val : (fallback == null ? null : fallback.get(name));
        }

        private static boolean isGrpcContentType(String contentType) {
            return contentType != null && contentType.toLowerCase(Locale.ROOT).startsWith("application/grpc");
        }

        private static void succeedNonVoid(ChannelPromise promise) {
            if (promise != null && !promise.isVoid()) {
                promise.trySuccess();
            }
        }

        private void removeSelf(ChannelHandlerContext ctx) {
            if (!removed) {
                removed = true;
                removeHandler(ctx, this);
            }
        }
    }
}
