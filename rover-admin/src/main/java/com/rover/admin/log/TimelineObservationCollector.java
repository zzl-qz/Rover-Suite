package com.rover.admin.log;

import com.rover.admin.service.AdminConfigService;
import com.rover.agent.core.timeline.ChangeEvent.Subject;
import com.rover.agent.runtime.timeline.ChangeTimelineService;
import com.rover.agent.runtime.timeline.JdbcChangeTimeline.Observation;
import com.rover.common.json.JsonCodec;
import com.rover.common.util.Checks;
import java.net.URI;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;
import java.util.function.Supplier;
import java.util.regex.Pattern;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/** Reuses TelemetryCollector's scheduler; each source succeeds or fails independently. */
final class TimelineObservationCollector {

    private static final Logger log = LoggerFactory.getLogger(TimelineObservationCollector.class);
    private static final int MAX_IDENTITY_LENGTH = 255;
    private static final int MAX_CONFIG_VALUE_LENGTH = 128;
    private static final int MAX_PORT = 65_535;
    private static final Pattern SAFE_CONFIG_VALUE_PATTERN = Pattern.compile("[A-Za-z0-9_.+-]*");

    private static final Set<String> SAFE_CONFIG_KEYS = Set.of(
            "gateway.loadbalance.strategy",
            "gateway.request.timeoutMillis",
            "gateway.metrics.enabled",
            "gateway.metrics.windowSeconds",
            "gateway.filter.enabled",
            "gateway.rateLimit.enabled",
            "gateway.rateLimit.algorithm",
            "gateway.rateLimit.key",
            "gateway.rateLimit.permitsPerSecond",
            "gateway.rateLimit.burst",
            "gateway.rateLimit.limit",
            "gateway.rateLimit.windowSeconds",
            "gateway.circuitBreaker.enabled",
            "gateway.circuitBreaker.failureThreshold",
            "gateway.circuitBreaker.openSeconds",
            "gateway.circuitBreaker.recovery",
            "gateway.retry.enabled",
            "gateway.trace.enabled",
            "gateway.trace.slowThresholdMillis",
            "gateway.trace.sampleRate",
            "nameserver.health.checkIntervalMillis",
            "nameserver.heartbeat.timeoutMillis",
            "nameserver.instance.expireMillis",
            "nameserver.push.enabled");

    private final AdminConfigService admin;
    private final ChangeTimelineService timeline;

    TimelineObservationCollector(AdminConfigService admin, ChangeTimelineService timeline) {
        this.admin = admin;
        this.timeline = timeline;
    }

    void collect() {
        collect("rover.routes", this::routes);
        collect("rover.instances", this::instances);

        List<Map<String, Object>> configs;
        try {
            configs = admin.listConfigs();
        } catch (RuntimeException error) {
            markUnavailable("rover.config.gateway");
            markUnavailable("rover.config.nameserver");
            return;
        }
        for (String component : List.of("gateway", "nameserver")) {
            collect("rover.config." + component, () -> configs(component, configs));
        }
    }

    private void collect(String source, Supplier<Map<String, Observation>> pull) {
        try {
            timeline.observe(source, pull.get());
        } catch (RuntimeException error) {
            log.warn("时间线采集失败 source={}", source);
            markUnavailable(source);
        }
    }

    private void markUnavailable(String source) {
        try {
            timeline.unavailable(source);
        } catch (RuntimeException error) {
            log.error("无法持久化时间线采集空档 source={}", source);
        }
    }

    private Map<String, Observation> routes() {
        Map<String, Object> state = admin.routesState();
        if (!(state.get("routes") instanceof List<?> rows)) {
            throw new IllegalArgumentException("路由快照缺失");
        }
        String revision = state.get("revision") == null ? null : String.valueOf(state.get("revision"));
        Map<String, Observation> result = new TreeMap<>();
        for (Object row : rows) {
            if (!(row instanceof Map<?, ?> route)) {
                throw new IllegalArgumentException("路由行不合法");
            }
            addRouteObservation(route, revision, result);
        }
        return result;
    }

    private static void addRouteObservation(
            Map<?, ?> route,
            String revision,
            Map<String, Observation> result) {
        String id = required(route.get("id"));
        String prefix = required(route.get("businessPrefix"));
        List<Map<String, Object>> targets = new ArrayList<>();
        Set<String> services = new TreeSet<>();
        parseTargets(route.get("targets"), targets, services);

        String resourceUid = text(route.get("resourceUid"));
        long generation = number(route.get("generation"));
        Map<String, Object> values = new LinkedHashMap<>();
        values.put("services", List.copyOf(services));
        values.put("targets", targets);
        values.put("resourceUid", resourceUid);
        values.put("generation", generation);
        // Target order affects sticky traffic assignment; preserve source order instead of sorting it away.
        values.put("stripPrefix", route.get("stripPrefix"));
        values.put("stickyHeader", route.get("stickyHeader"));
        if (route.containsKey("timeoutMillis")) {
            values.put("timeoutMillis", route.get("timeoutMillis"));
        }
        values.put("targetUrl", safeUrl(route.get("targetUrl")));
        values.put("targetUrls", safeUrls(route.get("targetUrls")));

        Subject subject = new Subject(
                id, prefix, resourceUid, generation, List.copyOf(services), null, null, null, null);
        String identity = JsonCodec.toJson(List.of(id, prefix, subject.routeUid()));
        Checks.isTrue(
                result.put(identity, new Observation(subject, values, revision)) == null,
                () -> new IllegalArgumentException("重复路由身份"));
    }

    private static void parseTargets(
            Object rawTargetsObj,
            List<Map<String, Object>> targets,
            Set<String> services) {
        if (!(rawTargetsObj instanceof List<?> rawTargets)) {
            return;
        }
        for (Object value : rawTargets) {
            if (!(value instanceof Map<?, ?> target)) {
                throw new IllegalArgumentException("目标不合法");
            }
            String service = required(target.get("serviceName"));
            services.add(service);
            Object rawWeight = target.get("weight");
            boolean validWeight = rawWeight instanceof Number weight
                    && weight.doubleValue() == weight.longValue()
                    && weight.longValue() >= 0;
            Checks.isTrue(validWeight, () -> new IllegalArgumentException("版本权重缺失或不合法"));
            targets.add(Map.of(
                    "serviceName", service,
                    "group", text(target.get("group")),
                    "weight", rawWeight));
        }
    }

    private Map<String, Observation> instances() {
        List<Map<String, Object>> rows = Checks.isNotNull(
                admin.listInstances(),
                () -> new IllegalArgumentException("实例快照缺失"));
        Map<String, Observation> result = new TreeMap<>();
        for (Map<String, Object> row : rows) {
            String id = required(row.get("instanceId"));
            String service = required(row.get("serviceName"));
            String host = required(row.get("host"));
            long port = number(row.get("port"));
            boolean validStatus = port >= 1 && port <= MAX_PORT && row.get("healthy") instanceof Boolean;
            Checks.isTrue(validStatus, () -> new IllegalArgumentException("实例状态不合法"));

            String address = (host.contains(":") ? "[" + host + "]" : host) + ":" + port;
            String group = text(row.get("group"));
            Subject subject = new Subject(null, null, null, 0, List.of(service), group, id, address, null);
            String key = JsonCodec.toJson(List.of(service, group, id));

            Map<String, Object> values = new LinkedHashMap<>();
            values.put("healthy", row.get("healthy"));
            values.put("services", List.of(service));
            values.put("group", group);
            values.put("hostPort", address);
            if (row.containsKey("weight")) {
                values.put("weight", row.get("weight"));
            }
            if (row.containsKey("ephemeral")) {
                values.put("ephemeral", row.get("ephemeral"));
            }
            Checks.isTrue(
                    result.put(key, new Observation(subject, values)) == null,
                    () -> new IllegalArgumentException("重复实例身份"));
        }
        return result;
    }

    private Map<String, Observation> configs(String component, List<Map<String, Object>> rows) {
        Map<String, Observation> result = new TreeMap<>();
        boolean found = false;
        for (Map<String, Object> row : rows) {
            if (!component.equals(row.get("component"))) {
                continue;
            }
            found = true;
            Checks.isTrue(
                    !Boolean.TRUE.equals(row.get("error")),
                    () -> new IllegalArgumentException("配置读取失败"));
            String key = required(row.get("key"));
            // Only built-in numeric/boolean/enum settings; plugin properties can contain arbitrary secrets.
            if (!SAFE_CONFIG_KEYS.contains(key)) {
                continue;
            }
            String value = text(row.get("value"));
            boolean validValue = value.length() <= MAX_CONFIG_VALUE_LENGTH
                    && SAFE_CONFIG_VALUE_PATTERN.matcher(value).matches();
            Checks.isTrue(validValue, () -> new IllegalArgumentException("内置配置值格式不合法"));

            Subject subject = new Subject(null, null, null, 0, List.of(), null, null, null, component);
            Map<String, Object> payload = Map.of(
                    "key", key,
                    "value", value,
                    "applyMode", text(row.get("applyMode")),
                    "globalScope", true);
            Checks.isTrue(
                    result.put(key, new Observation(subject, payload)) == null,
                    () -> new IllegalArgumentException("重复配置项"));
        }
        Checks.isTrue(found, () -> new IllegalArgumentException("组件配置快照缺失"));
        return result;
    }

    private static String safeUrl(Object value) {
        String text = text(value);
        if (text.isBlank()) {
            return "";
        }
        try {
            URI uri = URI.create(text);
            return new URI(uri.getScheme(), null, uri.getHost(), uri.getPort(), uri.getPath(), null, null)
                    .toString();
        } catch (Exception error) {
            return "[REDACTED_INVALID_URL]";
        }
    }

    private static List<String> safeUrls(Object value) {
        if (value instanceof List<?> list) {
            return list.stream().map(TimelineObservationCollector::safeUrl).toList();
        }
        String text = text(value);
        if (text.isBlank()) {
            return List.of();
        }
        return Arrays.stream(text.split(","))
                .map(TimelineObservationCollector::safeUrl)
                .toList();
    }

    private static String required(Object value) {
        String text = text(value);
        Checks.isTrue(
                !text.isBlank() && text.length() <= MAX_IDENTITY_LENGTH,
                () -> new IllegalArgumentException("缺少资源身份"));
        return text;
    }

    private static String text(Object value) {
        return value == null ? "" : String.valueOf(value);
    }

    private static long number(Object value) {
        return value instanceof Number n ? n.longValue() : 0;
    }
}
