package com.rover.gateway.core.sync;

import com.rover.common.util.Checks;
import com.rover.gateway.core.redis.AsyncRedisClient;
import com.rover.gateway.core.redis.RedisClientOptions;
import com.rover.gateway.core.redis.RedisPubSubSubscriber;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import lombok.extern.slf4j.Slf4j;

/**
 * 基于 Phase 1 零依赖异步 Netty Redis 客户端（{@link AsyncRedisClient}）的多节点实时配置广播总线。
 *
 * <p>复用 {@link AsyncRedisClient#publish(String, String)} 发出变更通知，并建立独立
 * {@link RedisPubSubSubscriber} 长连接持续监听目标频道（断线后由订阅器自动指数退避重连并重订阅）。
 */
@Slf4j
public final class RedisConfigSyncBus extends AbstractConfigSyncBus {

    private final AsyncRedisClient redisClient;
    private final boolean ownsClient;
    private final AtomicReference<RedisPubSubSubscriber> subscriberRef = new AtomicReference<>();
    private final AtomicReference<ScheduledExecutorService> retryExecutorRef = new AtomicReference<>();
    private final AtomicReference<ScheduledFuture<?>> retryTaskRef = new AtomicReference<>();

    /** 复用外部已创建的 {@link AsyncRedisClient}（关闭本总线时不会关闭外部客户端）。 */
    public RedisConfigSyncBus(AsyncRedisClient redisClient, ConfigSyncSettings settings) {
        super(settings);
        this.redisClient = Checks.isNotNull(redisClient, () -> new IllegalArgumentException("AsyncRedisClient 不能为空"));
        this.ownsClient = false;
    }

    /** 按 {@link RedisClientOptions} 创建独立 {@link AsyncRedisClient} 并在关闭时一并释放。 */
    public RedisConfigSyncBus(RedisClientOptions redisOptions, ConfigSyncSettings settings) {
        super(settings);
        Checks.isNotNull(redisOptions, () -> new IllegalArgumentException("RedisClientOptions 不能为空"));
        this.redisClient = new AsyncRedisClient(redisOptions);
        this.ownsClient = true;
    }

    @Override
    public void start() {
        Checks.isTrue(!closed.get(), () -> new IllegalStateException("RedisConfigSyncBus 已关闭，不能重复启动"));
        if (!running.compareAndSet(false, true)) {
            return;
        }
        long waitMillis = Math.max(
                1_000L,
                (long) redisClient.options().connectTimeoutMillis() + redisClient.options().commandTimeoutMillis());
        try {
            connectSubscriberAsync().get(waitMillis, TimeUnit.MILLISECONDS);
        } catch (InterruptedException ex) {
            Thread.currentThread().interrupt();
            log.warn("等待 Redis 配置同步订阅就绪被中断，将转入后台重试: channel={}", settings.channel());
            scheduleInitialRetry(settings.reconnectInitialDelayMillis());
        } catch (Exception ex) {
            log.warn("Redis 配置同步首次订阅失败，将在后台自动重试: channel={}, reason={}",
                    settings.channel(), ex.getMessage());
            scheduleInitialRetry(settings.reconnectInitialDelayMillis());
        }
    }

    /** 异步启动并订阅频道，返回首次订阅确认完成的 Future。 */
    public CompletableFuture<Void> startAsync() {
        Checks.isTrue(!closed.get(), () -> new IllegalStateException("RedisConfigSyncBus 已关闭，不能重复启动"));
        if (!running.compareAndSet(false, true)) {
            return CompletableFuture.completedFuture(null);
        }
        return connectSubscriberAsync();
    }

    @Override
    public void publish(ConfigSyncEvent event) {
        Checks.isNotNull(event, () -> new IllegalArgumentException("ConfigSyncEvent 不能为空"));
        if (closed.get()) {
            return;
        }
        publishAsync(event).whenComplete((receivers, error) -> {
            if (error != null) {
                log.warn("发布 Redis 配置同步事件失败: channel={}, eventId={}, topic={}, revision={}, reason={}",
                        settings.channel(), event.eventId(), event.topic(), event.revision(), error.getMessage());
            } else {
                log.debug("已发布 Redis 配置同步事件: channel={}, eventId={}, topic={}, revision={}, receivers={}",
                        settings.channel(), event.eventId(), event.topic(), event.revision(), receivers);
            }
        });
    }

    /** 异步发布事件并返回收到该消息的 Redis 订阅者数量。 */
    public CompletableFuture<Long> publishAsync(ConfigSyncEvent event) {
        Checks.isNotNull(event, () -> new IllegalArgumentException("ConfigSyncEvent 不能为空"));
        if (closed.get()) {
            return CompletableFuture.completedFuture(0L);
        }
        return redisClient.publish(settings.channel(), event.toJson());
    }

    /** 当前 Pub/Sub 订阅连接是否处于已连接订阅态。 */
    public boolean isSubscribed() {
        RedisPubSubSubscriber subscriber = subscriberRef.get();
        return isRunning() && subscriber != null && subscriber.isConnected();
    }

    @Override
    public void close() {
        if (!closed.compareAndSet(false, true)) {
            return;
        }
        running.set(false);
        ScheduledFuture<?> retryTask = retryTaskRef.getAndSet(null);
        if (retryTask != null) {
            retryTask.cancel(false);
        }
        ScheduledExecutorService retryExecutor = retryExecutorRef.getAndSet(null);
        if (retryExecutor != null) {
            retryExecutor.shutdownNow();
        }
        RedisPubSubSubscriber subscriber = subscriberRef.getAndSet(null);
        if (subscriber != null) {
            subscriber.close();
        }
        clearListeners();
        if (ownsClient) {
            redisClient.close();
        }
    }

    private CompletableFuture<Void> connectSubscriberAsync() {
        if (closed.get() || !running.get()) {
            return CompletableFuture.completedFuture(null);
        }
        return redisClient.subscribe(settings.channel(), this::dispatchRawJson).thenAccept(subscriber -> {
            if (closed.get() || !running.get()) {
                subscriber.close();
                return;
            }
            RedisPubSubSubscriber previous = subscriberRef.getAndSet(subscriber);
            if (previous != null && previous != subscriber) {
                previous.close();
            }
            log.info("Redis 配置同步总线已就绪: nodeId={}, channel={}", nodeId(), settings.channel());
        });
    }

    private void scheduleInitialRetry(long delayMillis) {
        if (closed.get() || !running.get()) {
            return;
        }
        ScheduledExecutorService executor = retryExecutorRef.updateAndGet(existing -> existing != null
                ? existing
                : Executors.newSingleThreadScheduledExecutor(runnable -> {
                    Thread thread = new Thread(runnable, "rover-redis-sync-retry-" + nodeId());
                    thread.setDaemon(true);
                    return thread;
                }));
        long nextDelay = Math.min(settings.reconnectMaxDelayMillis(), Math.max(delayMillis * 2L, delayMillis));
        ScheduledFuture<?> future = executor.schedule(() -> {
            if (closed.get() || !running.get() || isSubscribed()) {
                return;
            }
            connectSubscriberAsync().whenComplete((ignored, error) -> {
                if (error != null && !closed.get() && running.get()) {
                    log.debug("Redis 配置同步重连重试失败，将于 {}ms 后继续: {}", nextDelay, error.getMessage());
                    scheduleInitialRetry(nextDelay);
                }
            });
        }, delayMillis, TimeUnit.MILLISECONDS);
        retryTaskRef.set(future);
    }
}
