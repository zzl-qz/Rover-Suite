package com.rover.gateway.core.plugin.ext;

import io.netty.buffer.ByteBuf;
import io.netty.channel.ChannelHandlerContext;
import io.netty.channel.ChannelInboundHandlerAdapter;
import io.netty.handler.codec.ByteToMessageDecoder;
import io.netty.handler.codec.DecoderException;
import io.netty.handler.timeout.IdleStateEvent;
import java.util.List;

/**
 * Netty 通道侧 RVRP v1 帧解码器与单连接交换处理器。
 *
 * <p>职责划分：
 * <ul>
 *   <li>{@link FrameDecoder}：基于 {@link ByteToMessageDecoder} 零拷贝切片解析 10B 大端帧头与完整帧体，
 *       正确处理半包、逐字节分片与 >4KiB 大帧，并在分配前拦截超限帧头与非预期多余尾字节；</li>
 *   <li>{@link ConnectionHandler}：持有当前在途 {@link ExtPluginEventLoopPool.Exchange}，收到完整响应 {@link ByteBuf}
 *       后立即原位流式解码并释放 {@link ByteBuf}，先归还连接到无锁空闲栈再完成业务 Future。</li>
 * </ul>
 */
final class ExtPluginNettyChannelHandler {

    private ExtPluginNettyChannelHandler() {
    }

    static final class FrameDecoder extends ByteToMessageDecoder {

        private final ConnectionHandler connectionHandler;

        FrameDecoder(ConnectionHandler connectionHandler) {
            this.connectionHandler = connectionHandler;
        }

        @Override
        protected void decode(ChannelHandlerContext ctx, ByteBuf in, List<Object> out) throws Exception {
            if (!in.isReadable()) {
                return;
            }
            connectionHandler.onResponseBytesReceived();
            if (in.readableBytes() < ExtPluginProtocol.HEADER_BYTES) {
                return;
            }
            ExtPluginProtocol.FrameHeader header = ExtPluginProtocol.decodeHeader(in);
            int totalFrameBytes = ExtPluginProtocol.HEADER_BYTES + header.payloadLength();
            if (in.readableBytes() < totalFrameBytes) {
                return;
            }
            if (in.readableBytes() > totalFrameBytes) {
                int extra = in.readableBytes();
                in.skipBytes(extra);
                throw new ExtPluginProtocolException(
                        "收到超出 RVRP 帧声明长度的多余字节: " + extra + " > " + totalFrameBytes);
            }
            out.add(in.readRetainedSlice(totalFrameBytes));
        }
    }

    static final class ConnectionHandler extends ChannelInboundHandlerAdapter {

        private final ExtPluginEventLoopPool owner;
        ExtPluginEventLoopPool.Exchange<?> activeExchange;
        boolean acquired;

        ConnectionHandler(ExtPluginEventLoopPool owner) {
            this.owner = owner;
        }

        void onResponseBytesReceived() {
            ExtPluginEventLoopPool.Exchange<?> exchange = activeExchange;
            if (exchange != null) {
                exchange.markResponseBytesReceived();
            }
        }

        @Override
        public void channelRead(ChannelHandlerContext ctx, Object msg) {
            if (!(msg instanceof ByteBuf frame)) {
                ctx.fireChannelRead(msg);
                return;
            }
            ExtPluginEventLoopPool.Exchange<?> exchange = activeExchange;
            if (exchange == null) {
                frame.release();
                ctx.close();
                return;
            }
            activeExchange = null;
            Object decoded = null;
            Throwable decodeError = null;
            try {
                int readerIndex = frame.readerIndex();
                int frameType = frame.getUnsignedByte(readerIndex + 5);
                frame.readerIndex(readerIndex + ExtPluginProtocol.HEADER_BYTES);
                decoded = exchange.decode(frameType, frame);
            } catch (Throwable ex) {
                decodeError = ex;
            } finally {
                frame.release();
            }
            if (decodeError != null) {
                owner.finishExchangeFailure(ctx.channel(), this, exchange, decodeError, false);
            } else {
                owner.finishExchangeSuccess(ctx.channel(), this, exchange, decoded);
            }
        }

        @Override
        public void userEventTriggered(ChannelHandlerContext ctx, Object evt) throws Exception {
            if (evt instanceof IdleStateEvent && activeExchange == null) {
                ctx.close();
                return;
            }
            super.userEventTriggered(ctx, evt);
        }

        @Override
        public void exceptionCaught(ChannelHandlerContext ctx, Throwable cause) {
            Throwable unwrapped = cause instanceof DecoderException && cause.getCause() != null
                    ? cause.getCause()
                    : cause;
            ExtPluginEventLoopPool.Exchange<?> exchange = activeExchange;
            activeExchange = null;
            if (exchange != null) {
                boolean allowStaleRetry = !(unwrapped instanceof ExtPluginProtocolException);
                owner.finishExchangeFailure(ctx.channel(), this, exchange, unwrapped, allowStaleRetry);
            } else {
                ctx.close();
            }
        }

        @Override
        public void channelInactive(ChannelHandlerContext ctx) throws Exception {
            ExtPluginEventLoopPool.Exchange<?> exchange = activeExchange;
            activeExchange = null;
            owner.onChannelInactive(ctx.channel(), this, exchange);
            super.channelInactive(ctx);
        }
    }
}
