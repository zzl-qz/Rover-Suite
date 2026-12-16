package com.rover.gateway.core.proxy;

import com.rover.common.spi.plugin.ResponseHeaderOp;
import io.netty.buffer.ByteBuf;
import io.netty.buffer.Unpooled;
import io.netty.channel.ChannelHandlerContext;
import io.netty.handler.codec.http.DefaultHttpContent;
import io.netty.handler.codec.http.LastHttpContent;
import java.net.http.HttpResponse.BodySubscriber;
import java.net.http.HttpResponse.ResponseInfo;
import java.nio.ByteBuffer;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.Flow;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * JDK HttpClient 出站的流式响应体订阅器：边收上游 body 边写给下游。
 * {@code onNext} 返回前必须拷走 {@link ByteBuffer}（JDK 约定可复用）；写 Netty 必须回到 EventLoop。
 */
final class JdkStreamingResponseSubscriber implements BodySubscriber<Void> {

    private final ChannelHandlerContext ctx;
    private final ResponseInfo info;
    private final int maxBytes;
    private final List<ResponseHeaderOp> responseHeaderOps;
    private final CompletableFuture<Void> body = new CompletableFuture<>();
    private final AtomicBoolean failed = new AtomicBoolean();
    private Flow.Subscription subscription;
    private int received;

    JdkStreamingResponseSubscriber(ChannelHandlerContext ctx, ResponseInfo info, int maxBytes) {
        this(ctx, info, maxBytes, List.of());
    }

    JdkStreamingResponseSubscriber(
            ChannelHandlerContext ctx,
            ResponseInfo info,
            int maxBytes,
            List<ResponseHeaderOp> responseHeaderOps) {
        this.ctx = ctx;
        this.info = info;
        this.maxBytes = maxBytes;
        this.responseHeaderOps = responseHeaderOps == null || responseHeaderOps.isEmpty()
                ? List.of()
                : responseHeaderOps;
    }

    @Override
    public CompletionStage<Void> getBody() {
        return body;
    }

    @Override
    public void onSubscribe(Flow.Subscription subscription) {
        this.subscription = subscription;
        ProxyHeaderSupport.runOnEventLoop(ctx, () -> {
            if (failed.get() || !ctx.channel().isActive()) {
                subscription.cancel();
                body.completeExceptionally(new IllegalStateException("channel inactive"));
                return;
            }
            try {
                ProxyHeaderSupport.writeJdkResponseHeaders(ctx, info, responseHeaderOps);
                subscription.request(1);
            } catch (Throwable ex) {
                subscription.cancel();
                body.completeExceptionally(ex);
            }
        });
    }

    @Override
    public void onNext(List<ByteBuffer> buffers) {
        if (failed.get()) {
            return;
        }
        List<ByteBuf> chunks = new ArrayList<>(buffers.size());
        try {
            for (ByteBuffer buffer : buffers) {
                int length = buffer.remaining();
                if (length > maxBytes - received) {
                    releaseAll(chunks);
                    failTooLarge();
                    return;
                }
                // JDK 约定 onNext 返回后 ByteBuffer 可复用，必须先拷进 Netty。
                chunks.add(Unpooled.copiedBuffer(buffer));
                received += length;
            }
        } catch (Throwable ex) {
            releaseAll(chunks);
            fail(ex);
            return;
        }

        ProxyHeaderSupport.runOnEventLoop(ctx, () -> {
            if (failed.get() || !ctx.channel().isActive()) {
                releaseAll(chunks);
                return;
            }
            try {
                for (ByteBuf chunk : chunks) {
                    ctx.write(new DefaultHttpContent(chunk));
                }
                ctx.flush();
                subscription.request(1);
            } catch (Throwable ex) {
                releaseAll(chunks);
                fail(ex);
            }
        });
    }

    @Override
    public void onError(Throwable throwable) {
        fail(throwable);
    }

    @Override
    public void onComplete() {
        ProxyHeaderSupport.runOnEventLoop(ctx, () -> {
            if (failed.get()) {
                return;
            }
            try {
                ctx.writeAndFlush(LastHttpContent.EMPTY_LAST_CONTENT);
                ProxyHeaderSupport.clearResponseStarted(ctx);
                body.complete(null);
            } catch (Throwable ex) {
                fail(ex);
            }
        });
    }

    private void failTooLarge() {
        fail(new HttpProxyClient.ResponseTooLargeException(maxBytes));
    }

    private void fail(Throwable ex) {
        if (!failed.compareAndSet(false, true)) {
            return;
        }
        if (subscription != null) {
            subscription.cancel();
        }
        ProxyHeaderSupport.runOnEventLoop(ctx, () -> {
            // 头已写出则由外层 handleError 关连接；这里只完成 Future。
            body.completeExceptionally(ex);
        });
    }

    private static void releaseAll(List<ByteBuf> buffers) {
        for (ByteBuf buf : buffers) {
            buf.release();
        }
    }
}
