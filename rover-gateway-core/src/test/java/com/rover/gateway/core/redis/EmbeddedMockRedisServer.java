package com.rover.gateway.core.redis;

import io.netty.bootstrap.ServerBootstrap;
import io.netty.buffer.ByteBuf;
import io.netty.channel.Channel;
import io.netty.channel.ChannelHandlerContext;
import io.netty.channel.ChannelInitializer;
import io.netty.channel.EventLoopGroup;
import io.netty.channel.SimpleChannelInboundHandler;
import io.netty.channel.nio.NioEventLoopGroup;
import io.netty.channel.socket.SocketChannel;
import io.netty.channel.socket.nio.NioServerSocketChannel;
import java.net.InetSocketAddress;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;

/**
 * 零外部依赖的内嵌 Netty RESP2 Mock Redis 服务端（仅测试使用）：
 * 支持 {@code PING}、{@code AUTH}、{@code SELECT}、{@code GET}/{@code SETEX}/{@code DEL}、
 * {@code PUBLISH}/{@code SUBSCRIBE}/{@code UNSUBSCRIBE}、{@code EVALSHA}/{@code EVAL}（含 {@code NOSCRIPT} 语义）、
 * 人为延迟注入与同端口停止/重启模拟故障恢复。
 */
public final class EmbeddedMockRedisServer implements AutoCloseable {

    private final EventLoopGroup bossGroup = new NioEventLoopGroup(1);
    private final EventLoopGroup workerGroup = new NioEventLoopGroup(2);
    private final Set<Channel> clientChannels = ConcurrentHashMap.newKeySet();

    private final Map<Integer, Map<String, StoredValue>> databases = new ConcurrentHashMap<>();
    private final Map<String, String> scriptCache = new ConcurrentHashMap<>();
    private final Map<String, Set<Channel>> pubSubChannels = new ConcurrentHashMap<>();
    private final Map<String, TokenBucketState> tokenBuckets = new ConcurrentHashMap<>();
    private final Map<String, SlidingWindowState> slidingWindows = new ConcurrentHashMap<>();

    private final AtomicInteger evalShaCalls = new AtomicInteger();
    private final AtomicInteger evalCalls = new AtomicInteger();
    private final AtomicInteger noScriptResponses = new AtomicInteger();
    private final AtomicLong artificialDelayMillis = new AtomicLong();

    private volatile String requiredUsername;
    private volatile String requiredPassword;
    private volatile Channel serverChannel;
    private volatile int boundPort;

    public EmbeddedMockRedisServer() {
        this(0);
    }

    public EmbeddedMockRedisServer(int port) {
        startOnPort(port);
    }

    public void startOnPort(int port) {
        ServerBootstrap bootstrap = new ServerBootstrap()
                .group(bossGroup, workerGroup)
                .channel(NioServerSocketChannel.class)
                .childHandler(new ChannelInitializer<SocketChannel>() {
                    @Override
                    protected void initChannel(SocketChannel ch) {
                        clientChannels.add(ch);
                        ch.closeFuture().addListener(ignored -> {
                            clientChannels.remove(ch);
                            removeFromAllPubSub(ch);
                        });
                        ch.pipeline().addLast("resp-decoder", new RespCodec.Decoder());
                        ch.pipeline().addLast("mock-redis-handler", new ServerHandler());
                    }
                });
        try {
            Channel ch = bootstrap.bind("127.0.0.1", port).sync().channel();
            this.serverChannel = ch;
            this.boundPort = ((InetSocketAddress) ch.localAddress()).getPort();
        } catch (InterruptedException ex) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("启动 Mock Redis 服务端被中断", ex);
        }
    }

    /** 仅停止监听并断开所有活跃连接（保留 EventLoopGroup 以便 {@link #restart()} 同端口恢复）。 */
    public void stopAccepting() {
        Channel srv = this.serverChannel;
        this.serverChannel = null;
        if (srv != null && srv.isOpen()) {
            srv.close().syncUninterruptibly();
        }
        dropAllClientConnections();
    }

    /** 在先前绑定的同一端口重新启动服务，用于验证故障自动恢复与 Pub/Sub 自动重连。 */
    public void restart() {
        if (serverChannel != null && serverChannel.isActive()) {
            return;
        }
        startOnPort(boundPort);
    }

    public void dropAllClientConnections() {
        for (Channel ch : new ArrayList<>(clientChannels)) {
            if (ch.isOpen()) {
                ch.close().syncUninterruptibly();
            }
        }
        clientChannels.clear();
        pubSubChannels.clear();
    }

    public void requireAuth(String username, String password) {
        this.requiredUsername = username;
        this.requiredPassword = password;
    }

    public void setArtificialDelayMillis(long delayMillis) {
        this.artificialDelayMillis.set(Math.max(0L, delayMillis));
    }

    public void flushScripts() {
        scriptCache.clear();
    }

    public void flushAll() {
        databases.clear();
        tokenBuckets.clear();
        slidingWindows.clear();
        scriptCache.clear();
    }

    public int port() {
        return boundPort;
    }

    public int evalShaCalls() {
        return evalShaCalls.get();
    }

    public int evalCalls() {
        return evalCalls.get();
    }

    public int noScriptResponses() {
        return noScriptResponses.get();
    }

    @Override
    public void close() {
        stopAccepting();
        bossGroup.shutdownGracefully(0L, 200L, TimeUnit.MILLISECONDS).syncUninterruptibly();
        workerGroup.shutdownGracefully(0L, 200L, TimeUnit.MILLISECONDS).syncUninterruptibly();
    }

    private void removeFromAllPubSub(Channel ch) {
        for (Set<Channel> subs : pubSubChannels.values()) {
            subs.remove(ch);
        }
    }

    private Map<String, StoredValue> db(int index) {
        return databases.computeIfAbsent(index, ignored -> new ConcurrentHashMap<>());
    }

    private static void writeResp(ChannelHandlerContext ctx, RespValue value) {
        ByteBuf out = ctx.alloc().buffer();
        RespCodec.encodeValue(value, out);
        ctx.writeAndFlush(out);
    }

    private static void writeResp(Channel ch, RespValue value) {
        if (ch.isActive()) {
            ByteBuf out = ch.alloc().buffer();
            RespCodec.encodeValue(value, out);
            ch.writeAndFlush(out);
        }
    }

    private final class ServerHandler extends SimpleChannelInboundHandler<RespValue> {

        private boolean authenticated;
        private int selectedDb;

        @Override
        protected void channelRead0(ChannelHandlerContext ctx, RespValue msg) {
            if (!(msg instanceof RespValue.ArrayValue array) || array.isNull() || array.elements().isEmpty()) {
                writeResp(ctx, RespValue.error("ERR invalid command frame"));
                return;
            }
            List<RespValue> parts = array.elements();
            String cmd = parts.get(0).asString().toUpperCase(Locale.ROOT);
            long delay = artificialDelayMillis.get();
            if (delay > 0L) {
                ctx.executor().schedule(() -> handleCommand(ctx, cmd, parts), delay, TimeUnit.MILLISECONDS);
            } else {
                handleCommand(ctx, cmd, parts);
            }
        }

        private void handleCommand(ChannelHandlerContext ctx, String cmd, List<RespValue> parts) {
            if (!ctx.channel().isActive()) {
                return;
            }
            if ("AUTH".equals(cmd)) {
                handleAuth(ctx, parts);
                return;
            }
            if (requiredPassword != null && !authenticated) {
                writeResp(ctx, RespValue.error("NOAUTH Authentication required."));
                return;
            }
            switch (cmd) {
                case "PING" -> writeResp(ctx, RespValue.SimpleString.PONG);
                case "SELECT" -> handleSelect(ctx, parts);
                case "GET" -> handleGet(ctx, parts);
                case "SETEX" -> handleSetEx(ctx, parts);
                case "DEL" -> handleDel(ctx, parts);
                case "PUBLISH" -> handlePublish(ctx, parts);
                case "SUBSCRIBE" -> handleSubscribe(ctx, parts);
                case "UNSUBSCRIBE" -> handleUnsubscribe(ctx, parts);
                case "EVALSHA" -> handleEvalSha(ctx, parts);
                case "EVAL" -> handleEval(ctx, parts);
                default -> writeResp(ctx, RespValue.error("ERR unknown command '" + cmd + "'"));
            }
        }

        private void handleAuth(ChannelHandlerContext ctx, List<RespValue> parts) {
            if (requiredPassword == null) {
                authenticated = true;
                writeResp(ctx, RespValue.SimpleString.OK);
                return;
            }
            if (parts.size() == 2) {
                String pwd = parts.get(1).asString();
                if (requiredUsername == null && requiredPassword.equals(pwd)) {
                    authenticated = true;
                    writeResp(ctx, RespValue.SimpleString.OK);
                    return;
                }
            } else if (parts.size() == 3) {
                String user = parts.get(1).asString();
                String pwd = parts.get(2).asString();
                boolean userOk = requiredUsername == null || requiredUsername.equals(user);
                if (userOk && requiredPassword.equals(pwd)) {
                    authenticated = true;
                    writeResp(ctx, RespValue.SimpleString.OK);
                    return;
                }
            }
            writeResp(ctx, RespValue.error("WRONGPASS invalid username-password pair"));
        }

        private void handleSelect(ChannelHandlerContext ctx, List<RespValue> parts) {
            if (parts.size() < 2) {
                writeResp(ctx, RespValue.error("ERR wrong number of arguments for 'select'"));
                return;
            }
            selectedDb = (int) parts.get(1).asLong();
            writeResp(ctx, RespValue.SimpleString.OK);
        }

        private void handleGet(ChannelHandlerContext ctx, List<RespValue> parts) {
            String key = parts.get(1).asString();
            StoredValue stored = db(selectedDb).get(key);
            if (stored == null || stored.isExpired()) {
                if (stored != null) {
                    db(selectedDb).remove(key, stored);
                }
                writeResp(ctx, RespValue.BulkString.NULL);
                return;
            }
            writeResp(ctx, RespValue.bulkString(stored.bytes));
        }

        private void handleSetEx(ChannelHandlerContext ctx, List<RespValue> parts) {
            String key = parts.get(1).asString();
            long ttlSec = parts.get(2).asLong();
            byte[] value = parts.get(3).asBytes();
            long expireAt = System.currentTimeMillis() + (ttlSec * 1000L);
            db(selectedDb).put(key, new StoredValue(value, expireAt));
            writeResp(ctx, RespValue.SimpleString.OK);
        }

        private void handleDel(ChannelHandlerContext ctx, List<RespValue> parts) {
            long deleted = 0L;
            for (int i = 1; i < parts.size(); i++) {
                if (db(selectedDb).remove(parts.get(i).asString()) != null) {
                    deleted++;
                }
            }
            writeResp(ctx, RespValue.integer(deleted));
        }

        private void handlePublish(ChannelHandlerContext ctx, List<RespValue> parts) {
            String channelName = parts.get(1).asString();
            String payload = parts.get(2).asString();
            Set<Channel> subscribers = pubSubChannels.get(channelName);
            long delivered = 0L;
            if (subscribers != null) {
                RespValue push = RespValue.array(List.of(
                        RespValue.bulkString("message"),
                        RespValue.bulkString(channelName),
                        RespValue.bulkString(payload)));
                for (Channel sub : new ArrayList<>(subscribers)) {
                    if (sub.isActive()) {
                        writeResp(sub, push);
                        delivered++;
                    }
                }
            }
            writeResp(ctx, RespValue.integer(delivered));
        }

        private void handleSubscribe(ChannelHandlerContext ctx, List<RespValue> parts) {
            int count = 0;
            for (int i = 1; i < parts.size(); i++) {
                String chName = parts.get(i).asString();
                pubSubChannels.computeIfAbsent(chName, ignored -> ConcurrentHashMap.newKeySet())
                        .add(ctx.channel());
                count++;
                writeResp(ctx, RespValue.array(List.of(
                        RespValue.bulkString("subscribe"),
                        RespValue.bulkString(chName),
                        RespValue.integer(count))));
            }
        }

        private void handleUnsubscribe(ChannelHandlerContext ctx, List<RespValue> parts) {
            for (int i = 1; i < parts.size(); i++) {
                String chName = parts.get(i).asString();
                Set<Channel> subs = pubSubChannels.get(chName);
                if (subs != null) {
                    subs.remove(ctx.channel());
                }
                writeResp(ctx, RespValue.array(List.of(
                        RespValue.bulkString("unsubscribe"),
                        RespValue.bulkString(chName),
                        RespValue.integer(0L))));
            }
        }

        private void handleEvalSha(ChannelHandlerContext ctx, List<RespValue> parts) {
            evalShaCalls.incrementAndGet();
            String sha = parts.get(1).asString();
            String script = scriptCache.get(sha);
            if (script == null) {
                noScriptResponses.incrementAndGet();
                writeResp(ctx, RespValue.error("NOSCRIPT No matching script. Please use EVAL."));
                return;
            }
            writeResp(ctx, executeScript(script, parts));
        }

        private void handleEval(ChannelHandlerContext ctx, List<RespValue> parts) {
            evalCalls.incrementAndGet();
            String script = parts.get(1).asString();
            scriptCache.put(AsyncRedisClient.sha1Hex(script), script);
            writeResp(ctx, executeScript(script, parts));
        }

        private RespValue executeScript(String script, List<RespValue> parts) {
            int numKeys = (int) parts.get(2).asLong();
            List<String> keys = new ArrayList<>(numKeys);
            for (int i = 0; i < numKeys; i++) {
                keys.add(parts.get(3 + i).asString());
            }
            List<String> args = new ArrayList<>();
            for (int i = 3 + numKeys; i < parts.size(); i++) {
                args.add(parts.get(i).asString());
            }

            if (script.contains("'tokens'") && script.contains("HMGET")) {
                return evalTokenBucket(keys.get(0), args);
            }
            if (script.contains("'win'") && script.contains("'prev'")) {
                return evalSlidingWindow(keys.get(0), args);
            }
            // 通用测试脚本：回显 [KEYS[1], ARGV[1]]
            List<RespValue> echo = new ArrayList<>();
            for (String k : keys) {
                echo.add(RespValue.bulkString(k));
            }
            for (String a : args) {
                echo.add(RespValue.bulkString(a));
            }
            return RespValue.array(echo);
        }

        private RespValue evalTokenBucket(String key, List<String> args) {
            double rate = Double.parseDouble(args.get(0));
            double capacity = Double.parseDouble(args.get(1));
            double requested = Double.parseDouble(args.get(2));
            long nowMs = System.currentTimeMillis();
            TokenBucketState state = tokenBuckets.computeIfAbsent(
                    selectedDb + ":" + key, ignored -> new TokenBucketState(capacity, nowMs));
            synchronized (state) {
                long deltaMs = Math.max(0L, nowMs - state.lastMs);
                double filled = Math.min(capacity, state.tokens + (deltaMs * rate / 1000.0d));
                long allowed;
                long retryAfterMs;
                double newTokens;
                if (filled >= requested) {
                    allowed = 1L;
                    newTokens = filled - requested;
                    retryAfterMs = 0L;
                } else {
                    allowed = 0L;
                    newTokens = filled;
                    retryAfterMs = (long) Math.ceil(((requested - filled) / rate) * 1000.0d);
                }
                state.tokens = newTokens;
                state.lastMs = nowMs;
                return RespValue.array(List.of(
                        RespValue.integer(allowed),
                        RespValue.integer((long) Math.floor(newTokens)),
                        RespValue.integer(retryAfterMs)));
            }
        }

        private RespValue evalSlidingWindow(String key, List<String> args) {
            long limit = Long.parseLong(args.get(0));
            long windowMs = Long.parseLong(args.get(1));
            long requested = Long.parseLong(args.get(2));
            long nowMs = System.currentTimeMillis();
            long curWin = Math.floorDiv(nowMs, windowMs);
            long offsetMs = nowMs - (curWin * windowMs);
            double prevWeight = (double) (windowMs - offsetMs) / windowMs;

            SlidingWindowState state = slidingWindows.computeIfAbsent(
                    selectedDb + ":" + key, ignored -> new SlidingWindowState());
            synchronized (state) {
                if (state.savedWin == Long.MIN_VALUE) {
                    state.curCount = 0L;
                    state.prevCount = 0L;
                } else if (state.savedWin == curWin - 1L) {
                    state.prevCount = state.curCount;
                    state.curCount = 0L;
                } else if (state.savedWin != curWin) {
                    state.prevCount = 0L;
                    state.curCount = 0L;
                }
                state.savedWin = curWin;
                double weighted = state.prevCount * prevWeight + state.curCount;
                long allowed;
                long remaining;
                long retryAfterMs;
                if (weighted + requested <= limit) {
                    allowed = 1L;
                    state.curCount += requested;
                    remaining = Math.max(0L, (long) Math.floor(limit - (state.prevCount * prevWeight + state.curCount)));
                    retryAfterMs = 0L;
                } else {
                    allowed = 0L;
                    remaining = 0L;
                    retryAfterMs = Math.max(1L, windowMs - offsetMs);
                }
                return RespValue.array(List.of(
                        RespValue.integer(allowed),
                        RespValue.integer(remaining),
                        RespValue.integer(retryAfterMs)));
            }
        }
    }

    private record StoredValue(byte[] bytes, long expireAtMillis) {
        boolean isExpired() {
            return System.currentTimeMillis() >= expireAtMillis;
        }
    }

    private static final class TokenBucketState {
        double tokens;
        long lastMs;

        private TokenBucketState(double tokens, long lastMs) {
            this.tokens = tokens;
            this.lastMs = lastMs;
        }
    }

    private static final class SlidingWindowState {
        long savedWin = Long.MIN_VALUE;
        long curCount;
        long prevCount;
    }
}
