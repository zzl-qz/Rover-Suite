package com.rover.nameserver.core.metrics;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.rover.common.json.JsonCodec;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/**
 * IKVCJC：/_manage/events 环形缓冲写满 200 条后，返回顺序反转为最旧在前。
 *
 * <p>修复后：无论缓冲是否写满，返回结果都是「最新在前」。
 */
class NameserverMetricsRegistryEventOrderTest {

    private static final int CAPACITY = NameserverMetricsRegistry.EVENT_CAPACITY;

    @SuppressWarnings("unchecked")
    private static List<Map<String, Object>> events(NameserverMetricsRegistry registry) {
        return (List<Map<String, Object>>) (List<?>) JsonCodec.fromJson(registry.eventsJson(), List.class);
    }

    private static List<String> instanceIds(NameserverMetricsRegistry registry) {
        return events(registry).stream().map(row -> String.valueOf(row.get("instanceId"))).toList();
    }

    // ---------- 正常路径：未写满 ----------

    @Test
    @DisplayName("未写满时返回最新在前")
    void notFullReturnsNewestFirst() {
        NameserverMetricsRegistry registry = new NameserverMetricsRegistry();
        registry.register("svc", "i1");
        registry.register("svc", "i2");
        registry.register("svc", "i3");
        assertEquals(List.of("i3", "i2", "i1"), instanceIds(registry));
    }

    @Test
    @DisplayName("单条事件也能正确返回")
    void singleEvent() {
        NameserverMetricsRegistry registry = new NameserverMetricsRegistry();
        registry.register("svc", "only");
        assertEquals(List.of("only"), instanceIds(registry));
    }

    // ---------- 边界：刚好写满 ----------

    @Test
    @DisplayName("正好写满容量时顺序仍为最新在前（回归本期 bug 的起点）")
    void exactlyFullKeepsNewestFirst() {
        NameserverMetricsRegistry registry = new NameserverMetricsRegistry();
        for (int i = 0; i < CAPACITY; i++) {
            registry.register("svc", "i" + i);
        }
        List<String> ids = instanceIds(registry);
        assertEquals(CAPACITY, ids.size(), "应返回全部 " + CAPACITY + " 条事件");
        assertEquals("i" + (CAPACITY - 1), ids.get(0), "第一条必须是最新事件");
        assertEquals("i0", ids.get(CAPACITY - 1), "最后一条必须是最旧事件");
    }

    @Test
    @DisplayName("容量 +1 时顺序仍为最新在前（覆盖环绕点）")
    void justOverCapacityKeepsNewestFirst() {
        NameserverMetricsRegistry registry = new NameserverMetricsRegistry();
        for (int i = 0; i <= CAPACITY; i++) {
            registry.register("svc", "i" + i);
        }
        List<String> ids = instanceIds(registry);
        assertEquals(CAPACITY, ids.size(), "写满后只保留最近 " + CAPACITY + " 条");
        assertEquals("i" + CAPACITY, ids.get(0), "第一条必须是最新事件");
        assertEquals("i1", ids.get(CAPACITY - 1), "最旧的一条应是被覆盖掉的 i0 之后的那条");
    }

    // ---------- 写入远超容量 ----------

    @Test
    @DisplayName("写入 3 倍容量后仍是严格最新在前")
    void manyWritesKeepStrictOrder() {
        NameserverMetricsRegistry registry = new NameserverMetricsRegistry();
        int total = CAPACITY * 3;
        for (int i = 0; i < total; i++) {
            registry.register("svc", "i" + i);
        }
        List<String> ids = instanceIds(registry);
        assertEquals(CAPACITY, ids.size());
        for (int position = 0; position < CAPACITY; position++) {
            String expected = "i" + (total - 1 - position);
            assertEquals(expected, ids.get(position),
                    "第 " + position + " 条应为 " + expected + "，实际 " + ids.get(position));
        }
    }

    @Test
    @DisplayName("混合类型事件也保持最新在前")
    void mixedEventTypesKeepOrder() {
        NameserverMetricsRegistry registry = new NameserverMetricsRegistry();
        for (int i = 0; i < CAPACITY + 10; i++) {
            switch (i % 4) {
                case 0 -> registry.register("svc", "i" + i);
                case 1 -> registry.unregister("svc", "i" + i);
                case 2 -> registry.markUnhealthy("svc", "i" + i, 1000);
                default -> registry.expireEvict("svc", "i" + i, 1000, 2000);
            }
        }
        List<Map<String, Object>> rows = events(registry);
        assertEquals(CAPACITY, rows.size());
        long previous = Long.MAX_VALUE;
        for (Map<String, Object> row : rows) {
            long stamp = ((Number) row.get("timestampMillis")).longValue();
            assertTrue(stamp <= previous, "时间戳必须非递增（最新在前）");
            previous = stamp;
        }
    }

    // ---------- 空态 ----------

    @Test
    @DisplayName("没有事件时返回空数组且不抛异常")
    void emptyRegistryReturnsEmptyArray() {
        NameserverMetricsRegistry registry = new NameserverMetricsRegistry();
        List<String> ids = instanceIds(registry);
        assertTrue(ids.isEmpty());
        assertEquals("[]", registry.eventsJson());
    }

    @Test
    @DisplayName("只发心跳（不产生事件）时仍为空")
    void heartbeatProducesNoEvent() {
        NameserverMetricsRegistry registry = new NameserverMetricsRegistry();
        registry.heartbeat("svc", "i1");
        assertTrue(instanceIds(registry).isEmpty());
    }
}