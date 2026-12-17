package com.rover.gateway.core.sync;

import com.rover.common.json.JsonCodec;
import com.rover.common.util.Checks;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.UUID;

/**
 * 不可变多节点配置变更广播事件。
 *
 * <p>节点收到广播后首先按 {@link #isFrom(String)} 过滤本节点自身发出的事件，避免重复重载。
 */
public record ConfigSyncEvent(
        String eventId,
        String originNodeId,
        String topic,
        long revision,
        long timestampMillis) {

    /** 路由表变更主题。 */
    public static final String TOPIC_ROUTES = "routes";
    /** 路由插件编排/模板变更主题。 */
    public static final String TOPIC_PLUGINS = "plugins";
    /** 实例隔离状态变更主题。 */
    public static final String TOPIC_ISOLATIONS = "isolations";

    private static final String KEY_EVENT_ID = "eventId";
    private static final String KEY_ORIGIN_NODE_ID = "originNodeId";
    private static final String KEY_TOPIC = "topic";
    private static final String KEY_REVISION = "revision";
    private static final String KEY_TIMESTAMP_MILLIS = "timestampMillis";

    public ConfigSyncEvent {
        eventId = Checks.isNotBlank(eventId, () -> new IllegalArgumentException("eventId 不能为空"));
        originNodeId = Checks.isNotBlank(originNodeId, () -> new IllegalArgumentException("originNodeId 不能为空"));
        topic = Checks.isNotBlank(topic, () -> new IllegalArgumentException("topic 不能为空"));
        Checks.isTrue(revision >= 0L, () -> new IllegalArgumentException("revision 不能为负数: " + revision));
        Checks.isTrue(timestampMillis >= 0L,
                () -> new IllegalArgumentException("timestampMillis 不能为负数: " + timestampMillis));
    }

    /** 构造一条带随机 UUID 与当前时间戳的配置同步事件。 */
    public static ConfigSyncEvent create(String originNodeId, String topic, long revision) {
        return new ConfigSyncEvent(
                UUID.randomUUID().toString(),
                originNodeId,
                topic,
                revision,
                System.currentTimeMillis());
    }

    /** 判断该事件是否由指定节点发出（用于本地自环去重）。 */
    public boolean isFrom(String nodeId) {
        return nodeId != null && nodeId.equals(originNodeId);
    }

    /** 序列化为紧凑 JSON 文本，用于 Redis Pub/Sub 或 PostgreSQL NOTIFY 载荷。 */
    public String toJson() {
        Map<String, Object> payload = new LinkedHashMap<>(5);
        payload.put(KEY_EVENT_ID, eventId);
        payload.put(KEY_ORIGIN_NODE_ID, originNodeId);
        payload.put(KEY_TOPIC, topic);
        payload.put(KEY_REVISION, revision);
        payload.put(KEY_TIMESTAMP_MILLIS, timestampMillis);
        return JsonCodec.toJson(payload);
    }

    /** 从 JSON 文本反序列化事件；格式不合法时抛出 {@link IllegalArgumentException}。 */
    public static ConfigSyncEvent fromJson(String json) {
        String raw = Checks.isNotBlank(json, () -> new IllegalArgumentException("同步事件 JSON 不能为空"));
        Map<String, Object> map = JsonCodec.parseObjectMap(raw);
        String eventId = text(map.get(KEY_EVENT_ID));
        String originNodeId = text(map.get(KEY_ORIGIN_NODE_ID));
        String topic = text(map.get(KEY_TOPIC));
        long revision = longValue(map.get(KEY_REVISION), KEY_REVISION);
        long timestampMillis = longValue(map.get(KEY_TIMESTAMP_MILLIS), KEY_TIMESTAMP_MILLIS);
        return new ConfigSyncEvent(eventId, originNodeId, topic, revision, timestampMillis);
    }

    private static String text(Object value) {
        return value == null ? "" : String.valueOf(value).strip();
    }

    private static long longValue(Object value, String field) {
        if (value instanceof Number number) {
            return number.longValue();
        }
        String raw = text(value);
        Checks.isTrue(!raw.isEmpty(), () -> new IllegalArgumentException(field + " 不能为空"));
        try {
            return Long.parseLong(raw);
        } catch (NumberFormatException ex) {
            throw new IllegalArgumentException(field + " 必须是整数: " + raw, ex);
        }
    }
}
