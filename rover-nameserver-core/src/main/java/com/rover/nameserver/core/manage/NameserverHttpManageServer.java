package com.rover.nameserver.core.manage;

import com.rover.common.constants.NameserverConstants;
import com.rover.common.constants.ProtocolConstants;
import com.rover.nameserver.core.clientapi.NameserverClientApi;
import com.rover.nameserver.core.runtime.NameserverRuntime;
import io.netty.bootstrap.ServerBootstrap;
import io.netty.channel.Channel;
import io.netty.channel.ChannelInitializer;
import io.netty.channel.EventLoopGroup;
import io.netty.channel.nio.NioEventLoopGroup;
import io.netty.channel.socket.SocketChannel;
import io.netty.channel.socket.nio.NioServerSocketChannel;
import io.netty.handler.codec.http.HttpObjectAggregator;
import io.netty.handler.codec.http.HttpServerCodec;
import io.netty.handler.timeout.IdleStateHandler;
import io.netty.util.concurrent.DefaultEventExecutorGroup;
import io.netty.util.concurrent.EventExecutorGroup;
import lombok.extern.slf4j.Slf4j;

/**
 * Author: Daylight
 * Created: 2026-08-10 16:45:00
 * Description: 基于 Netty 的轻量 HTTP 服务，与 TCP 端口并行监听 Client API 和管理 API
 */
@Slf4j
public class NameserverHttpManageServer {

    /** 管理 API 可能执行配置落盘，必须与 Netty IO EventLoop 隔离。 */
    private static final int MANAGE_BIZ_THREADS = 2;

    /** HTTP 请求体大小上限（字节），注册/心跳请求都很小，1MB 足够。 */
    private static final int MAX_BODY_BYTES = ProtocolConstants.MAX_BODY_LENGTH;

    /** 空闲连接自动回收阈值（秒），防止慢连接/半开连接耗尽管理与客户端 HTTP 端口。 */
    private static final int IDLE_TIMEOUT_SECONDS = 60;

    /** HTTP 管理口监听端口，0 或未配置表示不启用 */
    private final int port;
    /** HTTP 管理口监听地址 */
    private final String bindHost;
    /** 管理 API 处理器，负责路由与 JSON 响应 */
    private final NameserverManageApi manageApi;
    /** 非 Java 服务提供方的注册生命周期 API。 */
    private final NameserverClientApi clientApi;
    /** Client API 开关，仅用于启动日志。 */
    private final boolean clientApiEnabled;
    /** 是否以无 token 方式开放 Client API，仅用于启动安全告警。 */
    private final boolean unsecuredClientApi;

    /** Netty boss 线程组，负责 accept */
    private EventLoopGroup bossGroup;
    /** Netty worker 线程组，负责 IO */
    private EventLoopGroup workerGroup;
    /** 管理 API 业务线程组，承载阻塞文件 IO。 */
    private EventExecutorGroup bizGroup;
    /** 服务端 channel，关闭时使用 */
    private Channel serverChannel;

    public NameserverHttpManageServer(int port, String bindHost, NameserverRuntime runtime) {
        this.port = port;
        this.bindHost = bindHost == null || bindHost.isBlank()
                ? NameserverConstants.DEFAULT_BIND_HOST
                : bindHost.trim();
        this.manageApi = new NameserverManageApi(runtime);
        this.clientApiEnabled = runtime.getOptions().isClientApiEnabled();
        this.unsecuredClientApi = clientApiEnabled
                && (runtime.getOptions().getToken() == null
                || runtime.getOptions().getToken().isBlank());
        this.clientApi = new NameserverClientApi(
                runtime.getRegistrationService(),
                runtime.getOptions(),
                runtime.getPushService()::getEpoch,
                runtime.getHealthChecker()::getInstanceExpireMillis);
    }

    /** 启动 HTTP 管理口；port<=0 时只打日志并返回。 */
    public void start() {
        if (port <= 0) {
            log.info("Nameserver managePort 未启用");
            return;
        }
        bossGroup = new NioEventLoopGroup(1);
        workerGroup = new NioEventLoopGroup(1);
        bizGroup = new DefaultEventExecutorGroup(MANAGE_BIZ_THREADS);
        try {
            ServerBootstrap bootstrap = new ServerBootstrap();
            bootstrap.group(bossGroup, workerGroup)
                    .channel(NioServerSocketChannel.class)
                    .childHandler(new ChannelInitializer<SocketChannel>() {
                        @Override
                        protected void initChannel(SocketChannel ch) {
                            ch.pipeline()
                                    .addLast(new IdleStateHandler(0, 0, IDLE_TIMEOUT_SECONDS))
                                    .addLast(new HttpServerCodec())
                                    .addLast(new HttpObjectAggregator(MAX_BODY_BYTES))
                                    .addLast(bizGroup, new NameserverHttpApiHandler(clientApi, manageApi));
                        }
                    });
            serverChannel = bootstrap.bind(bindHost, port).sync().channel();
            if (unsecuredClientApi) {
                log.warn("HTTP Client API 已启用但 token 为空，任何可访问 {}:{} 的客户端都能写注册表；仅限可信开发网络",
                        bindHost, port);
            }
            log.info(
                    "Nameserver HTTP server listening on {}:{}, clientApiEnabled={}, prefixes=/v1/client,/_manage",
                    bindHost,
                    port,
                    clientApiEnabled);
        } catch (Exception ex) {
            shutdown();
            throw new IllegalStateException("启动 Nameserver 管理口失败, port=" + port, ex);
        }
    }

    /** 关闭管理口：关 channel 并优雅停掉 Netty 线程组，可重复调用 */
    public void shutdown() {
        if (serverChannel != null) {
            serverChannel.close();
        }
        if (workerGroup != null) {
            workerGroup.shutdownGracefully();
        }
        if (bizGroup != null) {
            bizGroup.shutdownGracefully();
        }
        if (bossGroup != null) {
            bossGroup.shutdownGracefully();
        }
    }
}
