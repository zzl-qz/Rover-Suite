package com.rover.admin.service;

import com.rover.common.json.JsonCodec;
import com.rover.common.log.LogQuery;
import com.rover.common.log.Record;
import com.rover.common.log.RecordStore;
import com.rover.common.log.RecordType;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import lombok.extern.slf4j.Slf4j;

/**
 * 控制台运维操作审计写入与历史记录查询辅助组件；当 {@link RecordStore} 未装配时优雅降级。
 */
@Slf4j
final class AdminAuditLogger {

    private volatile RecordStore recordStore;

    void setRecordStore(RecordStore recordStore) {
        this.recordStore = recordStore;
    }

    void recordOperation(RecordType type, String action, String routeId, String serviceName, String detail) {
        RecordStore store = this.recordStore;
        if (store == null) {
            return;
        }
        try {
            Map<String, String> payload = new LinkedHashMap<>();
            payload.put("action", nullToEmpty(action));
            payload.put("routeId", nullToEmpty(routeId));
            payload.put("serviceName", nullToEmpty(serviceName));
            payload.put("detail", nullToEmpty(detail));
            store.log(Record.of(type, routeId, JsonCodec.toJson(payload)));
        } catch (Exception ex) {
            log.debug("记录运维操作日志失败: type={} action={}", type, action, ex);
        }
    }

    List<Map<String, Object>> queryLogs(
            String target,
            Long from,
            Long to,
            List<String> types,
            int limit) {
        RecordStore store = this.recordStore;
        if (store == null) {
            return List.of();
        }
        List<RecordType> typeEnums = parseRecordTypes(types);
        List<Record> records = store.query(new LogQuery(from, to, target, typeEnums, limit));
        List<Map<String, Object>> result = new ArrayList<>(records.size());
        for (Record record : records) {
            Map<String, Object> row = new LinkedHashMap<>();
            row.put("ts", record.ts());
            row.put("type", record.type().name());
            row.put("target", record.target());
            row.put("payload", record.payload());
            result.add(row);
        }
        return result;
    }

    private static List<RecordType> parseRecordTypes(List<String> types) {
        if (types == null || types.isEmpty()) {
            return null;
        }
        List<RecordType> parsed = new ArrayList<>();
        for (String type : types) {
            try {
                parsed.add(RecordType.valueOf(type));
            } catch (IllegalArgumentException ignored) {
                // 未知类型忽略
            }
        }
        return parsed;
    }

    private static String nullToEmpty(String value) {
        return value == null ? "" : value;
    }
}
