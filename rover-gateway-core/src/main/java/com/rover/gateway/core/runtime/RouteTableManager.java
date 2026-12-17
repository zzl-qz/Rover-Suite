package com.rover.gateway.core.runtime;

import com.rover.common.json.JsonCodec;
import com.rover.common.manage.ManageApiException;
import com.rover.common.util.Checks;
import com.rover.gateway.core.route.RouteConfig;
import com.rover.gateway.core.route.RouteDiff;
import com.rover.gateway.core.route.RouteInstanceIsolationStore;
import com.rover.gateway.core.route.RouteMatcher;
import com.rover.gateway.core.route.RouteOperationStore;
import com.rover.gateway.core.route.RouteOverlayStore;
import com.rover.gateway.core.route.RouteTarget;
import com.rover.gateway.core.route.RouteValidator;
import com.rover.gateway.core.runtime.GatewayRuntime.OperationRecord;
import com.rover.gateway.core.runtime.GatewayRuntime.OperationStatus;
import com.rover.gateway.core.runtime.GatewayRuntime.RouteChangeResult;
import com.rover.gateway.core.sync.ConfigSyncBus;
import com.rover.gateway.core.sync.ConfigSyncEvent;
import io.netty.handler.codec.http.HttpResponseStatus;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;
import lombok.extern.slf4j.Slf4j;

/**
 * 路由表版本化变更管理器：集中负责路由校验、资源身份/代次维护、幂等操作回执、乐观锁、
 * 历史快照回滚以及事务落盘后的原子发布。
 */
@Slf4j
public class RouteTableManager {

    /** 最近若干次已应用快照的条数上限，超出后最旧的被丢弃。 */
    public static final int MAX_APPLIED_HISTORY = 5;

    /**
     * 预构建完成后的提交/回滚句柄：DB 事务提交成功后执行 {@link #commit()} 原子切换内存态，
     * 若 DB 提交失败则执行 {@link #abort()} 立即释放候选快照资源，避免泄漏。
     */
    public interface PreparedPublish {
        void commit();

        default void abort() {
        }
    }

    /**
     * 路由落盘前的预构建钩子：在提交持久存储之前完成所有可能失败的运行态构建（如编译路由插件、组装新过滤器链），
     * 返回落盘成功后提交、失败后释放资源的 {@link PreparedPublish} 句柄。
     */
    @FunctionalInterface
    public interface RoutePublisher {
        PreparedPublish preparePublish(RouteMatcher nextMatcher, List<RouteConfig> normalized);
    }

    private record VersionedRoutes(int revision, List<RouteConfig> routes) {
    }

    private final RouteOverlayStore routeOverlayStore;
    private final RouteInstanceIsolationStore instanceIsolationStore;
    private final RouteValidator routeValidator;
    private final RoutePublisher publisher;
    private final AtomicReference<RouteMatcher> routeMatcherRef = new AtomicReference<>();

    private int revision;
    private String appliedOperationId = "";
    private final Deque<VersionedRoutes> history = new ArrayDeque<>();
    private volatile ConfigSyncBus configSyncBus;
    private AutoCloseable syncSubscription;
    private volatile ExecutorService reloadExecutor;
    private final AtomicBoolean reloadQueued = new AtomicBoolean(false);
    private final AtomicLong remoteReloadCount = new AtomicLong();

    public RouteTableManager(
            List<RouteConfig> initialRoutes,
            RouteOverlayStore routeOverlayStore,
            RouteInstanceIsolationStore instanceIsolationStore,
            RouteValidator routeValidator,
            RoutePublisher publisher) {
        this.routeOverlayStore = routeOverlayStore;
        this.instanceIsolationStore = instanceIsolationStore;
        this.routeValidator = routeValidator;
        this.publisher = publisher;
        List<RouteConfig> normalized = routeValidator.normalizeAndValidate(
                initialRoutes == null ? List.of() : initialRoutes);
        assignIdentities(normalized, List.of(), true);
        this.routeMatcherRef.set(new RouteMatcher(normalized));
        // 0 号版本先入历史，确保首次回滚也有基准快照可依。
        this.history.addLast(new VersionedRoutes(0, normalized));
    }

    public RouteMatcher getRouteMatcher() {
        return routeMatcherRef.get();
    }

    public synchronized int getRevision() {
        return revision;
    }

    public synchronized String getAppliedOperationId() {
        return appliedOperationId;
    }

    public RouteOverlayStore getRouteOverlayStore() {
        return routeOverlayStore;
    }

    /**
     * 可选挂载多节点配置同步总线（默认不挂载，不影响任何单机行为）。
     *
     * <p>挂载后，本地每次路由或插件落盘成功后自动广播变更事件；收到远端节点事件后，
     * 在独立单线程执行器中异步触发 {@link #reloadFromStore()} 原子切换最新路由表与插件快照。
     */
    public synchronized void attachConfigSyncBus(ConfigSyncBus syncBus) {
        if (this.syncSubscription != null) {
            try {
                this.syncSubscription.close();
            } catch (Exception ex) {
                log.debug("取消旧配置同步总线订阅异常: {}", ex.getMessage());
            }
            this.syncSubscription = null;
        }
        this.configSyncBus = syncBus;
        if (syncBus == null) {
            ExecutorService executor = this.reloadExecutor;
            this.reloadExecutor = null;
            if (executor != null) {
                executor.shutdownNow();
            }
            reloadQueued.set(false);
            return;
        }
        if (this.reloadExecutor == null || this.reloadExecutor.isShutdown()) {
            String workerName = "rover-route-sync-reload-" + syncBus.nodeId();
            this.reloadExecutor = Executors.newSingleThreadExecutor(runnable -> {
                Thread thread = new Thread(runnable, workerName);
                thread.setDaemon(true);
                return thread;
            });
        }
        this.syncSubscription = syncBus.subscribe(this::onRemoteSyncEvent);
    }

    /** 卸载多节点配置同步总线并释放异步重载线程。 */
    public synchronized void detachConfigSyncBus() {
        attachConfigSyncBus(null);
    }

    /** 返回当前挂载的配置同步总线；单机模式未挂载时返回 {@code null}。 */
    public ConfigSyncBus getConfigSyncBus() {
        return configSyncBus;
    }

    /** 通过已挂载的配置同步总线广播外部主题变更（如插件组合模板或实例隔离变更）。 */
    public void publishExternalChange(String topic) {
        ConfigSyncBus bus = this.configSyncBus;
        if (bus == null || topic == null || topic.isBlank()) {
            return;
        }
        publishSyncEventQuietly(bus, topic.strip(), getRevision());
    }

    /** 通过远端事件或手动触发 {@link #reloadFromStore()} 实际完成热重载的累计次数。 */
    public long getRemoteReloadCount() {
        return remoteReloadCount.get();
    }

    /**
     * 从共享持久存储原子重载最新路由与插件表（严格幂等且防旧版本覆盖）。
     *
     * @return 若共享存储存在更高版本并完成原子切换返回 {@code true}，否则返回 {@code false}
     */
    public synchronized boolean reloadFromStore() {
        RouteOverlayStore.AppliedState state = routeOverlayStore.loadOrNull();
        if (state == null || state.revision() <= revision) {
            return false;
        }
        List<RouteConfig> normalized = routeValidator.normalizeAndValidate(
                state.routes() == null ? List.of() : state.routes());
        assignIdentities(normalized, List.of(), true);
        RouteMatcher nextMatcher = new RouteMatcher(normalized);
        List<RouteConfig> published = nextMatcher.listRoutes();
        PreparedPublish publishRuntime = publisher.preparePublish(nextMatcher, published);
        try {
            routeMatcherRef.set(nextMatcher);
            publishRuntime.commit();
        } catch (RuntimeException | Error ex) {
            publishRuntime.abort();
            throw ex;
        }
        this.revision = state.revision();
        this.appliedOperationId = state.appliedOperationId() == null ? "" : state.appliedOperationId();
        pushHistory(new VersionedRoutes(this.revision, published));
        remoteReloadCount.incrementAndGet();
        log.info("已从共享存储原子重载路由表: count={}, revision={}, operationId={}",
                published.size(), this.revision, this.appliedOperationId);
        return true;
    }

    public synchronized void initializeManagedState() {
        routeOverlayStore.operations().initialize(currentState());
    }

    /** 路由变更与实例隔离写入共享同一把互斥锁，避免校验期间发生路由整表替换竞态。 */
    public synchronized void withMutationLock(Runnable operation) {
        operation.run();
    }

    /** 按 routeId 查询当前配置声明的版本目标列表；未命中返回空列表。 */
    public List<RouteTarget> declaredTargetsOf(String routeId) {
        if (routeId == null) {
            return List.of();
        }
        for (RouteConfig route : getRouteMatcher().listRoutes()) {
            if (routeId.equals(route.getId())) {
                return route.getTargets() == null ? List.of() : route.getTargets();
            }
        }
        return List.of();
    }

    /** 查询指定幂等操作号的持久回执；未知操作返回 null。 */
    public synchronized OperationRecord operationOf(String operationId) {
        RouteOperationStore.Receipt receipt = operationId == null
                ? null : routeOverlayStore.operations().find(operationId);
        if (receipt == null) {
            return null;
        }
        boolean expired = receipt.expired(routeOverlayStore.operations().now());
        return new OperationRecord(
                receipt.operationId(),
                expired ? OperationStatus.EXPIRED : OperationStatus.valueOf(receipt.status()),
                receipt.revision(),
                expired ? "回执已过期；不能据此断言未执行，操作号禁止复用" : receipt.message(),
                receipt.atMillis(),
                receipt.requestHash(),
                receipt.expiresAtMillis());
    }

    /** 启动时用持久 overlay 中的版本元信息对齐内存版本号与历史窗口。 */
    public synchronized void restoreRevision(int restoredRevision, String operationId) {
        if (restoredRevision < 0) {
            return;
        }
        this.revision = restoredRevision;
        this.appliedOperationId = operationId == null ? "" : operationId;
        this.history.clear();
        this.history.addLast(new VersionedRoutes(restoredRevision, getRouteMatcher().listRoutes()));
        log.info("路由版本已从 overlay 恢复: revision={}, operationId={}", restoredRevision, this.appliedOperationId);
    }

    /** 预览候选路由表的差异：只做校验与比对，不落盘、不生效。 */
    public List<RouteDiff.Change> previewRoutes(List<RouteConfig> candidate) {
        List<RouteConfig> normalized = routeValidator.normalizeAndValidate(candidate);
        return RouteDiff.between(getRouteMatcher().listRoutes(), normalized);
    }

    /** 整表替换路由。 */
    public synchronized RouteChangeResult applyRoutes(int expectedRevision, String operationId,
                                                      List<RouteConfig> routes) {
        String hash = requestHash("REPLACE_ROUTES", expectedRevision, RouteOverlayStore.toRows(routes));
        return commitChange(expectedRevision, operationId, hash, routes, "路由已热更新并落盘");
    }

    /** 回滚到最近历史窗口内的某个已应用快照。 */
    public synchronized RouteChangeResult rollback(int expectedRevision, String operationId, int toRevision) {
        String hash = requestHash("ROLLBACK", expectedRevision, toRevision);
        RouteChangeResult replayed = replayOf(operationId, hash);
        if (replayed != null) {
            return replayed;
        }
        List<RouteConfig> snapshot = routesAt(toRevision);
        if (snapshot == null) {
            recordRejection(operationId, hash, OperationStatus.REJECTED, "回滚目标版本不在历史窗口内: " + toRevision);
            throw new ManageApiException(HttpResponseStatus.BAD_REQUEST,
                    "回滚目标版本不在最近 " + MAX_APPLIED_HISTORY + " 次已应用快照内: " + toRevision, Map.of());
        }
        return commitChange(expectedRevision, operationId, hash, snapshot, "已回滚到版本 " + toRevision);
    }

    /** 新增或按 businessPrefix/id 替换单条路由。 */
    public synchronized RouteChangeResult addOrReplaceRoute(int expectedRevision, String operationId,
                                                            RouteConfig route) {
        String hash = requestHash("UPSERT_ROUTE", expectedRevision, RouteOverlayStore.toRow(route));
        RouteChangeResult replayed = replayOf(operationId, hash);
        if (replayed != null) {
            return replayed;
        }
        List<RouteConfig> current = new ArrayList<>(getRouteMatcher().listRoutes());
        String prefix = route.getBusinessPrefix();
        current.removeIf(item -> prefix != null && prefix.equals(item.getBusinessPrefix()));
        if (route.getId() != null && !route.getId().isBlank()) {
            current.removeIf(item -> route.getId().equals(item.getId()));
        }
        current.add(route);
        return commitChange(expectedRevision, operationId, hash, current, "路由已新增/更新并热生效");
    }

    /** 按 id 或 businessPrefix 删除路由。 */
    public synchronized RouteChangeResult removeRoute(int expectedRevision, String operationId, String idOrPrefix) {
        String hash = requestHash("DELETE_ROUTE", expectedRevision, idOrPrefix == null ? "" : idOrPrefix);
        RouteChangeResult replayed = replayOf(operationId, hash);
        if (replayed != null) {
            return replayed;
        }
        Checks.isNotBlank(idOrPrefix, () -> new IllegalArgumentException("删除路由需要 id 或 businessPrefix"));
        List<RouteConfig> current = new ArrayList<>(getRouteMatcher().listRoutes());
        boolean removed = current.removeIf(item ->
                idOrPrefix.equals(item.getId()) || idOrPrefix.equals(item.getBusinessPrefix()));
        if (!removed) {
            recordRejection(operationId, hash, OperationStatus.REJECTED, "未找到路由: " + idOrPrefix);
            throw new IllegalArgumentException("未找到路由: " + idOrPrefix);
        }
        return commitChange(expectedRevision, operationId, hash, current, "路由已删除并热生效");
    }

    /** 单目标调权：在同一把锁内定位和提交，摘要绑定输入意图而非整张路由表。 */
    public synchronized RouteChangeResult adjustTargetWeight(
            int expectedRevision, String operationId,
            String routeKey, String serviceName, String group, int weight,
            String expectedResourceUid, long expectedGeneration) {
        boolean bound = expectedResourceUid != null && !expectedResourceUid.isBlank();
        String hash = bound
                ? requestHash("TARGET_WEIGHT_BOUND", expectedRevision,
                        List.of(routeKey, serviceName, group, weight, expectedResourceUid, expectedGeneration))
                : requestHash("TARGET_WEIGHT", expectedRevision, List.of(routeKey, serviceName, group, weight));
        RouteChangeResult replayed = replayOf(operationId, hash);
        if (replayed != null) {
            return replayed;
        }
        Checks.isTrue(!routeKey.isBlank() && !serviceName.isBlank()
                        && weight >= 0 && weight <= RouteTarget.MAX_WEIGHT,
                () -> new IllegalArgumentException("routeId、serviceName 必填，weight 必须在合法范围内"));

        List<RouteConfig> current = new ArrayList<>(getRouteMatcher().listRoutes());
        boolean matched = false;
        for (int i = 0; i < current.size(); i++) {
            RouteConfig route = current.get(i);
            if (!routeKey.equals(route.getId()) && !routeKey.equals(route.getBusinessPrefix())) {
                continue;
            }
            if (bound && (!expectedResourceUid.equals(route.getResourceUid())
                    || expectedGeneration != route.getGeneration())) {
                String message = "资源 UID/代次已改变，禁止旧计划修改同名新资源";
                recordRejection(operationId, hash, OperationStatus.CONFLICT, message);
                throw new ManageApiException(HttpResponseStatus.CONFLICT, message,
                        Map.of("code", "RESOURCE_IDENTITY_MISMATCH", "currentRevision", revision));
            }
            List<RouteTarget> targets = new ArrayList<>();
            for (RouteTarget target : route.getTargets()) {
                String targetGroup = target.group() == null ? "" : target.group();
                if (serviceName.equals(target.serviceName()) && group.equals(targetGroup)) {
                    targets.add(new RouteTarget(serviceName, target.group(), weight));
                    matched = true;
                } else {
                    targets.add(target);
                }
            }
            RouteConfig copy = RouteValidator.copyRoute(route);
            copy.setTargets(targets);
            current.set(i, copy);
        }
        if (!matched) {
            String message = "未找到版本目标: " + routeKey + "/" + serviceName + "/" + group;
            recordRejection(operationId, hash, OperationStatus.REJECTED, message);
            throw new IllegalArgumentException(message);
        }
        return commitChange(expectedRevision, operationId, hash, current, "目标权重已更新并落盘");
    }

    /** 单路由插件编排热更新：走统一幂等回执、乐观锁、预编译校验、事务落盘与历史快照协议。 */
    public synchronized RouteChangeResult updateRoutePlugins(
            int expectedRevision,
            String operationId,
            String routeKey,
            String pluginConfigId,
            Map<String, Map<String, Object>> plugins) {
        String normalizedKey = routeKey == null ? "" : routeKey.trim();
        String normalizedConfigId = pluginConfigId == null || pluginConfigId.isBlank() ? "" : pluginConfigId.trim();
        Map<String, Map<String, Object>> effectivePlugins = plugins == null ? Map.of() : plugins;
        String hash = requestHash(
                "UPDATE_ROUTE_PLUGINS",
                expectedRevision,
                List.of(normalizedKey, normalizedConfigId, effectivePlugins));
        RouteChangeResult replayed = replayOf(operationId, hash);
        if (replayed != null) {
            return replayed;
        }
        Checks.isNotBlank(normalizedKey, () -> new IllegalArgumentException("routeId 或 businessPrefix 不能为空"));

        List<RouteConfig> current = new ArrayList<>(getRouteMatcher().listRoutes());
        boolean matched = false;
        for (int i = 0; i < current.size(); i++) {
            RouteConfig route = current.get(i);
            if (!normalizedKey.equals(route.getId()) && !normalizedKey.equals(route.getBusinessPrefix())) {
                continue;
            }
            RouteConfig copy = RouteValidator.copyRoute(route);
            copy.setPluginConfigId(normalizedConfigId.isEmpty() ? null : normalizedConfigId);
            copy.setPlugins(plugins == null ? new LinkedHashMap<>() : plugins);
            current.set(i, copy);
            matched = true;
            break;
        }
        if (!matched) {
            String message = "未找到路由: " + normalizedKey;
            recordRejection(operationId, hash, OperationStatus.REJECTED, message);
            throw new IllegalArgumentException(message);
        }
        return commitChange(
                expectedRevision, operationId, hash, current, "路由插件已热更新并落盘", ConfigSyncEvent.TOPIC_PLUGINS);
    }

    /** 统一变更协议：幂等重放 → 乐观锁 → 校验 → 预构建 → 事务落盘 → 原子发布 → 记账 → 多节点广播。 */
    private RouteChangeResult commitChange(int expectedRevision, String operationId, String requestHash,
                                           List<RouteConfig> routes, String message) {
        return commitChange(expectedRevision, operationId, requestHash, routes, message, ConfigSyncEvent.TOPIC_ROUTES);
    }

    private RouteChangeResult commitChange(int expectedRevision, String operationId, String requestHash,
                                           List<RouteConfig> routes, String message, String syncTopic) {
        RouteChangeResult replayed = replayOf(operationId, requestHash);
        if (replayed != null) {
            return replayed;
        }
        if (expectedRevision != revision) {
            String conflict = "版本冲突：期望 " + expectedRevision + "，当前 " + revision;
            recordRejection(operationId, requestHash, OperationStatus.CONFLICT, conflict);
            throw new ManageApiException(HttpResponseStatus.CONFLICT, conflict,
                    Map.of("currentRevision", revision));
        }

        List<RouteConfig> normalized;
        try {
            normalized = routeValidator.normalizeAndValidate(routes);
        } catch (IllegalArgumentException ex) {
            recordRejection(operationId, requestHash, OperationStatus.REJECTED, ex.getMessage());
            throw ex;
        }

        assignIdentities(normalized, getRouteMatcher().listRoutes(), false);
        rejectInvalidatedIsolations(normalized);
        RouteMatcher nextMatcher = new RouteMatcher(normalized);
        // 持久化与历史快照必须使用 RouteMatcher 规范排序后的列表，与 currentState() 保持严格一致
        List<RouteConfig> published = nextMatcher.listRoutes();
        PreparedPublish publishRuntime;
        try {
            publishRuntime = publisher.preparePublish(nextMatcher, published);
        } catch (IllegalArgumentException ex) {
            recordRejection(operationId, requestHash, OperationStatus.REJECTED, ex.getMessage());
            throw ex;
        }

        int nextRevision = revision + 1;
        long now = routeOverlayStore.operations().now();
        try {
            routeOverlayStore.operations().commit(
                    currentState(),
                    new RouteOverlayStore.AppliedState(nextRevision, operationId, now, published),
                    receipt(operationId, requestHash, OperationStatus.APPLIED, nextRevision, message, now, published));
        } catch (RuntimeException | Error ex) {
            publishRuntime.abort();
            throw ex;
        }

        routeMatcherRef.set(nextMatcher);
        publishRuntime.commit();

        revision = nextRevision;
        appliedOperationId = operationId == null ? "" : operationId;
        pushHistory(new VersionedRoutes(nextRevision, published));
        publishSyncEventQuietly(this.configSyncBus, syncTopic, nextRevision);
        log.info("路由已热更新, count={}, revision={}, operationId={}, overlay={}",
                published.size(), nextRevision, appliedOperationId, routeOverlayStore.getPath().toAbsolutePath());
        return new RouteChangeResult("APPLIED", nextRevision, appliedOperationId, message, published);
    }

    private void onRemoteSyncEvent(ConfigSyncEvent event) {
        if (event == null) {
            return;
        }
        ConfigSyncBus bus = this.configSyncBus;
        if (bus != null && event.isFrom(bus.nodeId())) {
            return;
        }
        if (!ConfigSyncEvent.TOPIC_ROUTES.equals(event.topic())
                && !ConfigSyncEvent.TOPIC_PLUGINS.equals(event.topic())) {
            return;
        }
        if (event.revision() <= getRevision()) {
            return;
        }
        scheduleAsyncReload(event);
    }

    private void scheduleAsyncReload(ConfigSyncEvent event) {
        ExecutorService executor = this.reloadExecutor;
        if (executor == null || executor.isShutdown()) {
            return;
        }
        if (!reloadQueued.compareAndSet(false, true)) {
            return;
        }
        try {
            executor.execute(() -> {
                try {
                    while (true) {
                        reloadQueued.set(false);
                        reloadFromStore();
                        if (!reloadQueued.get()) {
                            break;
                        }
                    }
                } catch (Throwable ex) {
                    log.warn("处理远端配置同步事件并重载失败: eventId={}, topic={}, revision={}, reason={}",
                            event.eventId(), event.topic(), event.revision(), ex.getMessage(), ex);
                }
            });
        } catch (RuntimeException ex) {
            reloadQueued.set(false);
            log.debug("提交远端配置重载任务失败: {}", ex.getMessage());
        }
    }

    private void publishSyncEventQuietly(ConfigSyncBus bus, String topic, long targetRevision) {
        if (bus == null) {
            return;
        }
        try {
            bus.publish(ConfigSyncEvent.create(bus.nodeId(), topic, targetRevision));
        } catch (RuntimeException ex) {
            log.warn("广播多节点配置同步事件失败（不影响本地已提交变更）: topic={}, revision={}, reason={}",
                    topic, targetRevision, ex.getMessage());
        }
    }

    private void rejectInvalidatedIsolations(List<RouteConfig> candidate) {
        for (var isolation : instanceIsolationStore.list()) {
            if (!isolation.active()) {
                continue;
            }
            var key = isolation.key();
            boolean retained = candidate.stream().anyMatch(route ->
                    key.routeUid().equals(route.getResourceUid())
                            && key.generation() == route.getGeneration()
                            && key.routeId().equals(route.getId())
                            && route.getTargets() != null
                            && route.getTargets().stream().anyMatch(target ->
                                    key.serviceName().equals(target.serviceName())
                                            && (target.group() == null || target.group().isBlank()
                                                    || key.group().equals(target.group()))));
            if (!retained) {
                throw new ManageApiException(HttpResponseStatus.CONFLICT,
                        "活动实例隔离期间不能删除或修改对应路由；先恢复实例流量，再重试",
                        Map.of("code", "ACTIVE_INSTANCE_ISOLATION", "routeId", key.routeId(),
                                "instanceId", key.instanceId()));
            }
        }
    }

    /** 回执查询先于当前资源定位：后续删除/改名不能破坏原操作的重放。 */
    private RouteChangeResult replayOf(String operationId, String requestHash) {
        Checks.isTrue(operationId != null && !operationId.isBlank() && operationId.length() <= 200,
                () -> new IllegalArgumentException("operationId 必须为 1~200 字符"));
        RouteOperationStore.Receipt record = routeOverlayStore.operations().find(operationId);
        if (record == null) {
            if (operationId.equals(appliedOperationId)) {
                throw new ManageApiException(HttpResponseStatus.CONFLICT,
                        "旧 overlay 只有最新操作号，没有参数摘要；不能证明重试安全，请人工对账",
                        Map.of("code", "LEGACY_OPERATION_UNKNOWN", "currentRevision", revision));
            }
            return null;
        }
        if (!record.requestHash().equals(requestHash)) {
            throw new ManageApiException(HttpResponseStatus.CONFLICT, "同一 operationId 的请求参数不一致",
                    Map.of("code", "OPERATION_PARAMETER_MISMATCH", "currentRevision", revision));
        }
        if (record.expired(routeOverlayStore.operations().now())) {
            throw new ManageApiException(HttpResponseStatus.CONFLICT, "操作回执已过期，禁止再次执行；请人工对账",
                    Map.of("code", "OPERATION_EXPIRED", "currentRevision", revision));
        }
        if (!"APPLIED".equals(record.status())) {
            throw new ManageApiException(
                    "CONFLICT".equals(record.status()) ? HttpResponseStatus.CONFLICT : HttpResponseStatus.BAD_REQUEST,
                    record.message(),
                    Map.of("currentRevision", revision, "operationStatus", record.status(),
                            "requestHash", record.requestHash()));
        }
        return new RouteChangeResult("REPLAYED", record.revision(), record.operationId(),
                "该操作已执行过，返回原始结果；当前状态请重新读取路由", record.routes());
    }

    private static String requestHash(String type, int expectedRevision, Object parameters) {
        Checks.isTrue(expectedRevision >= 0, () -> new IllegalArgumentException("revision 不能为负数"));
        try {
            byte[] digest = MessageDigest.getInstance("SHA-256").digest(
                    JsonCodec.toJson(List.of("route-operation-v1", type, expectedRevision, parameters))
                            .getBytes(StandardCharsets.UTF_8));
            return HexFormat.of().formatHex(digest);
        } catch (NoSuchAlgorithmException ex) {
            throw new IllegalStateException(ex);
        }
    }

    private RouteOverlayStore.AppliedState currentState() {
        return new RouteOverlayStore.AppliedState(revision, appliedOperationId, 0, getRouteMatcher().listRoutes());
    }

    private static RouteOperationStore.Receipt receipt(
            String operationId, String hash, OperationStatus status,
            int resultRevision, String message, long now, List<RouteConfig> routes) {
        return new RouteOperationStore.Receipt(operationId, hash, status.name(), resultRevision, message,
                now, Math.addExact(now, RouteOperationStore.RECEIPT_RETENTION_MILLIS), routes);
    }

    private void recordRejection(String operationId, String hash, OperationStatus status, String message) {
        long now = routeOverlayStore.operations().now();
        routeOverlayStore.operations().commit(currentState(), currentState(),
                receipt(operationId, hash, status, revision, message, now, List.of()));
    }

    private void pushHistory(VersionedRoutes snapshot) {
        history.addLast(snapshot);
        while (history.size() > MAX_APPLIED_HISTORY) {
            history.removeFirst();
        }
    }

    private List<RouteConfig> routesAt(int targetRevision) {
        for (VersionedRoutes entry : history) {
            if (entry.revision() == targetRevision) {
                return entry.routes();
            }
        }
        return null;
    }

    /** 同 ID 编辑保留当前身份；删除后重建生成新 UID，禁止客户端复用历史 UID。 */
    private static void assignIdentities(List<RouteConfig> routes, List<RouteConfig> current, boolean restoring) {
        for (RouteConfig route : routes) {
            RouteConfig previous = current.stream().filter(existing ->
                    existing.getId() != null ? existing.getId().equals(route.getId())
                            : existing.getBusinessPrefix().equals(route.getBusinessPrefix()))
                    .findFirst().orElse(null);
            if (previous != null) {
                route.setResourceUid(previous.getResourceUid());
                boolean unchanged = RouteOverlayStore.toRow(previous).equals(RouteOverlayStore.toRow(route));
                route.setGeneration(unchanged ? previous.getGeneration() : Math.addExact(previous.getGeneration(), 1));
            } else if (!restoring || route.getResourceUid() == null || route.getResourceUid().isBlank()) {
                route.setResourceUid(UUID.randomUUID().toString());
                route.setGeneration(1);
            }
        }
    }
}
