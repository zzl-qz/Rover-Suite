package com.rover.agent.core.capability;

import com.rover.agent.core.investigation.EvidenceNarration;
import com.rover.agent.core.model.Evidence;
import com.rover.agent.core.model.EvidenceType;
import com.rover.agent.core.model.InvestigationContext;
import com.rover.agent.core.model.ResourceRef;
import com.rover.agent.core.model.TimeRange;
import com.rover.agent.core.snapshot.TraceRow;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 能力执行产出的共用证据封装工具：上下文挂载、资源引用去重、口径元数据与 URL 编码。
 */
final class CapabilityEvidenceSupport {

    static final String KEY_WINDOW_SECONDS = "windowSeconds";
    static final String KEY_SAMPLE_SIZE = "sampleSize";
    static final String KEY_OBSERVED_AT = "observedAtMillis";
    static final String KEY_ROUTE_ID = "routeId";
    static final String KEY_HOST_PORT = "hostPort";
    static final String KEY_COMPONENT = "component";

    private CapabilityEvidenceSupport() {
    }

    static CapabilityResult enrich(CapabilityResult result, InvestigationContext context) {
        List<Evidence> enriched = new ArrayList<>();
        for (Evidence item : result.evidence()) {
            List<ResourceRef> refs = new ArrayList<>(item.envelope().resourceRefs());
            if (item.type() == EvidenceType.ROUTE && result.route() != null) {
                var route = result.route();
                addRef(refs, context, route.routeId(), route.resourceUid(), route.generation());
            }
            addDimensionRefs(refs, context, item);
            if (item.type() == EvidenceType.TRACE && result.traces() != null) {
                addTraceRefs(refs, context, item, result.traces().rows());
            }
            enriched.add(item.withEnvelope(item.envelope().inContext(context, refs)));
        }
        return new CapabilityResult(
                result.capability(),
                result.stepType(),
                result.stepName(),
                result.executed(),
                enriched,
                result.limitations(),
                result.route(),
                result.routeRead(),
                result.discoveryMode(),
                result.instances(),
                result.traces(),
                result.metric(),
                result.routeUpstreams(),
                result.configs(),
                result.events(),
                result.retryable());
    }

    private static void addDimensionRefs(List<ResourceRef> refs, InvestigationContext context, Evidence item) {
        Object dimensions = item.envelope().facts().get("dimensions");
        if (!(dimensions instanceof List<?> rows)) {
            return;
        }
        for (Object raw : rows) {
            if (raw instanceof Map<?, ?> row) {
                long generation = row.get("generation") instanceof Number number ? number.longValue() : 0;
                addRef(refs, context, item.metadata().get(KEY_ROUTE_ID), (String) row.get("resourceUid"), generation);
            }
        }
    }

    private static void addTraceRefs(List<ResourceRef> refs, InvestigationContext context,
                                     Evidence item, List<TraceRow> rows) {
        List<TraceRow> safeRows = rows == null ? List.of() : rows;
        TimeRange range = item.envelope().requestedRange();
        for (TraceRow row : safeRows) {
            var observation = row.observation();
            if (observation != null && range.contains(row.startMillis())) {
                addRef(refs, context, observation.routeId(), observation.resourceUid(), observation.generation());
            }
        }
    }

    static void addRef(List<ResourceRef> refs, InvestigationContext context,
                       String id, String uid, long generation) {
        if (context.scope() == null
                || context.controlTargetId() == null
                || context.controlTargetId().isBlank()
                || id == null
                || id.isBlank()
                || uid == null
                || uid.isBlank()
                || generation <= 0) {
            return;
        }
        ResourceRef ref = new ResourceRef(
                context.scope(), context.controlTargetId(), "GATEWAY_ROUTE", id, uid, generation);
        if (!refs.contains(ref)) {
            refs.add(ref);
        }
    }

    /**
     * 证据的统计口径元数据：窗口秒数、样本量与取证时刻是每份证据的最小口径。
     * {@code keyValues} 按「键、值」成对追加定位字段（路由、实例、组件等），奇数个值会被忽略。
     */
    static Map<String, String> metadata(EvidenceNarration narration, long observedAtMillis, String... keyValues) {
        Map<String, String> values = new LinkedHashMap<>();
        values.put(KEY_WINDOW_SECONDS, String.valueOf(narration.windowSeconds()));
        values.put(KEY_SAMPLE_SIZE, String.valueOf(narration.sampleSize()));
        values.put(KEY_OBSERVED_AT, String.valueOf(observedAtMillis));
        for (int index = 0; index + 1 < keyValues.length; index += 2) {
            values.put(keyValues[index], keyValues[index + 1] == null ? "" : keyValues[index + 1]);
        }
        return values;
    }

    static String urlEncode(String value) {
        return URLEncoder.encode(value, StandardCharsets.UTF_8);
    }
}
