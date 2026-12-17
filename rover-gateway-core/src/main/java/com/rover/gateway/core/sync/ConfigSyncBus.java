package com.rover.gateway.core.sync;

import java.util.function.Consumer;

/**
 * 多节点实时配置广播总线接口。
 *
 * <p>任一节点完成配置落库后通过 {@link #publish(ConfigSyncEvent)} 发出轻量变更通知，
 * 集群内其余节点收到事件后触发原子重载，并自动忽略本节点自身发出的事件（按 {@code originNodeId} 去重）。
 */
public interface ConfigSyncBus extends AutoCloseable {

    /** 当前节点唯一标识，用于标记发出事件并过滤自环通知。 */
    String nodeId();

    /** 同步总线配置。 */
    ConfigSyncSettings settings();

    /** 启动监听或轮询（幂等）。 */
    void start();

    /** 广播一条配置变更事件（异常不得阻断已提交的本地配置落盘）。 */
    void publish(ConfigSyncEvent event);

    /** 便捷发布方法：使用当前节点标识构造事件并广播。 */
    default void publish(String topic, long revision) {
        publish(ConfigSyncEvent.create(nodeId(), topic, revision));
    }

    /** 注册远端变更事件监听器，返回用于取消订阅的句柄。 */
    AutoCloseable subscribe(Consumer<ConfigSyncEvent> listener);

    /** 总线当前是否处于运行态。 */
    boolean isRunning();

    /** 停止监听并释放底层连接或线程资源（幂等）。 */
    @Override
    void close();
}
