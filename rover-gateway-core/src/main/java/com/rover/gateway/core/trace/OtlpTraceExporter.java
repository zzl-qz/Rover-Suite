package com.rover.gateway.core.trace;

import com.rover.common.constants.HttpConstants;
import com.rover.common.json.JsonCodec;
import com.rover.common.util.Checks;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.locks.LockSupport;
import lombok.extern.slf4j.Slf4j;

/**
 * 轻量异步 OTLP/HTTP JSON Span 导出器（{@code POST /v1/traces}，{@code Content-Type: application/json}）。
 *
 * <p>设计要点：
 * <ul>
 *     <li>热路径 {@link #export(RequestTrace)} 严格非阻塞：仅向有界队列 {@code offer}，满时立刻丢弃并累加 {@code droppedCount}。</li>
 *     <li>单条后台 daemon 线程按 {@code batchSize} 或 {@code flushIntervalMillis} 批量组装标准 OTLP JSON 并异步上报。</li>
 *     <li>{@link #flush()} 与 {@link #close()} 排空已入队 Span 后优雅退出，不泄漏线程。</li>
 * </ul>
 */
@Slf4j
public class OtlpTraceExporter implements AutoCloseable {

    private static final String FLUSHER_THREAD_NAME = "rover-otlp-exporter";
    private static final String SCOPE_NAME = "rover-gateway-core";
    private static final String SCOPE_VERSION = "1.0.0";
    private static final int SPAN_KIND_SERVER = 2;
    private static final int STATUS_CODE_OK = 1;
    private static final int STATUS_CODE_ERROR = 2;
    private static final int HTTP_SERVER_ERROR_THRESHOLD = 500;
    private static final int HTTP_SUCCESS_MIN = 200;
    private static final int HTTP_SUCCESS_MAX_EXCLUSIVE = 300;
    private static final long NANOS_PER_MILLI = 1_000_000L;
    private static final long MIN_SYNC_WAIT_MILLIS = 5_000L;

    private final OtlpSettings settings;
    private final URI endpointUri;
    private final HttpClient httpClient;
    private final ArrayBlockingQueue<RequestTrace> queue;
    private final long flushIntervalNanos;
    private final AtomicBoolean closed = new AtomicBoolean(false);
    private final AtomicLong droppedCount = new AtomicLong(0L);
    private final AtomicLong exportedCount = new AtomicLong(0L);
    private final AtomicLong failedCount = new AtomicLong(0L);
    private final AtomicLong requestedFlushGen = new AtomicLong(0L);
    private final AtomicLong completedFlushGen = new AtomicLong(0L);
    private final Object flushMonitor = new Object();
    private final Thread flusherThread;
    private volatile boolean parked;

    /** 使用指定配置构造导出器；未启用时不创建客户端与后台线程。 */
    public OtlpTraceExporter(OtlpSettings settings) {
        this(settings, null);
    }

    /** 使用指定配置与可选自定义 {@link HttpClient} 构造导出器。 */
    public OtlpTraceExporter(OtlpSettings settings, HttpClient customHttpClient) {
        this.settings = settings == null ? OtlpSettings.defaults() : settings;
        this.flushIntervalNanos = TimeUnit.MILLISECONDS.toNanos(this.settings.flushIntervalMillis());
        if (!this.settings.enabled()) {
            this.endpointUri = null;
            this.httpClient = null;
            this.queue = null;
            this.flusherThread = null;
            return;
        }
        this.endpointUri = validateEndpoint(this.settings.endpoint());
        this.httpClient = customHttpClient != null
                ? customHttpClient
                : HttpClient.newBuilder()
                        .version(HttpClient.Version.HTTP_1_1)
                        .connectTimeout(Duration.ofMillis(this.settings.timeoutMillis()))
                        .build();
        this.queue = new ArrayBlockingQueue<>(this.settings.queueCapacity());
        Thread thread = new Thread(this::runFlusherLoop, FLUSHER_THREAD_NAME);
        thread.setDaemon(true);
        this.flusherThread = thread;
        thread.start();
    }

    /**
     * 非阻塞投递一条 {@link RequestTrace} 到导出队列。
     * 队列已满时立即丢弃并递增 {@link #droppedCount()}，绝不阻塞业务请求线程。
     *
     * @return 成功入队返回 {@code true}；未启用、已关闭或队列满丢弃时返回 {@code false}
     */
    public boolean export(RequestTrace trace) {
        if (trace == null || !settings.enabled() || closed.get()) {
            return false;
        }
        if (!queue.offer(trace)) {
            droppedCount.incrementAndGet();
            return false;
        }
        if (parked) {
            LockSupport.unpark(flusherThread);
        }
        return true;
    }

    /** 立即触发一次后台刷盘，并等待当前队列中的 Span 发送完成（带上限超时保护）。 */
    public void flush() {
        if (!settings.enabled() || closed.get() || flusherThread == null) {
            return;
        }
        long target = requestedFlushGen.incrementAndGet();
        LockSupport.unpark(flusherThread);
        awaitFlushGeneration(target, syncWaitMillis());
    }

    /** 停止接收新 Span，排空剩余队列并等待后台线程安全退出。 */
    @Override
    public void close() {
        if (!closed.compareAndSet(false, true)) {
            return;
        }
        if (flusherThread == null) {
            return;
        }
        LockSupport.unpark(flusherThread);
        try {
            flusherThread.join(syncWaitMillis());
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
        }
    }

    public boolean isEnabled() {
        return settings.enabled();
    }

    public OtlpSettings settings() {
        return settings;
    }

    /** 队列满被主动丢弃的 Span 总数。 */
    public long droppedCount() {
        return droppedCount.get();
    }

    /** 成功上报到 Collector（HTTP 2xx）的 Span 总数。 */
    public long exportedCount() {
        return exportedCount.get();
    }

    /** 上报失败（网络异常/超时/非 2xx）的 Span 总数。 */
    public long failedCount() {
        return failedCount.get();
    }

    /** 当前队列积压长度。 */
    public int queueSize() {
        return queue == null ? 0 : queue.size();
    }

    /** 后台导出线程是否仍在运行。 */
    public boolean isWorkerAlive() {
        return flusherThread != null && flusherThread.isAlive();
    }

    /** 将一批 {@link RequestTrace} 编码为标准 OTLP/HTTP JSON 请求体。 */
    public String encodeOtlpJson(List<RequestTrace> traces) {
        List<Map<String, Object>> spans = new ArrayList<>(traces.size());
        for (RequestTrace trace : traces) {
            if (trace != null) {
                spans.add(toSpanObject(trace));
            }
        }
        Map<String, Object> resource = Map.of(
                "attributes", List.of(stringAttribute("service.name", settings.serviceName())));
        Map<String, Object> scope = Map.of("name", SCOPE_NAME, "version", SCOPE_VERSION);
        Map<String, Object> scopeSpan = new LinkedHashMap<>();
        scopeSpan.put("scope", scope);
        scopeSpan.put("spans", spans);
        Map<String, Object> resourceSpan = new LinkedHashMap<>();
        resourceSpan.put("resource", resource);
        resourceSpan.put("scopeSpans", List.of(scopeSpan));
        return JsonCodec.toJson(Map.of("resourceSpans", List.of(resourceSpan)));
    }

    private void runFlusherLoop() {
        List<RequestTrace> batch = new ArrayList<>(settings.batchSize());
        long batchStartNanos = 0L;
        try {
            while (true) {
                long seenFlushGen = requestedFlushGen.get();
                int remaining = settings.batchSize() - batch.size();
                if (remaining > 0) {
                    queue.drainTo(batch, remaining);
                }
                long now = System.nanoTime();
                if (batch.isEmpty()) {
                    if (seenFlushGen > completedFlushGen.get()) {
                        completeFlush(seenFlushGen);
                    }
                    if (closed.get() && queue.isEmpty()) {
                        break;
                    }
                    parkUntilWork(flushIntervalNanos);
                    continue;
                }
                if (batchStartNanos == 0L) {
                    batchStartNanos = now;
                }
                boolean batchFull = batch.size() >= settings.batchSize();
                boolean intervalElapsed = (now - batchStartNanos) >= flushIntervalNanos;
                boolean flushRequested = seenFlushGen > completedFlushGen.get();
                boolean closing = closed.get();
                if (batchFull || intervalElapsed || flushRequested || closing) {
                    sendBatch(batch);
                    batch.clear();
                    batchStartNanos = 0L;
                    if (flushRequested && queue.isEmpty()) {
                        completeFlush(seenFlushGen);
                    }
                    continue;
                }
                long waitNanos = Math.max(1L, flushIntervalNanos - (now - batchStartNanos));
                parkUntilWork(waitNanos);
            }
            if (!batch.isEmpty()) {
                sendBatch(batch);
                batch.clear();
            }
        } finally {
            completeFlush(requestedFlushGen.get());
        }
    }

    private void parkUntilWork(long waitNanos) {
        parked = true;
        if (queue.isEmpty() && !closed.get() && requestedFlushGen.get() == completedFlushGen.get()) {
            LockSupport.parkNanos(waitNanos);
        }
        parked = false;
    }

    private void sendBatch(List<RequestTrace> batch) {
        if (batch.isEmpty()) {
            return;
        }
        try {
            String payload = encodeOtlpJson(batch);
            HttpRequest.Builder requestBuilder = HttpRequest.newBuilder(endpointUri)
                    .timeout(Duration.ofMillis(settings.timeoutMillis()))
                    .header(HttpConstants.CONTENT_TYPE_HEADER, HttpConstants.MEDIA_TYPE_JSON)
                    .POST(HttpRequest.BodyPublishers.ofString(payload, StandardCharsets.UTF_8));
            for (Map.Entry<String, String> entry : settings.headers().entrySet()) {
                requestBuilder.setHeader(entry.getKey(), entry.getValue());
            }
            HttpResponse<Void> response = httpClient.send(
                    requestBuilder.build(),
                    HttpResponse.BodyHandlers.discarding());
            int status = response.statusCode();
            if (status >= HTTP_SUCCESS_MIN && status < HTTP_SUCCESS_MAX_EXCLUSIVE) {
                exportedCount.addAndGet(batch.size());
            } else {
                failedCount.addAndGet(batch.size());
                log.warn("OTLP trace export returned non-2xx status={}, spans={}", status, batch.size());
            }
        } catch (InterruptedException interrupted) {
            failedCount.addAndGet(batch.size());
            Thread.currentThread().interrupt();
        } catch (Exception err) {
            failedCount.addAndGet(batch.size());
            log.warn("OTLP trace export failed, spans={}, endpoint={}", batch.size(), endpointUri, err);
        }
    }

    private Map<String, Object> toSpanObject(RequestTrace trace) {
        String traceId = isNonBlank(trace.getTraceId())
                ? trace.getTraceId()
                : W3cTraceContext.generateTraceId();
        String spanId = isNonBlank(trace.getSpanId())
                ? trace.getSpanId()
                : W3cTraceContext.generateSpanId();
        String method = isNonBlank(trace.getMethod()) ? trace.getMethod() : "HTTP";
        String path = isNonBlank(trace.getPath()) ? trace.getPath() : "/";
        long startUnixNano = Math.max(0L, trace.getStartMillis()) * NANOS_PER_MILLI;
        long endUnixNano = startUnixNano + Math.max(0L, trace.getTotalCostMs()) * NANOS_PER_MILLI;

        Map<String, Object> span = new LinkedHashMap<>();
        span.put("traceId", traceId);
        span.put("spanId", spanId);
        if (isNonBlank(trace.getParentSpanId())) {
            span.put("parentSpanId", trace.getParentSpanId());
        }
        span.put("name", method + " " + path);
        span.put("kind", SPAN_KIND_SERVER);
        span.put("startTimeUnixNano", Long.toString(startUnixNano));
        span.put("endTimeUnixNano", Long.toString(endUnixNano));
        span.put("attributes", buildSpanAttributes(trace, method, path));
        int statusCode = trace.getStatusCode() >= HTTP_SERVER_ERROR_THRESHOLD
                ? STATUS_CODE_ERROR
                : STATUS_CODE_OK;
        span.put("status", Map.of("code", statusCode));
        return span;
    }

    private List<Map<String, Object>> buildSpanAttributes(RequestTrace trace, String method, String path) {
        List<Map<String, Object>> attrs = new ArrayList<>();
        attrs.add(stringAttribute("http.request.method", method));
        attrs.add(stringAttribute("url.path", path));
        attrs.add(intAttribute("http.response.status_code", trace.getStatusCode()));
        if (isNonBlank(trace.getRouteId())) {
            attrs.add(stringAttribute("rover.route.id", trace.getRouteId()));
        }
        if (isNonBlank(trace.getTargetUrl())) {
            attrs.add(stringAttribute("rover.target.url", trace.getTargetUrl()));
        }
        attrs.add(boolAttribute("rover.slow", trace.isSlow()));
        ResponseObservation observation = trace.getObservation();
        if (observation != null) {
            if (isNonBlank(observation.responseOrigin())) {
                attrs.add(stringAttribute("rover.response.origin", observation.responseOrigin()));
            }
            if (isNonBlank(observation.failurePhase())) {
                attrs.add(stringAttribute("rover.failure.phase", observation.failurePhase()));
            }
        }
        return attrs;
    }

    private void completeFlush(long generation) {
        synchronized (flushMonitor) {
            if (generation > completedFlushGen.get()) {
                completedFlushGen.set(generation);
            }
            flushMonitor.notifyAll();
        }
    }

    private void awaitFlushGeneration(long target, long waitMillis) {
        long deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(waitMillis);
        synchronized (flushMonitor) {
            while (completedFlushGen.get() < target && flusherThread.isAlive()) {
                long remainingNanos = deadline - System.nanoTime();
                if (remainingNanos <= 0L) {
                    break;
                }
                long millis = remainingNanos / NANOS_PER_MILLI;
                int nanos = (int) (remainingNanos % NANOS_PER_MILLI);
                try {
                    flushMonitor.wait(millis, nanos);
                } catch (InterruptedException interrupted) {
                    Thread.currentThread().interrupt();
                    break;
                }
            }
        }
    }

    private long syncWaitMillis() {
        return Math.max(MIN_SYNC_WAIT_MILLIS, settings.timeoutMillis() * 2L);
    }

    private static URI validateEndpoint(String rawEndpoint) {
        URI uri = URI.create(Checks.isNotBlank(
                rawEndpoint,
                () -> new IllegalArgumentException("OTLP endpoint 不能为空")));
        String scheme = uri.getScheme();
        Checks.isTrue(
                HttpConstants.SCHEME_HTTP.equalsIgnoreCase(scheme)
                        || HttpConstants.SCHEME_HTTPS.equalsIgnoreCase(scheme),
                () -> new IllegalArgumentException("OTLP endpoint 仅支持 http/https 协议: " + rawEndpoint));
        Checks.isNotBlank(
                uri.getHost(),
                () -> new IllegalArgumentException("OTLP endpoint 缺少合法主机名: " + rawEndpoint));
        return uri;
    }

    private static Map<String, Object> stringAttribute(String key, String value) {
        return Map.of("key", key, "value", Map.of("stringValue", value));
    }

    private static Map<String, Object> intAttribute(String key, int value) {
        return Map.of("key", key, "value", Map.of("intValue", Integer.toString(value)));
    }

    private static Map<String, Object> boolAttribute(String key, boolean value) {
        return Map.of("key", key, "value", Map.of("boolValue", value));
    }

    private static boolean isNonBlank(String value) {
        return value != null && !value.isBlank();
    }
}
