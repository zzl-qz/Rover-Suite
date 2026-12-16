package com.rover.gateway.core.plugin.builtin;

import com.rover.common.constants.HttpConstants;
import com.rover.common.spi.filter.FilterChain;
import com.rover.common.spi.filter.RequestContext;
import com.rover.common.spi.plugin.PluginConfigReader;
import com.rover.common.spi.plugin.PluginMetadata;
import com.rover.common.spi.plugin.RoutePlugin;
import com.rover.common.spi.plugin.RoutePluginConstants;
import com.rover.common.spi.plugin.RoutePluginFactory;
import com.rover.common.util.Checks;
import com.rover.gateway.core.filter.GatewayRequestContext;
import io.netty.channel.ChannelHandlerContext;
import io.netty.util.concurrent.EventExecutor;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.Executors;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * 内置故障注入插件（{@code fault-injection}）：提供 APISIX 风格的延迟（{@code delay}）与中止（{@code abort}）注入能力。
 *
 * <p>延迟注入严格采用非阻塞调度：在 Netty 数据面直接通过 {@link ChannelHandlerContext#executor()} 定时续跑后续链路，
 * 零线程阻塞且保持 EventLoop 亲和性；仅在无 Netty 通道上下文的测试桩场景下懒创建守护调度线程，并在 {@link RoutePlugin#close()} 时释放。
 */
public final class FaultInjectionPluginFactory implements RoutePluginFactory {

    public static final String NAME = "fault-injection";
    public static final int DEFAULT_PRIORITY = 180;

    private static final int DEFAULT_ABORT_STATUS = 503;
    private static final int DEFAULT_DELAY_MILLIS = 200;
    private static final int MIN_DELAY_MILLIS = 1;
    private static final int MAX_DELAY_MILLIS = 60_000;
    private static final double MIN_PERCENTAGE = 0.0d;
    private static final double MAX_PERCENTAGE = 100.0d;

    private static final String KEY_ABORT = "abort";
    private static final String KEY_DELAY = "delay";
    private static final String KEY_HEADER_MATCH = "headerMatch";
    private static final String KEY_VARS = "vars";
    private static final String KEY_STATUS = "status";
    private static final String KEY_BODY = "body";
    private static final String KEY_CONTENT_TYPE = "contentType";
    private static final String KEY_HEADERS = "headers";
    private static final String KEY_PERCENTAGE = "percentage";
    private static final String KEY_DURATION_MILLIS = "durationMillis";
    private static final String KEY_NAME = "name";
    private static final String KEY_VALUE = "value";

    private static final String OP_EQ = "==";
    private static final String OP_NEQ = "!=";
    private static final String SUBJECT_HTTP_PREFIX = "http_";
    private static final String SUBJECT_HEADER_PREFIX = "header:";
    private static final String SUBJECT_ARG_PREFIX = "arg_";
    private static final String SUBJECT_URI = "uri";
    private static final String SUBJECT_METHOD = "request_method";
    private static final int VAR_TRIPLE_SIZE = 3;

    private static final AtomicInteger FALLBACK_THREAD_SEQ = new AtomicInteger();

    private static final PluginMetadata METADATA = PluginMetadata.of(
            NAME,
            DEFAULT_PRIORITY,
            "非阻塞故障注入插件，支持按比例与请求条件注入延迟（delay）或中止响应（abort）",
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
        Map<String, Object> safeConfig = config == null ? Map.of() : config;
        AbortSpec abort = parseAbort(safeConfig.get(KEY_ABORT));
        DelaySpec delay = parseDelay(safeConfig.get(KEY_DELAY));
        Checks.isTrue(
                abort != null || delay != null,
                () -> new IllegalArgumentException("配置项 'abort' 与 'delay' 至少需要配置其中一项"));

        List<MatchRule> rules = new ArrayList<>();
        parseHeaderMatch(safeConfig.get(KEY_HEADER_MATCH), rules);
        parseVars(safeConfig.get(KEY_VARS), rules);
        MatchRule[] compiledRules = rules.toArray(MatchRule[]::new);

        return new FaultInjectionPlugin(abort, delay, compiledRules);
    }

    private static AbortSpec parseAbort(Object raw) {
        if (raw == null) {
            return null;
        }
        Map<String, Object> map = asConfigMap(raw, KEY_ABORT);
        int status = BuiltinPluginSupport.validateStatus(
                PluginConfigReader.intValue(map, KEY_STATUS, DEFAULT_ABORT_STATUS),
                "abort.status");
        String body = PluginConfigReader.string(map, KEY_BODY, "");
        String rawContentType = PluginConfigReader.string(map, KEY_CONTENT_TYPE, HttpConstants.MEDIA_TYPE_TEXT_UTF8);
        String contentType = BuiltinPluginSupport.validateHeaderValue(
                Checks.isNotBlank(rawContentType, () -> new IllegalArgumentException("配置项 'abort.contentType' 不能为空")),
                "abort.contentType");
        Map<String, String> headers = compileAbortHeaders(PluginConfigReader.stringMap(map, KEY_HEADERS));
        double percentage = validatePercentage(
                PluginConfigReader.doubleValue(map, KEY_PERCENTAGE, MAX_PERCENTAGE),
                "abort.percentage");
        return new AbortSpec(status, body, contentType, headers, percentage);
    }

    private static DelaySpec parseDelay(Object raw) {
        if (raw == null) {
            return null;
        }
        Map<String, Object> map = asConfigMap(raw, KEY_DELAY);
        int durationMillis = Checks.inRange(
                PluginConfigReader.intValue(map, KEY_DURATION_MILLIS, DEFAULT_DELAY_MILLIS),
                MIN_DELAY_MILLIS,
                MAX_DELAY_MILLIS,
                () -> new IllegalArgumentException(
                        "配置项 'delay.durationMillis' 必须在 " + MIN_DELAY_MILLIS + ".." + MAX_DELAY_MILLIS + " 范围内"));
        double percentage = validatePercentage(
                PluginConfigReader.doubleValue(map, KEY_PERCENTAGE, MAX_PERCENTAGE),
                "delay.percentage");
        return new DelaySpec(durationMillis, percentage);
    }

    private static Map<String, String> compileAbortHeaders(Map<String, String> rawHeaders) {
        if (rawHeaders.isEmpty()) {
            return Map.of();
        }
        Map<String, String> compiled = new LinkedHashMap<>(rawHeaders.size());
        for (Map.Entry<String, String> entry : rawHeaders.entrySet()) {
            String headerName = BuiltinPluginSupport.validateHeaderName(entry.getKey(), "abort.headers");
            BuiltinPluginSupport.rejectFramingHeader(headerName);
            String headerValue = BuiltinPluginSupport.validateHeaderValue(entry.getValue(), "abort.headers");
            compiled.put(headerName, headerValue);
        }
        return Collections.unmodifiableMap(compiled);
    }

    private static double validatePercentage(double value, String key) {
        Checks.isTrue(
                Double.isFinite(value) && value >= MIN_PERCENTAGE && value <= MAX_PERCENTAGE,
                () -> new IllegalArgumentException("配置项 '" + key + "' 必须在 0.0..100.0 范围内: " + value));
        return value;
    }

    private static void parseHeaderMatch(Object raw, List<MatchRule> out) {
        if (raw == null) {
            return;
        }
        Map<String, Object> map = asConfigMap(raw, KEY_HEADER_MATCH);
        String headerName = BuiltinPluginSupport.validateHeaderName(
                PluginConfigReader.requiredString(map, KEY_NAME),
                "headerMatch.name");
        String expectedValue = Checks.isNotNull(
                PluginConfigReader.string(map, KEY_VALUE, null),
                () -> new IllegalArgumentException("缺少必填配置项 'headerMatch.value'"));
        out.add(new MatchRule(MatchSource.HEADER, headerName, false, expectedValue));
    }

    private static void parseVars(Object raw, List<MatchRule> out) {
        if (raw == null) {
            return;
        }
        if (raw instanceof Map<?, ?> rawMap) {
            Map<String, Object> map = asConfigMap(rawMap, KEY_VARS);
            Checks.isTrue(!map.isEmpty(), () -> new IllegalArgumentException("配置项 'vars' 不能为空"));
            if (map.size() == 2 && map.containsKey(KEY_NAME) && map.containsKey(KEY_VALUE)) {
                String headerName = BuiltinPluginSupport.validateHeaderName(
                        PluginConfigReader.requiredString(map, KEY_NAME),
                        "vars.name");
                String expectedValue = Checks.isNotNull(
                        PluginConfigReader.string(map, KEY_VALUE, null),
                        () -> new IllegalArgumentException("缺少必填配置项 'vars.value'"));
                out.add(new MatchRule(MatchSource.HEADER, headerName, false, expectedValue));
                return;
            }
            for (Map.Entry<String, Object> entry : map.entrySet()) {
                String headerName = BuiltinPluginSupport.validateHeaderName(entry.getKey(), KEY_VARS);
                Checks.isTrue(
                        entry.getValue() instanceof String,
                        () -> new IllegalArgumentException("配置项 'vars' 中键 '" + headerName + "' 的值必须为字符串"));
                out.add(new MatchRule(MatchSource.HEADER, headerName, false, (String) entry.getValue()));
            }
            return;
        }
        if (raw instanceof Collection<?> items) {
            Checks.isTrue(!items.isEmpty(), () -> new IllegalArgumentException("配置项 'vars' 不能为空列表"));
            for (Object item : items) {
                out.add(parseVarExpression(item));
            }
            return;
        }
        throw new IllegalArgumentException("配置项 'vars' 必须为对象映射或三元组条件列表");
    }

    private static MatchRule parseVarExpression(Object item) {
        Checks.isTrue(
                item instanceof List<?> list && list.size() == VAR_TRIPLE_SIZE,
                () -> new IllegalArgumentException("配置项 'vars' 的每条规则必须为 [subject, op, value] 三元组"));
        List<?> triple = (List<?>) item;
        Checks.isTrue(
                triple.get(0) instanceof String && triple.get(1) instanceof String && triple.get(2) instanceof String,
                () -> new IllegalArgumentException("配置项 'vars' 的三元组元素必须全部为字符串"));
        String subject = Checks.isNotBlank(
                (String) triple.get(0),
                () -> new IllegalArgumentException("配置项 'vars' 的条件变量名不能为空"));
        String op = ((String) triple.get(1)).strip();
        boolean negated;
        if (OP_EQ.equals(op)) {
            negated = false;
        } else if (OP_NEQ.equals(op)) {
            negated = true;
        } else {
            throw new IllegalArgumentException("配置项 'vars' 仅支持操作符 '==' 或 '!=': " + op);
        }
        String expected = (String) triple.get(2);
        return compileVarRule(subject, negated, expected);
    }

    private static MatchRule compileVarRule(String subject, boolean negated, String expected) {
        String lower = subject.toLowerCase(Locale.ROOT);
        if (lower.startsWith(SUBJECT_HTTP_PREFIX) && subject.length() > SUBJECT_HTTP_PREFIX.length()) {
            String headerName = subject.substring(SUBJECT_HTTP_PREFIX.length()).replace('_', '-');
            BuiltinPluginSupport.validateHeaderName(headerName, KEY_VARS);
            return new MatchRule(MatchSource.HEADER, headerName, negated, expected);
        }
        if (lower.startsWith(SUBJECT_HEADER_PREFIX) && subject.length() > SUBJECT_HEADER_PREFIX.length()) {
            String headerName = BuiltinPluginSupport.validateHeaderName(
                    subject.substring(SUBJECT_HEADER_PREFIX.length()),
                    KEY_VARS);
            return new MatchRule(MatchSource.HEADER, headerName, negated, expected);
        }
        if (lower.startsWith(SUBJECT_ARG_PREFIX) && subject.length() > SUBJECT_ARG_PREFIX.length()) {
            String queryKey = subject.substring(SUBJECT_ARG_PREFIX.length());
            return new MatchRule(MatchSource.QUERY, queryKey, negated, expected);
        }
        if (SUBJECT_URI.equals(lower)) {
            return new MatchRule(MatchSource.URI, null, negated, expected);
        }
        if (SUBJECT_METHOD.equals(lower)) {
            return new MatchRule(MatchSource.METHOD, null, negated, expected);
        }
        throw new IllegalArgumentException(
                "不支持的 vars 变量 '" + subject + "'，仅允许 http_<header>/header:<Name>/arg_<param>/uri/request_method");
    }

    private static Map<String, Object> asConfigMap(Object raw, String field) {
        Checks.isTrue(raw instanceof Map<?, ?>, () -> new IllegalArgumentException("配置项 '" + field + "' 必须为对象映射"));
        Map<?, ?> source = (Map<?, ?>) raw;
        Map<String, Object> copy = new LinkedHashMap<>(source.size());
        for (Map.Entry<?, ?> entry : source.entrySet()) {
            Checks.isTrue(
                    entry.getKey() instanceof String key && !key.isBlank(),
                    () -> new IllegalArgumentException("配置项 '" + field + "' 的键必须为非空字符串"));
            copy.put((String) entry.getKey(), entry.getValue());
        }
        return copy;
    }

    private record AbortSpec(
            int status,
            String body,
            String contentType,
            Map<String, String> headers,
            double percentage) {
    }

    private record DelaySpec(int durationMillis, double percentage) {
    }

    private enum MatchSource {
        HEADER,
        QUERY,
        URI,
        METHOD
    }

    private record MatchRule(MatchSource source, String key, boolean negated, String expected) {

        boolean matches(RequestContext context) {
            String actual = switch (source) {
                case HEADER -> context.requestHeader(key);
                case QUERY -> context.queryParam(key);
                case URI -> context.requestPath();
                case METHOD -> context.requestMethod();
            };
            boolean equal = expected.equals(actual);
            return negated ? !equal : equal;
        }
    }

    private static final class FaultInjectionPlugin implements RoutePlugin {

        private final AbortSpec abort;
        private final DelaySpec delay;
        private final MatchRule[] rules;
        private final AtomicBoolean closed = new AtomicBoolean();
        private final Object fallbackLock = new Object();
        private volatile ScheduledExecutorService fallbackScheduler;

        private FaultInjectionPlugin(AbortSpec abort, DelaySpec delay, MatchRule[] rules) {
            this.abort = abort;
            this.delay = delay;
            this.rules = rules;
        }

        @Override
        public CompletableFuture<Void> execute(RequestContext context, FilterChain chain) {
            if (!matchesAllRules(context)) {
                return chain.doFilter(context);
            }
            if (delay != null && shouldSample(delay.percentage())) {
                return scheduleDelayed(context, chain);
            }
            return executeAbortOrContinue(context, chain);
        }

        @Override
        public void close() {
            if (!closed.compareAndSet(false, true)) {
                return;
            }
            ScheduledExecutorService scheduler;
            synchronized (fallbackLock) {
                scheduler = this.fallbackScheduler;
                this.fallbackScheduler = null;
            }
            if (scheduler != null) {
                scheduler.shutdownNow();
            }
        }

        private boolean matchesAllRules(RequestContext context) {
            for (int i = 0; i < rules.length; i++) {
                if (!rules[i].matches(context)) {
                    return false;
                }
            }
            return true;
        }

        private CompletableFuture<Void> scheduleDelayed(RequestContext context, FilterChain chain) {
            CompletableFuture<Void> result = new CompletableFuture<>();
            Runnable continuation = () -> resumeAfterDelay(context, chain, result);

            EventExecutor nettyExecutor = resolveNettyExecutor(context);
            if (nettyExecutor != null) {
                try {
                    nettyExecutor.schedule(continuation, delay.durationMillis(), TimeUnit.MILLISECONDS);
                } catch (RejectedExecutionException ex) {
                    result.completeExceptionally(ex);
                }
                return result;
            }

            ScheduledExecutorService scheduler = getOrCreateFallbackScheduler();
            if (scheduler == null) {
                return executeAbortOrContinue(context, chain);
            }
            try {
                scheduler.schedule(continuation, delay.durationMillis(), TimeUnit.MILLISECONDS);
            } catch (RejectedExecutionException ex) {
                if (closed.get()) {
                    return executeAbortOrContinue(context, chain);
                }
                result.completeExceptionally(ex);
            }
            return result;
        }

        private void resumeAfterDelay(RequestContext context, FilterChain chain, CompletableFuture<Void> result) {
            try {
                if (context.isCompleted()) {
                    result.complete(null);
                    return;
                }
                executeAbortOrContinue(context, chain).whenComplete((ignored, err) -> {
                    if (err != null) {
                        result.completeExceptionally(err);
                    } else {
                        result.complete(null);
                    }
                });
            } catch (Throwable err) {
                result.completeExceptionally(err);
            }
        }

        private CompletableFuture<Void> executeAbortOrContinue(RequestContext context, FilterChain chain) {
            if (abort != null && shouldSample(abort.percentage())) {
                context.writeResponse(abort.status(), abort.contentType(), abort.headers(), abort.body());
                return CompletableFuture.completedFuture(null);
            }
            return chain.doFilter(context);
        }

        private static EventExecutor resolveNettyExecutor(RequestContext context) {
            if (context instanceof GatewayRequestContext gatewayContext) {
                ChannelHandlerContext channelCtx = gatewayContext.getChannelContext();
                if (channelCtx != null) {
                    return channelCtx.executor();
                }
            }
            return null;
        }

        private ScheduledExecutorService getOrCreateFallbackScheduler() {
            if (closed.get()) {
                return null;
            }
            ScheduledExecutorService existing = this.fallbackScheduler;
            if (existing != null) {
                return existing;
            }
            synchronized (fallbackLock) {
                if (closed.get()) {
                    return null;
                }
                if (this.fallbackScheduler == null) {
                    this.fallbackScheduler = Executors.newSingleThreadScheduledExecutor(runnable -> {
                        Thread thread = new Thread(
                                runnable,
                                "rover-fault-delay-fallback-" + FALLBACK_THREAD_SEQ.incrementAndGet());
                        thread.setDaemon(true);
                        return thread;
                    });
                }
                return this.fallbackScheduler;
            }
        }

        private static boolean shouldSample(double percentage) {
            if (percentage <= MIN_PERCENTAGE) {
                return false;
            }
            if (percentage >= MAX_PERCENTAGE) {
                return true;
            }
            return ThreadLocalRandom.current().nextDouble() * MAX_PERCENTAGE < percentage;
        }
    }
}
