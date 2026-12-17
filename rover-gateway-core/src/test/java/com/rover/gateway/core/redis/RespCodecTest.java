package com.rover.gateway.core.redis;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.netty.buffer.ByteBuf;
import io.netty.buffer.Unpooled;
import io.netty.channel.embedded.EmbeddedChannel;
import io.netty.handler.codec.DecoderException;
import java.nio.charset.StandardCharsets;
import java.util.List;
import org.junit.jupiter.api.Test;

/** 验证纯 Netty RESP2 编解码器的全类型支持、二进制安全、逐字节拆包、粘包与非法帧护栏。 */
class RespCodecTest {

    @Test
    void decodesAllResp2TypesIncludingBinaryBulkAndNestedArrays() {
        byte[] binaryPayload = new byte[] {0x00, 0x01, '\r', '\n', (byte) 0xFF, (byte) 0xFE, 0x42};
        List<RespValue> samples = List.of(
                RespValue.simpleString("OK"),
                RespValue.error("NOSCRIPT No matching script. Please use EVAL."),
                RespValue.integer(0L),
                RespValue.integer(-42L),
                RespValue.integer(Long.MAX_VALUE),
                RespValue.BulkString.EMPTY,
                RespValue.BulkString.NULL,
                RespValue.bulkString(binaryPayload),
                RespValue.ArrayValue.EMPTY,
                RespValue.ArrayValue.NULL,
                RespValue.array(List.of(
                        RespValue.bulkString("message"),
                        RespValue.bulkString("rover:sync"),
                        RespValue.array(List.of(
                                RespValue.integer(1L),
                                RespValue.bulkString(binaryPayload),
                                RespValue.BulkString.NULL)))));

        // 1. 粘包场景：全部帧拼接到单个 ByteBuf 一次性写入
        EmbeddedChannel stickyChannel = new EmbeddedChannel(new RespCodec.Decoder());
        ByteBuf combined = Unpooled.buffer();
        for (RespValue sample : samples) {
            RespCodec.encodeValue(sample, combined);
        }
        assertTrue(stickyChannel.writeInbound(combined));
        for (RespValue expected : samples) {
            RespValue actual = stickyChannel.readInbound();
            assertEquals(expected, actual);
        }
        assertNull(stickyChannel.readInbound());
        stickyChannel.finishAndReleaseAll();

        // 2. 极端拆包场景：逐字节喂入 ByteToMessageDecoder，验证无误解、无读索引错位
        EmbeddedChannel splitChannel = new EmbeddedChannel(new RespCodec.Decoder());
        ByteBuf wire = Unpooled.buffer();
        for (RespValue sample : samples) {
            RespCodec.encodeValue(sample, wire);
        }
        byte[] allBytes = new byte[wire.readableBytes()];
        wire.readBytes(allBytes);
        wire.release();

        for (byte b : allBytes) {
            splitChannel.writeInbound(Unpooled.wrappedBuffer(new byte[] {b}));
        }
        for (RespValue expected : samples) {
            RespValue actual = splitChannel.readInbound();
            assertEquals(expected, actual);
            if (expected instanceof RespValue.BulkString bulk && !bulk.isNull()) {
                assertArrayEquals(bulk.bytes(), actual.asBytes());
            }
        }
        assertNull(splitChannel.readInbound());
        splitChannel.finishAndReleaseAll();
    }

    @Test
    void encodesBinarySafeCommandsToStandardResp2MultiBulk() {
        byte[] raw = new byte[] {0x00, '\r', '\n', (byte) 0x80, 0x7F};
        ByteBuf encoded = RespCodec.encodeCommand(
                Unpooled.buffer().alloc(),
                List.of(
                        "SETEX".getBytes(StandardCharsets.UTF_8),
                        "cache:bin".getBytes(StandardCharsets.UTF_8),
                        "60".getBytes(StandardCharsets.UTF_8),
                        raw));
        try {
            RespValue decoded = RespCodec.tryDecode(encoded);
            assertEquals(RespValue.Type.ARRAY, decoded.type());
            List<RespValue> elems = decoded.asList();
            assertEquals(4, elems.size());
            assertEquals("SETEX", elems.get(0).asString());
            assertEquals("cache:bin", elems.get(1).asString());
            assertEquals(60L, elems.get(2).asLong());
            assertArrayEquals(raw, elems.get(3).asBytes());
            assertEquals(0, encoded.readableBytes());
        } finally {
            encoded.release();
        }
    }

    @Test
    void rejectsMalformedResp2Frames() {
        assertThrows(DecoderException.class, () -> decodeRaw("?invalid\r\n"));
        assertThrows(DecoderException.class, () -> decodeRaw("$-2\r\n"));
        assertThrows(DecoderException.class, () -> decodeRaw("*-5\r\n"));
        assertThrows(DecoderException.class, () -> decodeRaw("$3\r\nabcXX"));
        assertThrows(DecoderException.class, () -> decodeRaw(":not-a-number\r\n"));

        // 超过最大嵌套深度护栏
        StringBuilder deep = new StringBuilder();
        for (int i = 0; i <= RespCodec.MAX_NESTING_DEPTH + 2; i++) {
            deep.append("*1\r\n");
        }
        deep.append(":1\r\n");
        assertThrows(DecoderException.class, () -> decodeRaw(deep.toString()));
    }

    private static void decodeRaw(String text) {
        EmbeddedChannel channel = new EmbeddedChannel(new RespCodec.Decoder());
        try {
            channel.writeInbound(Unpooled.copiedBuffer(text, StandardCharsets.UTF_8));
        } finally {
            channel.finishAndReleaseAll();
        }
    }
}
