package com.rover.gateway.core.health;

import com.rover.common.constants.HttpConstants;
import com.rover.common.model.ServiceInstance;
import com.rover.common.util.Checks;
import com.rover.gateway.core.config.GatewaySystemProperties;
import com.rover.gateway.core.tls.OutboundTlsSupport;
import java.io.IOException;
import java.io.InputStream;
import java.net.HttpURLConnection;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.net.URL;
import javax.net.ssl.HttpsURLConnection;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.ThreadFactory;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Supplier;
import lombok.extern.slf4j.Slf4j;

/**
 * 后台主动健康检查调度器：在独立守护调度线程与有界探测线程池中周期性探测所有唯一 {@code host:port} 上游实例，
 * 绝不占用 Netty EventLoop 线程，并在 {@link #close()} 时干净销毁全部后台线程。
 */
@Slf4j
public final class ActiveHealthChecker implements AutoCloseable {

    private static final int MIN_PROBE_WORKERS = 2;
    private static final int MAX_PROBE_WORKERS = 8;
    private static final int PROBE_QUEUE_CAPACITY = 1_024;
    private static final long WORKER_KEEP_ALIVE_SECONDS = 30L;
    private static final long SHUTDOWN_AWAIT_MILLIS = 1_000L;
    private static final String METADATA_SCHEME = "scheme";
    private static final String USER_AGENT = "rover-gateway-health-probe";

    private final HealthCheckSettings settings;
    private final InstanceHealthTracker tracker;
    private final Supplier<List<ServiceInstance>> targetSupplier;
    private final OutboundTlsSupport.Holder outboundTls = OutboundTlsSupport.resolveOrDefault();
    private final AtomicBoolean started = new AtomicBoolean(false);
    private final AtomicBoolean closed = new AtomicBoolean(false);

    private volatile ScheduledExecutorService scheduler;
    private volatile ThreadPoolExecutor probePool;
    private volatile ScheduledFuture<?> scheduledTask;

    public ActiveHealthChecker(
            HealthCheckSettings settings,
            InstanceHealthTracker tracker,
            Supplier<List<ServiceInstance>> targetSupplier) {
        this.settings = settings == null ? HealthCheckSettings.defaults() : settings;
        this.tracker = Checks.isNotNull(tracker, () -> new IllegalArgumentException("healthTracker 不能为空"));
        this.targetSupplier = Checks.isNotNull(targetSupplier, () -> new IllegalArgumentException("targetSupplier 不能为空"));
    }

    /** 启动周期性主动探测；配置未开启时直接跳过且不创建任何线程，重复调用幂等。 */
    public synchronized void start() {
        if (!settings.enabled()) {
            log.debug("主动健康检查未开启 (enabled=false)，跳过启动");
            return;
        }
        if (closed.get()) {
            throw new IllegalStateException("ActiveHealthChecker 已关闭，无法重新启动");
        }
        if (!started.compareAndSet(false, true)) {
            return;
        }
        this.scheduler = Executors.newSingleThreadScheduledExecutor(
                daemonThreadFactory("rover-health-scheduler"));
        this.probePool = createProbePool();
        this.scheduledTask = this.scheduler.scheduleWithFixedDelay(
                this::runProbeRoundSafely, 0L, settings.intervalMillis(), TimeUnit.MILLISECONDS);
        log.info("主动健康检查已启动: type={}, httpPath={}, intervalMillis={}, timeoutMillis={}, "
                        + "unhealthyThreshold={}, healthyThreshold={}",
                settings.type(), settings.httpPath(), settings.intervalMillis(), settings.timeoutMillis(),
                settings.unhealthyThreshold(), settings.healthyThreshold());
    }

    /** 当前调度器是否处于运行态。 */
    public boolean isRunning() {
        return started.get() && !closed.get();
    }

    /** 执行一轮全量去重目标探测（供调度线程定时触发，也可用于同步测试）。 */
    public void probeOnce() {
        if (closed.get()) {
            return;
        }
        Map<String, ProbeTarget> targets = collectUniqueTargets();
        if (targets.isEmpty()) {
            return;
        }
        ThreadPoolExecutor pool = this.probePool;
        if (pool == null || pool.isShutdown()) {
            for (ProbeTarget target : targets.values()) {
                if (closed.get()) {
                    return;
                }
                applyProbeOutcome(target.hostPort(), probeTarget(target));
            }
            return;
        }
        dispatchParallelRound(pool, targets);
    }

    /** 停止定时调度与探测工作池并等待线程退出，幂等安全。 */
    @Override
    public synchronized void close() {
        if (!closed.compareAndSet(false, true)) {
            return;
        }
        ScheduledFuture<?> currentTask = this.scheduledTask;
        if (currentTask != null) {
            currentTask.cancel(true);
        }
        shutdownExecutor(this.scheduler);
        shutdownExecutor(this.probePool);
    }

    private void runProbeRoundSafely() {
        try {
            probeOnce();
        } catch (Throwable ex) {
            if (!closed.get()) {
                log.warn("主动健康检查轮次执行异常", ex);
            }
        }
    }

    private void dispatchParallelRound(ThreadPoolExecutor pool, Map<String, ProbeTarget> targets) {
        List<PendingProbe> pending = new ArrayList<>(targets.size());
        for (ProbeTarget target : targets.values()) {
            if (closed.get()) {
                return;
            }
            try {
                Future<Boolean> future = pool.submit(() -> probeTarget(target));
                pending.add(new PendingProbe(target.hostPort(), future));
            } catch (RejectedExecutionException ex) {
                log.debug("健康检查工作池饱和，跳过本轮探测: target={}", target.hostPort());
            }
        }

        long roundDeadlineNanos = System.nanoTime()
                + TimeUnit.MILLISECONDS.toNanos(Math.max(settings.timeoutMillis() * 2L, settings.timeoutMillis() + 500L));
        for (PendingProbe item : pending) {
            if (closed.get()) {
                item.future().cancel(true);
                continue;
            }
            long remainingNanos = Math.max(1L, roundDeadlineNanos - System.nanoTime());
            boolean alive;
            try {
                alive = Boolean.TRUE.equals(item.future().get(remainingNanos, TimeUnit.NANOSECONDS));
            } catch (TimeoutException ex) {
                item.future().cancel(true);
                alive = false;
            } catch (InterruptedException ex) {
                item.future().cancel(true);
                Thread.currentThread().interrupt();
                return;
            } catch (ExecutionException | RuntimeException ex) {
                alive = false;
            }
            if (!closed.get()) {
                applyProbeOutcome(item.hostPort(), alive);
            }
        }
    }

    private void applyProbeOutcome(String hostPort, boolean alive) {
        if (alive) {
            tracker.recordSuccess(hostPort);
        } else {
            tracker.recordFailure(hostPort);
        }
    }

    private Map<String, ProbeTarget> collectUniqueTargets() {
        List<ServiceInstance> instances;
        try {
            instances = targetSupplier.get();
        } catch (RuntimeException ex) {
            log.warn("收集主动健康检查目标失败", ex);
            return Map.of();
        }
        if (instances == null || instances.isEmpty()) {
            return Map.of();
        }
        Map<String, ProbeTarget> unique = new LinkedHashMap<>(instances.size());
        for (ServiceInstance instance : instances) {
            if (instance == null || instance.getHost() == null || instance.getHost().isBlank()) {
                continue;
            }
            int port = instance.getPort();
            if (port <= 0 || port > 65535) {
                continue;
            }
            String host = instance.getHost().trim();
            String hostPort = host + ":" + port;
            unique.putIfAbsent(hostPort, new ProbeTarget(hostPort, host, port, resolveScheme(instance)));
        }
        return unique;
    }

    private boolean probeTarget(ProbeTarget target) {
        if (settings.type() == HealthCheckSettings.Type.HTTP) {
            return probeHttp(target);
        }
        return probeTcp(target);
    }

    private boolean probeTcp(ProbeTarget target) {
        try (Socket socket = new Socket()) {
            socket.connect(new InetSocketAddress(target.host(), target.port()), settings.timeoutMillis());
            return true;
        } catch (IOException | RuntimeException ex) {
            log.debug("TCP 健康检查失败: target={}, error={}", target.hostPort(), ex.getMessage());
            return false;
        }
    }

    private boolean probeHttp(ProbeTarget target) {
        HttpURLConnection conn = null;
        try {
            String urlStr = target.scheme() + "://" + formatHost(target.host()) + ":"
                    + target.port() + settings.httpPath();
            conn = (HttpURLConnection) new URL(urlStr).openConnection();
            if (conn instanceof HttpsURLConnection httpsConn) {
                outboundTls.configureHttpsConnection(httpsConn);
            }
            conn.setRequestMethod(HttpConstants.METHOD_GET);
            conn.setConnectTimeout(settings.timeoutMillis());
            conn.setReadTimeout(settings.timeoutMillis());
            conn.setInstanceFollowRedirects(false);
            conn.setUseCaches(false);
            conn.setRequestProperty("Connection", "close");
            conn.setRequestProperty("User-Agent", USER_AGENT);
            int statusCode = conn.getResponseCode();
            drainQuietly(statusCode >= 400 ? conn.getErrorStream() : conn.getInputStream());
            return settings.isExpectedStatus(statusCode);
        } catch (IOException | RuntimeException ex) {
            log.debug("HTTP 健康检查失败: target={}, path={}, error={}",
                    target.hostPort(), settings.httpPath(), ex.getMessage());
            return false;
        } finally {
            if (conn != null) {
                conn.disconnect();
            }
        }
    }

    private static void drainQuietly(InputStream stream) {
        if (stream == null) {
            return;
        }
        try (InputStream in = stream) {
            byte[] buf = new byte[256];
            // 仅消耗少量响应头/体以确保连接正常回收，避免大响应体拖慢探针。
            in.read(buf);
        } catch (IOException ignored) {
            // 忽略关闭期间读异常
        }
    }

    private static String resolveScheme(ServiceInstance instance) {
        Map<String, String> metadata = instance.getMetadata();
        if (metadata != null) {
            String scheme = metadata.get(METADATA_SCHEME);
            if (GatewaySystemProperties.isTlsScheme(scheme)) {
                return HttpConstants.SCHEME_HTTPS;
            }
        }
        return HttpConstants.SCHEME_HTTP;
    }

    private static String formatHost(String host) {
        return host.indexOf(':') >= 0 && !host.startsWith("[") ? "[" + host + "]" : host;
    }

    private static ThreadPoolExecutor createProbePool() {
        int workers = Math.min(MAX_PROBE_WORKERS, Math.max(MIN_PROBE_WORKERS, Runtime.getRuntime().availableProcessors()));
        ThreadPoolExecutor pool = new ThreadPoolExecutor(
                workers,
                workers,
                WORKER_KEEP_ALIVE_SECONDS,
                TimeUnit.SECONDS,
                new LinkedBlockingQueue<>(PROBE_QUEUE_CAPACITY),
                daemonThreadFactory("rover-health-probe"));
        pool.allowCoreThreadTimeOut(true);
        return pool;
    }

    private static ThreadFactory daemonThreadFactory(String prefix) {
        AtomicInteger seq = new AtomicInteger(1);
        return runnable -> {
            String name = "rover-health-scheduler".equals(prefix)
                    ? prefix
                    : prefix + "-" + seq.getAndIncrement();
            Thread thread = new Thread(runnable, name);
            thread.setDaemon(true);
            return thread;
        };
    }

    private static void shutdownExecutor(ExecutorService executor) {
        if (executor == null) {
            return;
        }
        executor.shutdownNow();
        try {
            executor.awaitTermination(SHUTDOWN_AWAIT_MILLIS, TimeUnit.MILLISECONDS);
        } catch (InterruptedException ex) {
            Thread.currentThread().interrupt();
        }
    }

    private record ProbeTarget(String hostPort, String host, int port, String scheme) {
    }

    private record PendingProbe(String hostPort, Future<Boolean> future) {
    }
}
