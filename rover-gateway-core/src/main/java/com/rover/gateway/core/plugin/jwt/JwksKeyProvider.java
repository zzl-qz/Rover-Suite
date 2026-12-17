package com.rover.gateway.core.plugin.jwt;

import com.rover.common.util.Checks;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Flow;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.ScheduledThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.LongSupplier;
import lombok.extern.slf4j.Slf4j;

/**
 * 非对称公钥提供者：统一抽象静态公钥（PEM/内联 JWKS）与远程自动轮转 JWKS（{@code jwksUri}/{@code oidcIssuer}）。
 *
 * <p>远程模式并发与稳定性保障：
 * <ul>
 *   <li>热路径读公钥通过 {@code volatile} 不可变 {@link JwksKeySet} 快照实现零锁 O(1) 查找；</li>
 *   <li>单飞防击穿（single-flight）：同一时刻至多 1 个远端刷新请求在途，并发未知 {@code kid} 请求共享同一 Future；</li>
 *   <li>最小冷却限频（{@code jwksMinUnknownKidRefreshSeconds}）：防止恶意随机 {@code kid} 洪水击穿远端 JWKS；</li>
 *   <li>刷新失败降级兜底：远端超时/5xx/畸形响应时保留现有密钥表不中断已有合法令牌校验。</li>
 * </ul>
 */
@Slf4j
public final class JwksKeyProvider implements AutoCloseable {

    private static final int MAX_HTTP_BODY_BYTES = 1024 * 1024;
    private static final Duration SHARED_CONNECT_TIMEOUT = Duration.ofSeconds(10);
    private static final int SCHEDULER_THREADS = 2;

    private final boolean dynamic;
    private final URI oidcDiscoveryUri;
    private final long timeoutMs;
    private final long minUnknownKidRefreshNanos;
    private final LongSupplier nanoClock;
    private final AtomicLong keySetVersionGen = new AtomicLong(0L);
    private final Object refreshLock = new Object();

    private volatile JwksKeySet currentKeys;
    private volatile URI activeJwksUri;
    private volatile boolean closed;

    private CompletableFuture<JwksKeySet> inFlightRefresh;
    private boolean hasUnknownKidRefresh;
    private long lastUnknownKidRefreshNanos;
    private ScheduledFuture<?> periodicRefreshTask;

    private JwksKeyProvider(
            boolean dynamic,
            JwksKeySet initialKeys,
            URI fixedJwksUri,
            URI oidcDiscoveryUri,
            long refreshSeconds,
            long timeoutMs,
            long minUnknownKidRefreshSeconds,
            LongSupplier nanoClock) {
        this.dynamic = dynamic;
        this.currentKeys = initialKeys;
        this.activeJwksUri = fixedJwksUri;
        this.oidcDiscoveryUri = oidcDiscoveryUri;
        this.timeoutMs = timeoutMs;
        this.minUnknownKidRefreshNanos = TimeUnit.SECONDS.toNanos(minUnknownKidRefreshSeconds);
        this.nanoClock = nanoClock == null ? System::nanoTime : nanoClock;
        if (dynamic) {
            triggerBackgroundRefresh();
            this.periodicRefreshTask = SharedResources.SCHEDULER.scheduleWithFixedDelay(
                    this::runScheduledRefresh,
                    refreshSeconds,
                    refreshSeconds,
                    TimeUnit.SECONDS);
        }
    }

    /** 创建静态公钥提供者（用于 PEM {@code publicKey} 或内联 {@code jwks}）。 */
    public static JwksKeyProvider staticKeys(List<JwkKey> keys) {
        Checks.isTrue(keys != null && !keys.isEmpty(), () -> new IllegalArgumentException("静态公钥集合不能为空"));
        return new JwksKeyProvider(
                false,
                JwksKeySet.of(keys, 0L),
                null,
                null,
                0L,
                0L,
                0L,
                System::nanoTime);
    }

    /** 创建远程 {@code jwksUri} 自动轮转提供者。 */
    public static JwksKeyProvider remoteJwks(
            URI jwksUri,
            long refreshSeconds,
            long timeoutMs,
            long minUnknownKidRefreshSeconds,
            LongSupplier nanoClock) {
        Checks.isNotNull(jwksUri, () -> new IllegalArgumentException("jwksUri 不能为空"));
        validateRemoteTimings(refreshSeconds, timeoutMs, minUnknownKidRefreshSeconds);
        return new JwksKeyProvider(
                true,
                JwksKeySet.EMPTY,
                jwksUri,
                null,
                refreshSeconds,
                timeoutMs,
                minUnknownKidRefreshSeconds,
                nanoClock);
    }

    /** 创建基于 OIDC {@code /.well-known/openid-configuration} 自动发现的远程 JWKS 提供者。 */
    public static JwksKeyProvider oidcDiscovery(
            URI oidcDiscoveryUri,
            long refreshSeconds,
            long timeoutMs,
            long minUnknownKidRefreshSeconds,
            LongSupplier nanoClock) {
        Checks.isNotNull(oidcDiscoveryUri, () -> new IllegalArgumentException("oidcDiscoveryUri 不能为空"));
        validateRemoteTimings(refreshSeconds, timeoutMs, minUnknownKidRefreshSeconds);
        return new JwksKeyProvider(
                true,
                JwksKeySet.EMPTY,
                null,
                oidcDiscoveryUri,
                refreshSeconds,
                timeoutMs,
                minUnknownKidRefreshSeconds,
                nanoClock);
    }

    /** 无锁获取当前不可变公钥快照。 */
    public JwksKeySet currentKeys() {
        return currentKeys;
    }

    public boolean isDynamic() {
        return dynamic;
    }

    /**
     * 遇到未知 {@code kid}（或尚未加载完成）时尝试触发单飞刷新。
     *
     * @return 若允许刷新或已有在途刷新则返回共享 Future；若处于冷却限频窗口或为静态提供者则返回 {@code null}
     */
    public CompletableFuture<JwksKeySet> refreshOnUnknownKid() {
        if (!dynamic || closed) {
            return null;
        }
        synchronized (refreshLock) {
            if (closed) {
                return null;
            }
            if (inFlightRefresh != null) {
                return inFlightRefresh;
            }
            long nowNanos = nanoClock.getAsLong();
            if (hasUnknownKidRefresh && (nowNanos - lastUnknownKidRefreshNanos) < minUnknownKidRefreshNanos) {
                return null;
            }
            hasUnknownKidRefresh = true;
            lastUnknownKidRefreshNanos = nowNanos;
            return startRefreshLocked();
        }
    }

    /** 主动触发一次后台刷新（若已有在途刷新则复用该单飞 Future）。 */
    public CompletableFuture<JwksKeySet> triggerBackgroundRefresh() {
        if (!dynamic || closed) {
            return CompletableFuture.completedFuture(currentKeys);
        }
        synchronized (refreshLock) {
            if (closed) {
                return CompletableFuture.completedFuture(currentKeys);
            }
            if (inFlightRefresh != null) {
                return inFlightRefresh;
            }
            return startRefreshLocked();
        }
    }

    @Override
    public void close() {
        closed = true;
        ScheduledFuture<?> task = periodicRefreshTask;
        if (task != null) {
            task.cancel(false);
        }
    }

    private void runScheduledRefresh() {
        if (closed) {
            return;
        }
        try {
            triggerBackgroundRefresh();
        } catch (RuntimeException ex) {
            log.warn("定时刷新远程 JWKS 触发异常（uri={}）", describeEndpoint(), ex);
        }
    }

    private CompletableFuture<JwksKeySet> startRefreshLocked() {
        CompletableFuture<JwksKeySet> future = new CompletableFuture<>();
        inFlightRefresh = future;
        CompletableFuture<JwksKeySet> work;
        try {
            work = fetchKeysAsync();
        } catch (RuntimeException ex) {
            work = CompletableFuture.failedFuture(ex);
        }
        work.whenComplete((loaded, err) -> {
            JwksKeySet result = applyRefreshResult(loaded, err);
            synchronized (refreshLock) {
                if (inFlightRefresh == future) {
                    inFlightRefresh = null;
                }
            }
            future.complete(result);
        });
        return future;
    }

    private JwksKeySet applyRefreshResult(JwksKeySet loaded, Throwable err) {
        if (err != null) {
            log.warn("远程 JWKS 刷新失败，保留旧密钥表降级兜底（uri={}）: {}",
                    describeEndpoint(), rootCauseMessage(err));
            if (oidcDiscoveryUri != null) {
                // 下次刷新重新发现 jwks_uri，兼容 IdP 迁移 JWKS 地址场景。
                activeJwksUri = null;
            }
            return currentKeys;
        }
        if (loaded == null || loaded.isEmpty()) {
            log.warn("远程 JWKS 未包含可用非对称验签公钥，保留旧密钥表降级兜底（uri={}）", describeEndpoint());
            return currentKeys;
        }
        JwksKeySet prev = currentKeys;
        if (!prev.hasSameKeys(loaded)) {
            long nextVersion = keySetVersionGen.incrementAndGet();
            JwksKeySet updated = loaded.withVersion(nextVersion);
            currentKeys = updated;
            return updated;
        }
        return prev;
    }

    private CompletableFuture<JwksKeySet> fetchKeysAsync() {
        URI targetJwksUri = activeJwksUri;
        if (targetJwksUri != null) {
            return fetchJwksFromUri(targetJwksUri);
        }
        return fetchStringAsync(oidcDiscoveryUri).thenCompose(discoveryJson -> {
            URI discovered = JwkParser.parseOidcJwksUri(discoveryJson);
            activeJwksUri = discovered;
            return fetchJwksFromUri(discovered);
        });
    }

    private CompletableFuture<JwksKeySet> fetchJwksFromUri(URI jwksUri) {
        return fetchStringAsync(jwksUri).thenApply(json -> {
            List<JwkKey> keys = JwkParser.parseJwksJson(json);
            return JwksKeySet.of(keys, 0L);
        });
    }

    private CompletableFuture<String> fetchStringAsync(URI uri) {
        HttpRequest request = HttpRequest.newBuilder(uri)
                .GET()
                .header("Accept", "application/json")
                .timeout(Duration.ofMillis(timeoutMs))
                .build();
        return SharedResources.HTTP_CLIENT
                .sendAsync(request, responseInfo -> new BoundedBytesBodySubscriber(MAX_HTTP_BODY_BYTES))
                .thenApply(response -> {
                    int status = response.statusCode();
                    if (status < 200 || status >= 300) {
                        throw new IllegalStateException("远程端点返回非 2xx 状态码: HTTP " + status);
                    }
                    return new String(response.body(), StandardCharsets.UTF_8);
                });
    }

    private String describeEndpoint() {
        URI uri = activeJwksUri != null ? activeJwksUri : oidcDiscoveryUri;
        return uri == null ? "<static>" : uri.toString();
    }

    private static void validateRemoteTimings(
            long refreshSeconds,
            long timeoutMs,
            long minUnknownKidRefreshSeconds) {
        Checks.isTrue(refreshSeconds > 0L, () -> new IllegalArgumentException("配置项 'jwksRefreshSeconds' 必须大于 0"));
        Checks.isTrue(timeoutMs > 0L, () -> new IllegalArgumentException("配置项 'jwksTimeoutMs' 必须大于 0"));
        Checks.isTrue(
                minUnknownKidRefreshSeconds >= 0L,
                () -> new IllegalArgumentException("配置项 'jwksMinUnknownKidRefreshSeconds' 不能为负数"));
    }

    private static String rootCauseMessage(Throwable err) {
        Throwable cur = err;
        while (cur.getCause() != null && cur.getCause() != cur) {
            cur = cur.getCause();
        }
        return cur.getMessage() == null ? cur.getClass().getSimpleName() : cur.getMessage();
    }

    /** 进程级懒加载共享守护资源，避免路由热更新频繁创建/泄露 JDK HttpClient 选择器与定时线程。 */
    private static final class SharedResources {

        private static final AtomicInteger HTTP_THREAD_SEQ = new AtomicInteger(1);
        private static final AtomicInteger SCHED_THREAD_SEQ = new AtomicInteger(1);

        private static final ExecutorService HTTP_EXECUTOR = Executors.newCachedThreadPool(runnable -> {
            Thread t = new Thread(runnable, "rover-jwks-http-" + HTTP_THREAD_SEQ.getAndIncrement());
            t.setDaemon(true);
            return t;
        });

        private static final HttpClient HTTP_CLIENT = HttpClient.newBuilder()
                .connectTimeout(SHARED_CONNECT_TIMEOUT)
                .followRedirects(HttpClient.Redirect.NORMAL)
                .executor(HTTP_EXECUTOR)
                .build();

        private static final ScheduledThreadPoolExecutor SCHEDULER = createScheduler();

        private static ScheduledThreadPoolExecutor createScheduler() {
            ScheduledThreadPoolExecutor executor = new ScheduledThreadPoolExecutor(SCHEDULER_THREADS, runnable -> {
                Thread t = new Thread(runnable, "rover-jwks-refresh-" + SCHED_THREAD_SEQ.getAndIncrement());
                t.setDaemon(true);
                return t;
            });
            executor.setRemoveOnCancelPolicy(true);
            return executor;
        }
    }

    /** 有界字节流订阅器：在流式接收阶段即截断超限响应体，防止异常或恶意 JWKS 端点引发内存膨胀。 */
    private static final class BoundedBytesBodySubscriber implements HttpResponse.BodySubscriber<byte[]> {

        private final int maxBytes;
        private final ByteArrayOutputStream buffer = new ByteArrayOutputStream(4096);
        private final CompletableFuture<byte[]> result = new CompletableFuture<>();
        private Flow.Subscription subscription;
        private int totalBytes;

        private BoundedBytesBodySubscriber(int maxBytes) {
            this.maxBytes = maxBytes;
        }

        @Override
        public CompletionStage<byte[]> getBody() {
            return result;
        }

        @Override
        public void onSubscribe(Flow.Subscription subscription) {
            this.subscription = subscription;
            subscription.request(Long.MAX_VALUE);
        }

        @Override
        public void onNext(List<ByteBuffer> items) {
            if (result.isDone()) {
                return;
            }
            for (ByteBuffer item : items) {
                int remaining = item.remaining();
                if (totalBytes + remaining > maxBytes) {
                    if (subscription != null) {
                        subscription.cancel();
                    }
                    result.completeExceptionally(
                            new IOException("远程 JWKS/OIDC 响应体超过最大限制 " + maxBytes + " 字节"));
                    return;
                }
                byte[] chunk = new byte[remaining];
                item.get(chunk);
                buffer.write(chunk, 0, remaining);
                totalBytes += remaining;
            }
        }

        @Override
        public void onError(Throwable throwable) {
            result.completeExceptionally(throwable);
        }

        @Override
        public void onComplete() {
            result.complete(buffer.toByteArray());
        }
    }
}
