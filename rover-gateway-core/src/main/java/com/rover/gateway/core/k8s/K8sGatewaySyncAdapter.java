package com.rover.gateway.core.k8s;

import com.fasterxml.jackson.databind.JsonNode;
import com.rover.common.util.Checks;
import com.rover.gateway.core.discovery.DiscoveryType;
import com.rover.gateway.core.k8s.K8sApiClient.EventType;
import com.rover.gateway.core.k8s.K8sApiClient.K8sApiException;
import com.rover.gateway.core.k8s.K8sApiClient.ListResult;
import com.rover.gateway.core.k8s.K8sApiClient.ResourceKind;
import com.rover.gateway.core.k8s.K8sApiClient.WatchEvent;
import com.rover.gateway.core.route.RouteConfig;
import com.rover.gateway.core.route.RouteValidator;
import java.io.IOException;
import java.util.ArrayList;
import java.util.EnumMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Consumer;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Kubernetes {@code Ingress} & Gateway API {@code HTTPRoute} 动态路由同步适配器。
 *
 * <p>核心流程：
 * <ol>
 *   <li>启动时对启用的资源类型执行全量 {@code List}，记录 {@code resourceVersion} 并原子推送路由快照；</li>
 *   <li>持续以 {@code resourceVersion} 订阅 NDJSON Watch 增量流（{@code ADDED} / {@code MODIFIED} / {@code DELETED}）；</li>
 *   <li>收到 {@code 410 Gone}（HTTP 状态或 Watch ERROR 事件）时立即触发全量 {@code List} 重同步；</li>
 *   <li>网络异常或 API 不可达时采用指数退避重连，{@link #close()} 立即关闭活跃流并回收后台线程。</li>
 * </ol>
 */
public class K8sGatewaySyncAdapter implements AutoCloseable {

    private static final Logger log = LoggerFactory.getLogger(K8sGatewaySyncAdapter.class);
    private static final long THREAD_JOIN_TIMEOUT_MILLIS = 3_000L;

    private final K8sSyncSettings settings;
    private final K8sApiClient apiClient;
    private final K8sRouteTranslator translator;
    private final Consumer<List<RouteConfig>> routeConsumer;
    private final RouteValidator routeValidator;

    private final Object stateLock = new Object();
    private final Map<ResourceKind, TreeMap<String, JsonNode>> resourceStore = new EnumMap<>(ResourceKind.class);
    private final AtomicReference<List<RouteConfig>> currentSnapshot = new AtomicReference<>(List.of());
    private final AtomicBoolean running = new AtomicBoolean(false);
    private final AtomicLong resyncCount = new AtomicLong();
    private final AtomicLong eventCount = new AtomicLong();
    private final AtomicLong lastSyncEpochMillis = new AtomicLong();
    private final List<Thread> watchThreads = new ArrayList<>();

    public K8sGatewaySyncAdapter(K8sSyncSettings settings, Consumer<List<RouteConfig>> routeConsumer) {
        this(settings, new K8sApiClient(settings), new K8sRouteTranslator(settings), routeConsumer);
    }

    public K8sGatewaySyncAdapter(
            K8sSyncSettings settings,
            K8sApiClient apiClient,
            K8sRouteTranslator translator,
            Consumer<List<RouteConfig>> routeConsumer) {
        this.settings = Checks.isNotNull(settings, () -> new IllegalArgumentException("settings 不能为空"));
        this.apiClient = Checks.isNotNull(apiClient, () -> new IllegalArgumentException("apiClient 不能为空"));
        this.translator = Checks.isNotNull(translator, () -> new IllegalArgumentException("translator 不能为空"));
        this.routeConsumer = Checks.isNotNull(routeConsumer, () -> new IllegalArgumentException("routeConsumer 不能为空"));
        this.routeValidator = new RouteValidator(DiscoveryType.STATIC);
        for (ResourceKind kind : ResourceKind.values()) {
            resourceStore.put(kind, new TreeMap<>());
        }
    }

    /** 启动后台 List + Watch 同步线程（幂等）。 */
    public void start() {
        if (!running.compareAndSet(false, true)) {
            return;
        }
        synchronized (watchThreads) {
            watchThreads.clear();
            if (settings.watchIngress()) {
                spawnWatchThread(ResourceKind.INGRESS);
            }
            if (settings.watchHttpRoute()) {
                spawnWatchThread(ResourceKind.HTTP_ROUTE);
            }
        }
        log.info("K8sGatewaySyncAdapter 已启动 (apiServer={}, namespace={}, ingress={}, httpRoute={})",
                settings.resolveApiServerUrl(),
                settings.namespace() == null ? "*" : settings.namespace(),
                settings.watchIngress(),
                settings.watchHttpRoute());
    }

    /**
     * 同步执行一次全量 List 并推送合并后的路由快照（适用于启动预热或确定性测试）。
     *
     * @return 最新生效的不可变路由快照
     */
    public List<RouteConfig> syncOnce() throws IOException, InterruptedException {
        if (settings.watchIngress()) {
            ListResult result = apiClient.list(ResourceKind.INGRESS);
            replaceResources(ResourceKind.INGRESS, result.items());
        }
        if (settings.watchHttpRoute()) {
            ListResult result = apiClient.list(ResourceKind.HTTP_ROUTE);
            replaceResources(ResourceKind.HTTP_ROUTE, result.items());
        }
        return rebuildAndPublish();
    }

    /** 返回最近一次成功推送的不可变路由快照。 */
    public List<RouteConfig> currentRoutes() {
        return currentSnapshot.get();
    }

    public boolean isRunning() {
        return running.get();
    }

    /** 累计触发全量 List 重同步的次数（含首次同步与 410 Gone 重同步）。 */
    public long resyncCount() {
        return resyncCount.get();
    }

    /** 累计处理的 Watch 增量事件条数（ADDED / MODIFIED / DELETED）。 */
    public long eventCount() {
        return eventCount.get();
    }

    /** 最近一次快照推送时间戳（毫秒）。 */
    public long lastSyncEpochMillis() {
        return lastSyncEpochMillis.get();
    }

    @Override
    public void close() {
        if (!running.compareAndSet(true, false)) {
            apiClient.close();
            return;
        }
        apiClient.close();
        List<Thread> toJoin;
        synchronized (watchThreads) {
            toJoin = new ArrayList<>(watchThreads);
            watchThreads.clear();
        }
        for (Thread thread : toJoin) {
            thread.interrupt();
        }
        for (Thread thread : toJoin) {
            try {
                thread.join(THREAD_JOIN_TIMEOUT_MILLIS);
            } catch (InterruptedException ex) {
                Thread.currentThread().interrupt();
                break;
            }
        }
        log.info("K8sGatewaySyncAdapter 已优雅停止");
    }

    private void spawnWatchThread(ResourceKind kind) {
        Thread thread = new Thread(() -> runWatchLoop(kind), "rover-k8s-watch-" + kind.plural());
        thread.setDaemon(true);
        watchThreads.add(thread);
        thread.start();
    }

    private void runWatchLoop(ResourceKind kind) {
        String resourceVersion = null;
        long backoffMillis = settings.initialBackoffMillis();
        while (running.get() && !Thread.currentThread().isInterrupted()) {
            try {
                if (resourceVersion == null) {
                    ListResult listed = apiClient.list(kind);
                    replaceResources(kind, listed.items());
                    resyncCount.incrementAndGet();
                    rebuildAndPublish();
                    resourceVersion = listed.resourceVersion();
                    backoffMillis = settings.initialBackoffMillis();
                }
                resourceVersion = apiClient.watch(
                        kind,
                        resourceVersion,
                        event -> handleWatchEvent(kind, event),
                        running::get);
                backoffMillis = settings.initialBackoffMillis();
            } catch (K8sApiException ex) {
                if (!running.get()) {
                    break;
                }
                if (ex.isGone()) {
                    log.info("K8s {} Watch 收到 410 Gone，立即执行全量 List 重同步", kind.plural());
                    resourceVersion = null;
                    backoffMillis = settings.initialBackoffMillis();
                    continue;
                }
                if (ex.isNotFound()) {
                    log.warn("K8s 资源 {} 返回 404（可能未安装对应 CRD），{}ms 后重试", kind.plural(), backoffMillis);
                } else {
                    log.warn("K8s {} Watch API 异常 (status={}): {}，{}ms 后重试",
                            kind.plural(), ex.statusCode(), ex.getMessage(), backoffMillis);
                }
                backoffMillis = sleepBackoff(backoffMillis);
            } catch (InterruptedException ex) {
                Thread.currentThread().interrupt();
                break;
            } catch (Exception ex) {
                if (!running.get()) {
                    break;
                }
                log.warn("K8s {} 同步连接异常: {}，{}ms 后指数退避重连",
                        kind.plural(), ex.getMessage(), backoffMillis);
                backoffMillis = sleepBackoff(backoffMillis);
            }
        }
    }

    private void handleWatchEvent(ResourceKind kind, WatchEvent event) {
        EventType type = event.type();
        if (type == EventType.BOOKMARK || type == EventType.ERROR) {
            return;
        }
        JsonNode object = event.object();
        String key = resourceKey(object);
        if (key == null) {
            return;
        }
        synchronized (stateLock) {
            TreeMap<String, JsonNode> bucket = resourceStore.get(kind);
            if (type == EventType.DELETED) {
                bucket.remove(key);
            } else {
                bucket.put(key, object);
            }
        }
        eventCount.incrementAndGet();
        rebuildAndPublish();
    }

    private void replaceResources(ResourceKind kind, List<JsonNode> items) {
        synchronized (stateLock) {
            TreeMap<String, JsonNode> bucket = resourceStore.get(kind);
            bucket.clear();
            for (JsonNode item : items) {
                String key = resourceKey(item);
                if (key != null) {
                    bucket.put(key, item);
                }
            }
        }
    }

    private List<RouteConfig> rebuildAndPublish() {
        List<RouteConfig> snapshot;
        synchronized (stateLock) {
            List<RouteConfig> candidates = new ArrayList<>();
            for (JsonNode ingress : resourceStore.get(ResourceKind.INGRESS).values()) {
                candidates.addAll(translator.translateIngress(ingress));
            }
            for (JsonNode httpRoute : resourceStore.get(ResourceKind.HTTP_ROUTE).values()) {
                candidates.addAll(translator.translateHttpRoute(httpRoute));
            }
            snapshot = sanitizeAndDeduplicate(candidates);
            currentSnapshot.set(snapshot);
            lastSyncEpochMillis.set(System.currentTimeMillis());
            try {
                routeConsumer.accept(snapshot);
            } catch (Exception ex) {
                log.error("推送 K8s 路由快照到网关消费者失败 (routes={}): {}", snapshot.size(), ex.getMessage(), ex);
            }
        }
        return snapshot;
    }

    private List<RouteConfig> sanitizeAndDeduplicate(List<RouteConfig> candidates) {
        List<RouteConfig> accepted = new ArrayList<>(candidates.size());
        Set<String> seenIds = new HashSet<>();
        Set<String> seenSignatures = new HashSet<>();
        for (RouteConfig candidate : candidates) {
            if (candidate == null) {
                continue;
            }
            RouteConfig effective = candidate;
            if (settings.validateRoutes()) {
                try {
                    List<RouteConfig> validated = routeValidator.normalizeAndValidate(List.of(candidate));
                    if (validated.isEmpty()) {
                        continue;
                    }
                    effective = validated.get(0);
                } catch (IllegalArgumentException ex) {
                    log.warn("跳过非法的 K8s 翻译路由 {}: {}", candidate.getId(), ex.getMessage());
                    continue;
                }
            }
            String id = effective.getId();
            if (id != null && !seenIds.add(id)) {
                log.warn("跳过重复 ID 的 K8s 路由: {}", id);
                continue;
            }
            String sig = RouteValidator.routeSignature(effective);
            if (!seenSignatures.add(sig)) {
                log.warn("跳过匹配签名冲突的 K8s 路由 {} ({})", id, sig);
                continue;
            }
            accepted.add(effective);
        }
        return List.copyOf(accepted);
    }

    private long sleepBackoff(long currentBackoffMillis) {
        try {
            Thread.sleep(currentBackoffMillis);
        } catch (InterruptedException ex) {
            Thread.currentThread().interrupt();
        }
        long doubled = currentBackoffMillis * 2L;
        return doubled <= 0 ? settings.maxBackoffMillis() : Math.min(doubled, settings.maxBackoffMillis());
    }

    private static String resourceKey(JsonNode object) {
        if (object == null || !object.isObject()) {
            return null;
        }
        JsonNode metadata = object.path("metadata");
        String name = metadata.path("name").asText("").trim();
        if (name.isEmpty()) {
            String uid = metadata.path("uid").asText("").trim();
            return uid.isEmpty() ? null : uid;
        }
        String namespace = metadata.path("namespace").asText("default").trim();
        if (namespace.isEmpty()) {
            namespace = "default";
        }
        return namespace + "/" + name;
    }
}
