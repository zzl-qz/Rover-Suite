package com.rover.gateway.core.proxy;

import io.netty.channel.Channel;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.TimeUnit;
import java.util.function.Predicate;

/**
 * 当前存活的 SSE / WebSocket 长连接登记表。
 *
 * 长连接一旦建立，路由和实例的后续变化默认碰不到它：实例下线、被隔离、路由被删之后，
 * 旧连接还会一直连着旧后端，滚动发布要等它们自己断开。登记表让运行时能按条件找到这些连接，
 * 通知它们优雅结束（SSE 正常收尾，WebSocket 发 Close 1001），客户端自动重连后会按新路由走。
 */
public final class LongLivedRegistry {

    public enum Kind { SSE, WEBSOCKET }

    /** 对外可见的只读视图。 */
    public record Entry(Kind kind, ProxyOptions.StreamOwner owner, String hostPort, long startedAtMillis) {
    }

    private record Item(Entry entry, Channel eventChannel, Runnable closer) {
    }

    /** 登记凭证；连接结束时调用 {@link #release()}，重复调用无副作用。 */
    public final class Registration {
        private final long id;

        private Registration(long id) {
            this.id = id;
        }

        public void release() {
            items.remove(id);
        }
    }

    private final Map<Long, Item> items = new ConcurrentHashMap<>();
    private final Predicate<Entry> routeIsCurrent;
    private long sequence;
    private volatile boolean accepting = true;

    public LongLivedRegistry() {
        this(entry -> true);
    }

    LongLivedRegistry(Predicate<Entry> routeIsCurrent) {
        this.routeIsCurrent = routeIsCurrent;
    }

    /**
     * @param closer 优雅结束这条连接的动作，必须幂等，在登记通道的事件循环上执行
     * @return 登记凭证，停机或路由目标已撤销时返回 null
     */
    Registration register(
            Kind kind, ProxyOptions.StreamOwner owner, String hostPort, Channel eventChannel, Runnable closer) {
        Entry entry = new Entry(kind, owner, hostPort, System.currentTimeMillis());
        synchronized (items) {
            if (!accepting || !routeIsCurrent.test(entry)) {
                return null;
            }
            long id = ++sequence;
            items.put(id, new Item(entry, eventChannel, closer));
            return new Registration(id);
        }
    }

    void stopAccepting() {
        accepting = false;
    }

    public int size() {
        return items.size();
    }

    public List<Entry> snapshot() {
        List<Entry> result = new ArrayList<>(items.size());
        for (Item item : items.values()) {
            result.add(item.entry());
        }
        return result;
    }

    /**
     * 对匹配的连接发起优雅结束。
     *
     * @param jitterMillis 每条连接在 [0, jitterMillis] 内随机延迟后再结束，
     *                     避免几百个客户端在同一时刻重连打到新实例上
     * @return 命中的连接数
     */
    public int drain(Predicate<Entry> filter, long jitterMillis) {
        List<Item> current;
        synchronized (items) {
            // 等待仍按旧路由通过检查的登记完成，再取排空快照。
            current = List.copyOf(items.values());
        }
        int matched = 0;
        for (Item item : current) {
            if (!filter.test(item.entry())) {
                continue;
            }
            matched++;
            Channel channel = item.eventChannel();
            if (channel == null || !channel.isActive()) {
                continue;
            }
            long delay = jitterMillis <= 0 ? 0 : ThreadLocalRandom.current().nextLong(jitterMillis + 1);
            try {
                if (delay == 0) {
                    channel.eventLoop().execute(item.closer());
                } else {
                    channel.eventLoop().schedule(item.closer(), delay, TimeUnit.MILLISECONDS);
                }
            } catch (RuntimeException rejected) {
                // 事件循环已终止，连接也已被一并关闭。
            }
        }
        return matched;
    }

    /** host:port，端口缺省按 80；和路由层 hostPortOf(instance) 的口径一致。 */
    static String hostPortOf(String url) {
        try {
            java.net.URI uri = java.net.URI.create(url);
            int port = uri.getPort() > 0 ? uri.getPort() : 80;
            return uri.getHost() + ":" + port;
        } catch (RuntimeException invalid) {
            return "";
        }
    }
}
