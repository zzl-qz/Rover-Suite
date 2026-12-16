package com.rover.gateway.core.proxy;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNotSame;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.netty.bootstrap.Bootstrap;
import io.netty.channel.Channel;
import io.netty.channel.ChannelOption;
import io.netty.channel.EventLoop;
import io.netty.channel.EventLoopGroup;
import io.netty.channel.nio.NioEventLoopGroup;
import io.netty.channel.pool.ChannelPoolHandler;
import io.netty.channel.socket.nio.NioSocketChannel;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/**
 * {@link EventLoopChannelPool} 单 EventLoop 零锁连接池单元测试。
 */
class EventLoopChannelPoolTest {

    private ServerSocket server;
    private Thread acceptThread;
    private final List<Socket> acceptedSockets = new ArrayList<>();
    private EventLoopGroup group;
    private UpstreamTimeoutWheel timeoutWheel;

    @BeforeEach
    void setUp() throws Exception {
        server = new ServerSocket(0, 64, java.net.InetAddress.getLoopbackAddress());
        acceptThread = new Thread(() -> {
            while (!server.isClosed()) {
                try {
                    Socket socket = server.accept();
                    synchronized (acceptedSockets) {
                        acceptedSockets.add(socket);
                    }
                } catch (IOException ignored) {
                    break;
                }
            }
        }, "test-pool-acceptor");
        acceptThread.setDaemon(true);
        acceptThread.start();
        group = new NioEventLoopGroup(1);
        timeoutWheel = new UpstreamTimeoutWheel("test-pool-timer", 20L, 64);
    }

    @AfterEach
    void tearDown() throws Exception {
        timeoutWheel.stop();
        group.shutdownGracefully(0, 1, TimeUnit.SECONDS).sync();
        synchronized (acceptedSockets) {
            for (Socket socket : acceptedSockets) {
                try {
                    socket.close();
                } catch (IOException ignored) {
                    // ignore
                }
            }
            acceptedSockets.clear();
        }
        server.close();
    }

    @Test
    void tryAcquireNowReusesActiveChannelSynchronouslyOnEventLoop() throws Exception {
        EventLoop loop = group.next();
        AtomicInteger created = new AtomicInteger();
        AtomicInteger released = new AtomicInteger();
        EventLoopChannelPool pool = newPool(loop, 2, 4, 1000, countingHandler(created, released));
        try {
            Channel first = acquireAsync(pool).get(5, TimeUnit.SECONDS);
            assertTrue(first.isActive());
            assertEquals(1, created.get());

            CompletableFuture<Channel> fastHit = new CompletableFuture<>();
            loop.execute(() -> {
                pool.release(first);
                assertEquals(1, pool.idleCount());
                assertEquals(0, pool.inUseCount());
                fastHit.complete(pool.tryAcquireNow());
            });

            Channel reused = fastHit.get(5, TimeUnit.SECONDS);
            assertSame(first, reused);
            assertEquals(1, created.get());
            assertEquals(1, released.get());
            pool.release(reused);
        } finally {
            pool.close();
        }
    }

    @Test
    void skipsClosedIdleChannelAndCreatesFreshConnection() throws Exception {
        EventLoop loop = group.next();
        AtomicInteger created = new AtomicInteger();
        EventLoopChannelPool pool = newPool(loop, 2, 4, 1000, countingHandler(created, new AtomicInteger()));
        try {
            Channel first = acquireAsync(pool).get(5, TimeUnit.SECONDS);
            loop.submit(() -> pool.release(first)).get(5, TimeUnit.SECONDS);

            first.close().sync();
            CompletableFuture<Channel> fastCheck = new CompletableFuture<>();
            loop.execute(() -> fastCheck.complete(pool.tryAcquireNow()));
            assertNull(fastCheck.get(5, TimeUnit.SECONDS));

            Channel second = acquireAsync(pool).get(5, TimeUnit.SECONDS);
            assertNotSame(first, second);
            assertTrue(second.isActive());
            assertEquals(2, created.get());
            pool.release(second);
        } finally {
            pool.close();
        }
    }

    @Test
    void enforcesMaxConnectionsPendingQueueAndTimeout() throws Exception {
        EventLoop loop = group.next();
        EventLoopChannelPool pool = newPool(loop, 1, 1, 150, countingHandler(new AtomicInteger(), new AtomicInteger()));
        try {
            Channel held = acquireAsync(pool).get(5, TimeUnit.SECONDS);

            CompletableFuture<Channel> waiter = acquireAsync(pool);
            CompletableFuture<Channel> overflow = acquireAsync(pool);

            Throwable overflowErr = assertThrowsFailure(overflow);
            assertInstanceOf(IllegalStateException.class, overflowErr);

            Throwable timeoutErr = assertThrowsFailure(waiter);
            assertInstanceOf(TimeoutException.class, timeoutErr);

            CompletableFuture<Channel> waiter2 = acquireAsync(pool);
            pool.release(held);
            Channel handedOff = waiter2.get(5, TimeUnit.SECONDS);
            assertSame(held, handedOff);
            pool.release(handedOff, true);

            Channel replacement = acquireAsync(pool).get(5, TimeUnit.SECONDS);
            assertNotSame(held, replacement);
            assertTrue(replacement.isActive());
            pool.release(replacement);
        } finally {
            pool.close();
        }
    }

    @Test
    void closeFailsPendingWaitersAndClosesIdleChannels() throws Exception {
        EventLoop loop = group.next();
        EventLoopChannelPool pool = newPool(loop, 1, 2, 5000, countingHandler(new AtomicInteger(), new AtomicInteger()));
        Channel held = acquireAsync(pool).get(5, TimeUnit.SECONDS);
        CompletableFuture<Channel> waiter = acquireAsync(pool);

        loop.submit(() -> assertEquals(1, pool.pendingCount())).get(5, TimeUnit.SECONDS);
        pool.close();

        Throwable err = assertThrowsFailure(waiter);
        assertInstanceOf(IllegalStateException.class, err);
        assertTrue(pool.isClosed());

        pool.release(held);
        loop.submit(() -> assertEquals(0, pool.idleCount())).get(5, TimeUnit.SECONDS);
        assertTrue(!held.isActive() || !held.isOpen());
    }

    private EventLoopChannelPool newPool(
            EventLoop loop, int maxConnections, int maxPending, int connectTimeoutMillis, ChannelPoolHandler handler) {
        Bootstrap bootstrap = new Bootstrap()
                .group(loop)
                .channel(NioSocketChannel.class)
                .option(ChannelOption.CONNECT_TIMEOUT_MILLIS, connectTimeoutMillis)
                .option(ChannelOption.TCP_NODELAY, true)
                .option(ChannelOption.SO_KEEPALIVE, true)
                .remoteAddress(new InetSocketAddress("127.0.0.1", server.getLocalPort()));
        return new EventLoopChannelPool(
                loop, bootstrap, handler, timeoutWheel, connectTimeoutMillis, maxConnections, maxPending);
    }

    private static CompletableFuture<Channel> acquireAsync(EventLoopChannelPool pool) {
        CompletableFuture<Channel> future = new CompletableFuture<>();
        pool.acquire(future::complete, future::completeExceptionally);
        return future;
    }

    private static Throwable assertThrowsFailure(CompletableFuture<?> future) throws Exception {
        CompletableFuture<Throwable> errorFuture = future.handle((ok, err) -> err);
        Throwable err = errorFuture.get(5, TimeUnit.SECONDS);
        assertNotNull(err, "expected acquire failure");
        return err.getCause() != null ? err.getCause() : err;
    }

    private static ChannelPoolHandler countingHandler(AtomicInteger created, AtomicInteger released) {
        return new ChannelPoolHandler() {
            @Override
            public void channelReleased(Channel ch) {
                released.incrementAndGet();
            }

            @Override
            public void channelAcquired(Channel ch) {
            }

            @Override
            public void channelCreated(Channel ch) {
                created.incrementAndGet();
            }
        };
    }
}
