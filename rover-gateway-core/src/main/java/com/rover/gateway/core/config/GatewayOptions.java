package com.rover.gateway.core.config;

import com.rover.common.db.DatabaseConfig;
import com.rover.common.spi.plugin.RoutePlugin;
import com.rover.common.spi.plugin.RoutePluginFactory;
import com.rover.common.util.Checks;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.function.Function;

/**
 * Gateway 运行期传输、连接池、流控、全局异步访问日志与多节点配置同步的不可变强类型配置。
 *
 * <p>设计约束：仅在边界入口（{@link #fromSystemProperties()} 或 bootstrap YAML 合并处）
 * 解析环境变量与 {@code -D} 属性；core 内部各组件只消费本对象，不再隐式读写全局 {@code System.properties}。
 */
public record GatewayOptions(
        String ioTransport,
        int bizThreads,
        int maxInflight,
        int inboundIdleTimeoutSeconds,
        int requestIdleTimeoutSeconds,
        boolean dispatchOnEventLoop,
        String proxyOutbound,
        int maxConnectionsPerEventLoop,
        int maxPendingAcquires,
        int outboundIdleTimeoutSeconds,
        int streamIdleTimeoutSeconds,
        int maxSseConnections,
        int maxWebSocketConnections,
        int webSocketMaxFramePayloadBytes,
        long streamDrainJitterMillis,
        long streamReconcileIntervalMillis,
        int maxStreamsPerIp,
        int streamConnectRatePerSecond,
        int streamConnectBurst,
        int streamRetryAfterSeconds,
        List<String> trustedProxies,
        DatabaseConfig storage,
        Map<String, Map<String, Map<String, Object>>> pluginConfigs,
        List<RoutePluginFactory> customPlugins,
        int workerThreads,
        boolean reusePort,
        int tcpFastOpen,
        GlobalAccessLogSettings accessLogSettings,
        GlobalSyncSettings syncSettings) {

    /** 是否启用原生 SO_REUSEPORT（Linux Epoll / macOS KQueue 生效，默认 false）。 */
    public static final String REUSE_PORT_PROPERTY = "rover.gateway.server.reusePort";
    /** TCP_FASTOPEN 队列长度；0=关闭，正数在支持的原生传输下启用。 */
    public static final String TCP_FAST_OPEN_PROPERTY = "rover.gateway.server.tcpFastOpen";

    /** 兼容旧 22 参构造器。 */
    public GatewayOptions(
            String ioTransport, int bizThreads, int maxInflight, int inboundIdleTimeoutSeconds,
            int requestIdleTimeoutSeconds, boolean dispatchOnEventLoop, String proxyOutbound,
            int maxConnectionsPerEventLoop, int maxPendingAcquires, int outboundIdleTimeoutSeconds,
            int streamIdleTimeoutSeconds, int maxSseConnections, int maxWebSocketConnections,
            int webSocketMaxFramePayloadBytes, long streamDrainJitterMillis, long streamReconcileIntervalMillis,
            int maxStreamsPerIp, int streamConnectRatePerSecond, int streamConnectBurst,
            int streamRetryAfterSeconds, List<String> trustedProxies, DatabaseConfig storage) {
        this(ioTransport, bizThreads, maxInflight, inboundIdleTimeoutSeconds, requestIdleTimeoutSeconds,
                dispatchOnEventLoop, proxyOutbound, maxConnectionsPerEventLoop, maxPendingAcquires,
                outboundIdleTimeoutSeconds, streamIdleTimeoutSeconds, maxSseConnections,
                maxWebSocketConnections, webSocketMaxFramePayloadBytes, streamDrainJitterMillis,
                streamReconcileIntervalMillis, maxStreamsPerIp, streamConnectRatePerSecond,
                streamConnectBurst, streamRetryAfterSeconds, trustedProxies, storage,
                Map.of(), List.of(), 0, false, 0,
                GlobalAccessLogSettings.defaults(), GlobalSyncSettings.defaults());
    }

    /** 兼容旧 24 参构造器。 */
    public GatewayOptions(
            String ioTransport, int bizThreads, int maxInflight, int inboundIdleTimeoutSeconds,
            int requestIdleTimeoutSeconds, boolean dispatchOnEventLoop, String proxyOutbound,
            int maxConnectionsPerEventLoop, int maxPendingAcquires, int outboundIdleTimeoutSeconds,
            int streamIdleTimeoutSeconds, int maxSseConnections, int maxWebSocketConnections,
            int webSocketMaxFramePayloadBytes, long streamDrainJitterMillis, long streamReconcileIntervalMillis,
            int maxStreamsPerIp, int streamConnectRatePerSecond, int streamConnectBurst,
            int streamRetryAfterSeconds, List<String> trustedProxies, DatabaseConfig storage,
            Map<String, Map<String, Map<String, Object>>> pluginConfigs,
            List<RoutePluginFactory> customPlugins) {
        this(ioTransport, bizThreads, maxInflight, inboundIdleTimeoutSeconds, requestIdleTimeoutSeconds,
                dispatchOnEventLoop, proxyOutbound, maxConnectionsPerEventLoop, maxPendingAcquires,
                outboundIdleTimeoutSeconds, streamIdleTimeoutSeconds, maxSseConnections,
                maxWebSocketConnections, webSocketMaxFramePayloadBytes, streamDrainJitterMillis,
                streamReconcileIntervalMillis, maxStreamsPerIp, streamConnectRatePerSecond,
                streamConnectBurst, streamRetryAfterSeconds, trustedProxies, storage,
                pluginConfigs, customPlugins, 0, false, 0,
                GlobalAccessLogSettings.defaults(), GlobalSyncSettings.defaults());
    }

    /** 兼容旧 25 参构造器。 */
    public GatewayOptions(
            String ioTransport, int bizThreads, int maxInflight, int inboundIdleTimeoutSeconds,
            int requestIdleTimeoutSeconds, boolean dispatchOnEventLoop, String proxyOutbound,
            int maxConnectionsPerEventLoop, int maxPendingAcquires, int outboundIdleTimeoutSeconds,
            int streamIdleTimeoutSeconds, int maxSseConnections, int maxWebSocketConnections,
            int webSocketMaxFramePayloadBytes, long streamDrainJitterMillis, long streamReconcileIntervalMillis,
            int maxStreamsPerIp, int streamConnectRatePerSecond, int streamConnectBurst,
            int streamRetryAfterSeconds, List<String> trustedProxies, DatabaseConfig storage,
            Map<String, Map<String, Map<String, Object>>> pluginConfigs,
            List<RoutePluginFactory> customPlugins, int workerThreads) {
        this(ioTransport, bizThreads, maxInflight, inboundIdleTimeoutSeconds, requestIdleTimeoutSeconds,
                dispatchOnEventLoop, proxyOutbound, maxConnectionsPerEventLoop, maxPendingAcquires,
                outboundIdleTimeoutSeconds, streamIdleTimeoutSeconds, maxSseConnections,
                maxWebSocketConnections, webSocketMaxFramePayloadBytes, streamDrainJitterMillis,
                streamReconcileIntervalMillis, maxStreamsPerIp, streamConnectRatePerSecond,
                streamConnectBurst, streamRetryAfterSeconds, trustedProxies, storage,
                pluginConfigs, customPlugins, workerThreads, false, 0,
                GlobalAccessLogSettings.defaults(), GlobalSyncSettings.defaults());
    }

    /** 兼容旧 27 参构造器（未配置 accessLogSettings / syncSettings）。 */
    public GatewayOptions(
            String ioTransport, int bizThreads, int maxInflight, int inboundIdleTimeoutSeconds,
            int requestIdleTimeoutSeconds, boolean dispatchOnEventLoop, String proxyOutbound,
            int maxConnectionsPerEventLoop, int maxPendingAcquires, int outboundIdleTimeoutSeconds,
            int streamIdleTimeoutSeconds, int maxSseConnections, int maxWebSocketConnections,
            int webSocketMaxFramePayloadBytes, long streamDrainJitterMillis, long streamReconcileIntervalMillis,
            int maxStreamsPerIp, int streamConnectRatePerSecond, int streamConnectBurst,
            int streamRetryAfterSeconds, List<String> trustedProxies, DatabaseConfig storage,
            Map<String, Map<String, Map<String, Object>>> pluginConfigs,
            List<RoutePluginFactory> customPlugins, int workerThreads, boolean reusePort, int tcpFastOpen) {
        this(ioTransport, bizThreads, maxInflight, inboundIdleTimeoutSeconds, requestIdleTimeoutSeconds,
                dispatchOnEventLoop, proxyOutbound, maxConnectionsPerEventLoop, maxPendingAcquires,
                outboundIdleTimeoutSeconds, streamIdleTimeoutSeconds, maxSseConnections,
                maxWebSocketConnections, webSocketMaxFramePayloadBytes, streamDrainJitterMillis,
                streamReconcileIntervalMillis, maxStreamsPerIp, streamConnectRatePerSecond,
                streamConnectBurst, streamRetryAfterSeconds, trustedProxies, storage,
                pluginConfigs, customPlugins, workerThreads, reusePort, tcpFastOpen,
                GlobalAccessLogSettings.defaults(), GlobalSyncSettings.defaults());
    }

    public GatewayOptions {
        ioTransport = normalizeOrDefault(ioTransport, "auto");
        bizThreads = GatewayDefaults.positiveOrDefault(bizThreads, GatewayDefaults.defaultBizThreads());
        maxInflight = GatewayDefaults.positiveOrDefault(maxInflight, GatewayDefaults.defaultMaxInflight());
        inboundIdleTimeoutSeconds = GatewayDefaults.positiveOrDefault(
                inboundIdleTimeoutSeconds, GatewayDefaults.INBOUND_IDLE_TIMEOUT_SECONDS);
        requestIdleTimeoutSeconds = GatewayDefaults.positiveOrDefault(
                requestIdleTimeoutSeconds, GatewayDefaults.REQUEST_IDLE_TIMEOUT_SECONDS);
        proxyOutbound = normalizeOrDefault(proxyOutbound, "netty");
        maxConnectionsPerEventLoop = GatewayDefaults.positiveOrDefault(
                maxConnectionsPerEventLoop, GatewayDefaults.MAX_CONNECTIONS_PER_EVENT_LOOP);
        maxPendingAcquires = GatewayDefaults.positiveOrDefault(
                maxPendingAcquires, GatewayDefaults.MAX_PENDING_ACQUIRES);
        outboundIdleTimeoutSeconds = GatewayDefaults.positiveOrDefault(
                outboundIdleTimeoutSeconds, GatewayDefaults.OUTBOUND_IDLE_TIMEOUT_SECONDS);
        streamIdleTimeoutSeconds = Math.max(0, streamIdleTimeoutSeconds);
        maxSseConnections = GatewayDefaults.positiveOrDefault(
                maxSseConnections, GatewayDefaults.defaultMaxSseConnections());
        maxWebSocketConnections = GatewayDefaults.positiveOrDefault(
                maxWebSocketConnections, GatewayDefaults.defaultMaxWebSocketConnections());
        webSocketMaxFramePayloadBytes = GatewayDefaults.positiveOrDefault(
                webSocketMaxFramePayloadBytes, GatewayDefaults.WEBSOCKET_MAX_FRAME_PAYLOAD_BYTES);
        streamDrainJitterMillis = Math.max(0L, streamDrainJitterMillis);
        streamReconcileIntervalMillis = Math.max(0L, streamReconcileIntervalMillis);
        maxStreamsPerIp = GatewayDefaults.positiveOrDefault(maxStreamsPerIp, GatewayDefaults.MAX_STREAMS_PER_IP);
        streamConnectRatePerSecond = Math.max(0, streamConnectRatePerSecond);
        streamConnectBurst = Math.max(0, streamConnectBurst);
        streamRetryAfterSeconds = GatewayDefaults.positiveOrDefault(
                streamRetryAfterSeconds, GatewayDefaults.STREAM_RETRY_AFTER_SECONDS);
        trustedProxies = trustedProxies == null ? List.of() : List.copyOf(trustedProxies);
        pluginConfigs = copyPluginConfigs(pluginConfigs);
        customPlugins = customPlugins == null || customPlugins.isEmpty() ? List.of() : List.copyOf(customPlugins);
        workerThreads = Math.max(0, workerThreads);
        tcpFastOpen = Math.max(0, tcpFastOpen);
        accessLogSettings = accessLogSettings == null ? GlobalAccessLogSettings.defaults() : accessLogSettings;
        syncSettings = syncSettings == null ? GlobalSyncSettings.defaults() : syncSettings;
    }

    /** 全出厂默认值，不读取任何 JVM 系统属性。 */
    public static GatewayOptions defaults() {
        return builder().build();
    }

    /**
     * 边界入口：从 JVM {@code -D} 系统属性与默认值合并构造一份快照。
     */
    public static GatewayOptions fromSystemProperties() {
        return builder()
                .ioTransport(System.getProperty(GatewaySystemProperties.IO_TRANSPORT, "auto"))
                .workerThreads(Integer.getInteger(GatewaySystemProperties.WORKER_THREADS, 0))
                .reusePort(Boolean.parseBoolean(System.getProperty(REUSE_PORT_PROPERTY, "false")))
                .tcpFastOpen(Integer.getInteger(TCP_FAST_OPEN_PROPERTY, 0))
                .bizThreads(GatewayDefaults.intPropertyOrDefault(
                        GatewaySystemProperties.BIZ_THREADS, GatewayDefaults.defaultBizThreads()))
                .maxInflight(GatewayDefaults.intPropertyOrDefault(
                        GatewaySystemProperties.MAX_INFLIGHT, GatewayDefaults.defaultMaxInflight()))
                .inboundIdleTimeoutSeconds(GatewayDefaults.intPropertyOrDefault(
                        GatewaySystemProperties.INBOUND_IDLE_TIMEOUT_SECONDS,
                        GatewayDefaults.INBOUND_IDLE_TIMEOUT_SECONDS))
                .requestIdleTimeoutSeconds(GatewayDefaults.intPropertyOrDefault(
                        GatewaySystemProperties.REQUEST_IDLE_TIMEOUT_SECONDS,
                        GatewayDefaults.REQUEST_IDLE_TIMEOUT_SECONDS))
                .dispatchOnEventLoop(Boolean.parseBoolean(
                        System.getProperty(GatewaySystemProperties.DISPATCH_ON_EVENT_LOOP, "false")))
                .proxyOutbound(System.getProperty(GatewaySystemProperties.PROXY_OUTBOUND, "netty"))
                .maxConnectionsPerEventLoop(GatewayDefaults.intPropertyOrDefault(
                        GatewaySystemProperties.MAX_CONNECTIONS_PER_EVENT_LOOP,
                        GatewayDefaults.MAX_CONNECTIONS_PER_EVENT_LOOP))
                .maxPendingAcquires(GatewayDefaults.intPropertyOrDefault(
                        GatewaySystemProperties.MAX_PENDING_ACQUIRES,
                        GatewayDefaults.MAX_PENDING_ACQUIRES))
                .outboundIdleTimeoutSeconds(GatewayDefaults.intPropertyOrDefault(
                        GatewaySystemProperties.OUTBOUND_IDLE_TIMEOUT_SECONDS,
                        GatewayDefaults.OUTBOUND_IDLE_TIMEOUT_SECONDS))
                .streamIdleTimeoutSeconds(Integer.getInteger(
                        GatewaySystemProperties.STREAM_IDLE_TIMEOUT_SECONDS,
                        GatewayDefaults.STREAM_IDLE_TIMEOUT_SECONDS))
                .maxSseConnections(GatewayDefaults.intPropertyOrDefault(
                        GatewaySystemProperties.MAX_SSE_CONNECTIONS,
                        GatewayDefaults.defaultMaxSseConnections()))
                .maxWebSocketConnections(GatewayDefaults.intPropertyOrDefault(
                        GatewaySystemProperties.MAX_WEBSOCKET_CONNECTIONS,
                        GatewayDefaults.defaultMaxWebSocketConnections()))
                .webSocketMaxFramePayloadBytes(GatewayDefaults.intPropertyOrDefault(
                        GatewaySystemProperties.WEBSOCKET_MAX_FRAME_PAYLOAD_BYTES,
                        GatewayDefaults.WEBSOCKET_MAX_FRAME_PAYLOAD_BYTES))
                .streamDrainJitterMillis(Long.getLong(
                        GatewaySystemProperties.STREAM_DRAIN_JITTER_MILLIS,
                        GatewayDefaults.STREAM_DRAIN_JITTER_MILLIS))
                .streamReconcileIntervalMillis(Long.getLong(
                        GatewaySystemProperties.STREAM_RECONCILE_INTERVAL_MILLIS,
                        GatewayDefaults.STREAM_RECONCILE_INTERVAL_MILLIS))
                .maxStreamsPerIp(GatewayDefaults.intPropertyOrDefault(
                        GatewaySystemProperties.MAX_STREAMS_PER_IP,
                        GatewayDefaults.MAX_STREAMS_PER_IP))
                .streamConnectRatePerSecond(Integer.getInteger(
                        GatewaySystemProperties.STREAM_CONNECT_RATE_PER_SECOND, 0))
                .streamConnectBurst(Integer.getInteger(
                        GatewaySystemProperties.STREAM_CONNECT_BURST, 0))
                .streamRetryAfterSeconds(GatewayDefaults.intPropertyOrDefault(
                        GatewaySystemProperties.STREAM_RETRY_AFTER_SECONDS,
                        GatewayDefaults.STREAM_RETRY_AFTER_SECONDS))
                .trustedProxies(splitCsv(System.getProperty(GatewaySystemProperties.TRUSTED_PROXIES)))
                .accessLogSettings(GlobalAccessLogSettings.fromSystemProperties())
                .syncSettings(GlobalSyncSettings.fromSystemProperties())
                .build();
    }

    /** 是否启用默认 Netty 出站代理；仅当明确配置为 {@code jdk} 时回退 JDK HttpClient。 */
    public boolean useNettyOutbound() {
        return !"jdk".equalsIgnoreCase(proxyOutbound);
    }

    /** 将可信代理列表拼为逗号分隔字符串，便于 CIDR 解析器消费。 */
    public String trustedProxiesCsv() {
        return String.join(",", trustedProxies);
    }

    public Builder toBuilder() {
        return new Builder(this);
    }

    public static Builder builder() {
        return new Builder();
    }

    private static String normalizeOrDefault(String raw, String fallback) {
        return raw == null || raw.isBlank() ? fallback : raw.trim();
    }

    private static List<String> splitCsv(String raw) {
        if (raw == null || raw.isBlank()) {
            return List.of();
        }
        List<String> result = new ArrayList<>();
        for (String item : raw.split(",")) {
            String trimmed = item.trim();
            if (!trimmed.isEmpty()) {
                result.add(trimmed);
            }
        }
        return result;
    }

    private static Map<String, Map<String, Map<String, Object>>> copyPluginConfigs(
            Map<String, Map<String, Map<String, Object>>> source) {
        if (source == null || source.isEmpty()) {
            return Map.of();
        }
        Map<String, Map<String, Map<String, Object>>> copied = new LinkedHashMap<>(source.size());
        for (Map.Entry<String, Map<String, Map<String, Object>>> entry : source.entrySet()) {
            Map<String, Map<String, Object>> bundle = new LinkedHashMap<>();
            if (entry.getValue() != null) {
                for (Map.Entry<String, Map<String, Object>> pluginEntry : entry.getValue().entrySet()) {
                    bundle.put(pluginEntry.getKey(), copyPluginMap(pluginEntry.getValue()));
                }
            }
            copied.put(entry.getKey(), Collections.unmodifiableMap(bundle));
        }
        return Collections.unmodifiableMap(copied);
    }

    private static Map<String, Object> copyPluginMap(Map<String, Object> source) {
        if (source == null || source.isEmpty()) {
            return Map.of();
        }
        Map<String, Object> copied = new LinkedHashMap<>(source.size());
        for (Map.Entry<String, Object> entry : source.entrySet()) {
            copied.put(entry.getKey(), deepCopyPluginValue(entry.getValue()));
        }
        return Collections.unmodifiableMap(copied);
    }

    private static Object deepCopyPluginValue(Object value) {
        if (value instanceof Map<?, ?> map) {
            Map<Object, Object> copied = new LinkedHashMap<>(map.size());
            for (Map.Entry<?, ?> entry : map.entrySet()) {
                copied.put(entry.getKey(), deepCopyPluginValue(entry.getValue()));
            }
            return Collections.unmodifiableMap(copied);
        }
        if (value instanceof List<?> list) {
            List<Object> copied = new ArrayList<>(list.size());
            for (Object item : list) {
                copied.add(deepCopyPluginValue(item));
            }
            return Collections.unmodifiableList(copied);
        }
        return value;
    }

    public static final class Builder {
        private String ioTransport = "auto";
        private int bizThreads = GatewayDefaults.defaultBizThreads();
        private int maxInflight = GatewayDefaults.defaultMaxInflight();
        private int inboundIdleTimeoutSeconds = GatewayDefaults.INBOUND_IDLE_TIMEOUT_SECONDS;
        private int requestIdleTimeoutSeconds = GatewayDefaults.REQUEST_IDLE_TIMEOUT_SECONDS;
        private boolean dispatchOnEventLoop = false;
        private String proxyOutbound = "netty";
        private int maxConnectionsPerEventLoop = GatewayDefaults.MAX_CONNECTIONS_PER_EVENT_LOOP;
        private int maxPendingAcquires = GatewayDefaults.MAX_PENDING_ACQUIRES;
        private int outboundIdleTimeoutSeconds = GatewayDefaults.OUTBOUND_IDLE_TIMEOUT_SECONDS;
        private int streamIdleTimeoutSeconds = GatewayDefaults.STREAM_IDLE_TIMEOUT_SECONDS;
        private int maxSseConnections = GatewayDefaults.defaultMaxSseConnections();
        private int maxWebSocketConnections = GatewayDefaults.defaultMaxWebSocketConnections();
        private int webSocketMaxFramePayloadBytes = GatewayDefaults.WEBSOCKET_MAX_FRAME_PAYLOAD_BYTES;
        private long streamDrainJitterMillis = GatewayDefaults.STREAM_DRAIN_JITTER_MILLIS;
        private long streamReconcileIntervalMillis = GatewayDefaults.STREAM_RECONCILE_INTERVAL_MILLIS;
        private int maxStreamsPerIp = GatewayDefaults.MAX_STREAMS_PER_IP;
        private int streamConnectRatePerSecond = 0;
        private int streamConnectBurst = 0;
        private int streamRetryAfterSeconds = GatewayDefaults.STREAM_RETRY_AFTER_SECONDS;
        private List<String> trustedProxies = List.of();
        private DatabaseConfig storage;
        private Map<String, Map<String, Map<String, Object>>> pluginConfigs = Map.of();
        private List<RoutePluginFactory> customPlugins = new ArrayList<>();
        private int workerThreads = 0;
        private boolean reusePort = false;
        private int tcpFastOpen = 0;
        private GlobalAccessLogSettings accessLogSettings = GlobalAccessLogSettings.defaults();
        private GlobalSyncSettings syncSettings = GlobalSyncSettings.defaults();

        private Builder() {
        }

        private Builder(GatewayOptions source) {
            this.ioTransport = source.ioTransport;
            this.bizThreads = source.bizThreads;
            this.maxInflight = source.maxInflight;
            this.inboundIdleTimeoutSeconds = source.inboundIdleTimeoutSeconds;
            this.requestIdleTimeoutSeconds = source.requestIdleTimeoutSeconds;
            this.dispatchOnEventLoop = source.dispatchOnEventLoop;
            this.proxyOutbound = source.proxyOutbound;
            this.maxConnectionsPerEventLoop = source.maxConnectionsPerEventLoop;
            this.maxPendingAcquires = source.maxPendingAcquires;
            this.outboundIdleTimeoutSeconds = source.outboundIdleTimeoutSeconds;
            this.streamIdleTimeoutSeconds = source.streamIdleTimeoutSeconds;
            this.maxSseConnections = source.maxSseConnections;
            this.maxWebSocketConnections = source.maxWebSocketConnections;
            this.webSocketMaxFramePayloadBytes = source.webSocketMaxFramePayloadBytes;
            this.streamDrainJitterMillis = source.streamDrainJitterMillis;
            this.streamReconcileIntervalMillis = source.streamReconcileIntervalMillis;
            this.maxStreamsPerIp = source.maxStreamsPerIp;
            this.streamConnectRatePerSecond = source.streamConnectRatePerSecond;
            this.streamConnectBurst = source.streamConnectBurst;
            this.streamRetryAfterSeconds = source.streamRetryAfterSeconds;
            this.trustedProxies = source.trustedProxies;
            this.storage = source.storage;
            this.pluginConfigs = source.pluginConfigs;
            this.customPlugins = new ArrayList<>(source.customPlugins);
            this.workerThreads = source.workerThreads;
            this.reusePort = source.reusePort;
            this.tcpFastOpen = source.tcpFastOpen;
            this.accessLogSettings = source.accessLogSettings;
            this.syncSettings = source.syncSettings;
        }

        public Builder ioTransport(String value) {
            this.ioTransport = value;
            return this;
        }

        public Builder workerThreads(int value) {
            this.workerThreads = value;
            return this;
        }

        public Builder reusePort(boolean value) {
            this.reusePort = value;
            return this;
        }

        public Builder tcpFastOpen(int value) {
            this.tcpFastOpen = value;
            return this;
        }

        public Builder bizThreads(int value) {
            this.bizThreads = value;
            return this;
        }

        public Builder maxInflight(int value) {
            this.maxInflight = value;
            return this;
        }

        public Builder inboundIdleTimeoutSeconds(int value) {
            this.inboundIdleTimeoutSeconds = value;
            return this;
        }

        public Builder requestIdleTimeoutSeconds(int value) {
            this.requestIdleTimeoutSeconds = value;
            return this;
        }

        public Builder dispatchOnEventLoop(boolean value) {
            this.dispatchOnEventLoop = value;
            return this;
        }

        public Builder proxyOutbound(String value) {
            this.proxyOutbound = value;
            return this;
        }

        public Builder maxConnectionsPerEventLoop(int value) {
            this.maxConnectionsPerEventLoop = value;
            return this;
        }

        public Builder maxPendingAcquires(int value) {
            this.maxPendingAcquires = value;
            return this;
        }

        public Builder outboundIdleTimeoutSeconds(int value) {
            this.outboundIdleTimeoutSeconds = value;
            return this;
        }

        public Builder streamIdleTimeoutSeconds(int value) {
            this.streamIdleTimeoutSeconds = value;
            return this;
        }

        public Builder maxSseConnections(int value) {
            this.maxSseConnections = value;
            return this;
        }

        public Builder maxWebSocketConnections(int value) {
            this.maxWebSocketConnections = value;
            return this;
        }

        public Builder webSocketMaxFramePayloadBytes(int value) {
            this.webSocketMaxFramePayloadBytes = value;
            return this;
        }

        public Builder streamDrainJitterMillis(long value) {
            this.streamDrainJitterMillis = value;
            return this;
        }

        public Builder streamReconcileIntervalMillis(long value) {
            this.streamReconcileIntervalMillis = value;
            return this;
        }

        public Builder maxStreamsPerIp(int value) {
            this.maxStreamsPerIp = value;
            return this;
        }

        public Builder streamConnectRatePerSecond(int value) {
            this.streamConnectRatePerSecond = value;
            return this;
        }

        public Builder streamConnectBurst(int value) {
            this.streamConnectBurst = value;
            return this;
        }

        public Builder streamRetryAfterSeconds(int value) {
            this.streamRetryAfterSeconds = value;
            return this;
        }

        public Builder trustedProxies(List<String> value) {
            this.trustedProxies = value == null ? List.of() : value;
            return this;
        }

        public Builder storage(DatabaseConfig value) {
            this.storage = value;
            return this;
        }

        public Builder pluginConfigs(Map<String, Map<String, Map<String, Object>>> value) {
            this.pluginConfigs = value == null ? Map.of() : value;
            return this;
        }

        public Builder customPlugins(List<RoutePluginFactory> value) {
            this.customPlugins = value == null ? new ArrayList<>() : new ArrayList<>(value);
            return this;
        }

        public Builder registerPlugin(RoutePluginFactory factory) {
            Checks.isNotNull(factory, () -> new IllegalArgumentException("插件工厂不能为空"));
            this.customPlugins.add(factory);
            return this;
        }

        public Builder registerPlugin(String name, int priority, Function<Map<String, Object>, RoutePlugin> creator) {
            return registerPlugin(RoutePluginFactory.of(name, priority, creator));
        }

        public Builder accessLogSettings(GlobalAccessLogSettings value) {
            this.accessLogSettings = value == null ? GlobalAccessLogSettings.defaults() : value;
            return this;
        }

        public Builder syncSettings(GlobalSyncSettings value) {
            this.syncSettings = value == null ? GlobalSyncSettings.defaults() : value;
            return this;
        }

        public GatewayOptions build() {
            return new GatewayOptions(
                    ioTransport, bizThreads, maxInflight, inboundIdleTimeoutSeconds, requestIdleTimeoutSeconds,
                    dispatchOnEventLoop, proxyOutbound, maxConnectionsPerEventLoop, maxPendingAcquires,
                    outboundIdleTimeoutSeconds, streamIdleTimeoutSeconds, maxSseConnections,
                    maxWebSocketConnections, webSocketMaxFramePayloadBytes, streamDrainJitterMillis,
                    streamReconcileIntervalMillis, maxStreamsPerIp, streamConnectRatePerSecond,
                    streamConnectBurst, streamRetryAfterSeconds, trustedProxies, storage,
                    pluginConfigs, customPlugins, workerThreads, reusePort, tcpFastOpen,
                    accessLogSettings, syncSettings);
        }
    }
}
