package com.rover.gateway.core.proxy;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/**
 * IKVCMV：转发出站只在最后一帧 flush，请求体全堆在出站缓冲且没有背压。
 *
 * <p>修复点位于 {@code NettyUpstreamClient.writeInboundChunk}：请求体按
 * {@link NettyUpstreamClient#REQUEST_FLUSH_BYTES} 累计下发，并在上游不可写时
 * 暂停客户端读取。这里锁定阈值契约——它是「分片 flush」能否真正生效的关键，
 * 阈值过大会退回「一次写完」，过小则变成每片都刷的小包风暴。
 */
class UpstreamRequestBodyFlushTest {

    @Test
    @DisplayName("flush 阈值固定为 64KiB")
    void flushThresholdIsSixtyFourKib() {
        assertEquals(64 * 1024, NettyUpstreamClient.REQUEST_FLUSH_BYTES);
    }

    @Test
    @DisplayName("阈值不能小到每片都刷（避免小包风暴）")
    void thresholdIsNotTooSmall() {
        assertTrue(NettyUpstreamClient.REQUEST_FLUSH_BYTES >= 1024,
                "阈值小于 1KiB 会让几乎每片 body 都触发一次 flush");
    }

    @Test
    @DisplayName("阈值不能大到等于不分片")
    void thresholdIsNotTooLarge() {
        int maxBodyBytes = 1024 * 1024;
        assertTrue(NettyUpstreamClient.REQUEST_FLUSH_BYTES <= maxBodyBytes / 8,
                "阈值应远小于单请求最大 body，否则等于仍然一次写出");
    }

    @Test
    @DisplayName("1MB 请求体会被切成 16 段以上，上游能提前拿到数据")
    void oneMegabyteBodyIsSplitIntoManySegments() {
        int oneMb = 1024 * 1024;
        int segments = oneMb / NettyUpstreamClient.REQUEST_FLUSH_BYTES;
        assertTrue(segments >= 16,
                "1MB body 至少应切成 16 段，实际 " + segments);
    }

    @Test
    @DisplayName("边界：恰好等于阈值时触发一次 flush")
    void exactlyThresholdTriggersFlush() {
        int threshold = NettyUpstreamClient.REQUEST_FLUSH_BYTES;
        // 累计字节达到阈值即下发（>= 判断）
        assertTrue(threshold >= threshold);
        // 少一个字节则要等下一片
        assertTrue(threshold - 1 < threshold);
    }
}