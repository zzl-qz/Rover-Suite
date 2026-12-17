package com.rover.gateway.core.plugin.ext;

import com.rover.common.util.Checks;
import io.netty.channel.unix.DomainSocketAddress;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.SocketAddress;
import java.net.StandardProtocolFamily;
import java.net.StandardSocketOptions;
import java.net.UnixDomainSocketAddress;
import java.nio.channels.SocketChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.InvalidPathException;
import java.nio.file.Path;

/**
 * 外部插件 Runner 传输端点描述：统一解析并校验 Unix Domain Socket（{@code unix:///path.sock}）
 * 与 TCP（{@code tcp://host:port}）两类连接地址。
 */
public final class ExtPluginEndpoint {

    public static final String SCHEME_UNIX = "unix://";
    public static final String SCHEME_TCP = "tcp://";

    private static final int PORT_MIN = 1;
    private static final int PORT_MAX = 65535;
    private static final int MAX_UNIX_PATH_BYTES = 103;

    /** 传输通道类型。 */
    public enum Kind {
        UNIX,
        TCP
    }

    private final Kind kind;
    private final String raw;
    private final SocketAddress socketAddress;
    private final DomainSocketAddress domainSocketAddress;

    private ExtPluginEndpoint(
            Kind kind,
            String raw,
            SocketAddress socketAddress,
            DomainSocketAddress domainSocketAddress) {
        this.kind = kind;
        this.raw = raw;
        this.socketAddress = socketAddress;
        this.domainSocketAddress = domainSocketAddress;
    }

    /**
     * 解析并校验外部插件 socket 地址。
     *
     * @param raw {@code unix:///path/to/runner.sock} 或 {@code tcp://host:port}
     * @return 解析后的不可变端点对象
     * @throws IllegalArgumentException 格式非法或参数越界时抛出
     */
    public static ExtPluginEndpoint parse(String raw) {
        String trimmed = Checks.isNotBlank(raw, () -> new IllegalArgumentException("配置项 'socket' 不能为空"));
        if (trimmed.startsWith(SCHEME_UNIX)) {
            return parseUnix(trimmed);
        }
        if (trimmed.startsWith(SCHEME_TCP)) {
            return parseTcp(trimmed);
        }
        throw new IllegalArgumentException(
                "配置项 'socket' 必须以 'unix:///' 或 'tcp://' 开头: " + trimmed);
    }

    private static ExtPluginEndpoint parseUnix(String raw) {
        String pathText = raw.substring(SCHEME_UNIX.length());
        Checks.isTrue(
                pathText.startsWith("/") && pathText.length() > 1,
                () -> new IllegalArgumentException("Unix Domain Socket 路径必须为绝对路径（unix:///...）: " + raw));
        Checks.isTrue(
                pathText.indexOf('\0') < 0 && pathText.indexOf('\r') < 0 && pathText.indexOf('\n') < 0,
                () -> new IllegalArgumentException("Unix Domain Socket 路径包含非法控制字符: " + raw));
        Path path;
        try {
            path = Path.of(pathText).normalize();
        } catch (InvalidPathException ex) {
            throw new IllegalArgumentException("Unix Domain Socket 路径格式非法: " + raw, ex);
        }
        String normalized = path.toString();
        Checks.isTrue(
                normalized.getBytes(StandardCharsets.UTF_8).length <= MAX_UNIX_PATH_BYTES,
                () -> new IllegalArgumentException(
                        "Unix Domain Socket 路径长度不能超过 " + MAX_UNIX_PATH_BYTES + " 字节: " + normalized));
        return new ExtPluginEndpoint(
                Kind.UNIX,
                SCHEME_UNIX + normalized,
                UnixDomainSocketAddress.of(path),
                new DomainSocketAddress(normalized));
    }

    private static ExtPluginEndpoint parseTcp(String raw) {
        String authority = raw.substring(SCHEME_TCP.length());
        Checks.isTrue(
                !authority.isEmpty()
                        && authority.indexOf('/') < 0
                        && authority.indexOf('?') < 0
                        && authority.indexOf('#') < 0
                        && authority.indexOf('@') < 0
                        && !containsControlOrWhitespace(authority),
                () -> new IllegalArgumentException("TCP socket 地址格式必须为 tcp://host:port: " + raw));
        String host;
        String portText;
        if (authority.startsWith("[")) {
            int closeBracket = authority.indexOf(']');
            Checks.isTrue(
                    closeBracket > 1 && closeBracket + 2 <= authority.length()
                            && authority.charAt(closeBracket + 1) == ':',
                    () -> new IllegalArgumentException("IPv6 TCP socket 地址格式必须为 tcp://[host]:port: " + raw));
            host = authority.substring(1, closeBracket);
            portText = authority.substring(closeBracket + 2);
        } else {
            int colon = authority.lastIndexOf(':');
            Checks.isTrue(
                    colon > 0 && colon == authority.indexOf(':') && colon < authority.length() - 1,
                    () -> new IllegalArgumentException("TCP socket 地址必须包含 host:port: " + raw));
            host = authority.substring(0, colon);
            portText = authority.substring(colon + 1);
        }
        int port;
        try {
            port = Integer.parseInt(portText);
        } catch (NumberFormatException ex) {
            throw new IllegalArgumentException("TCP socket 端口必须为整数: " + raw, ex);
        }
        Checks.inRange(
                port,
                PORT_MIN,
                PORT_MAX,
                () -> new IllegalArgumentException("TCP socket 端口必须在 1..65535 之间: " + port));
        return new ExtPluginEndpoint(Kind.TCP, raw, InetSocketAddress.createUnresolved(host, port), null);
    }

    private static boolean containsControlOrWhitespace(String text) {
        for (int i = 0; i < text.length(); i++) {
            char ch = text.charAt(i);
            if (ch <= 0x20 || ch >= 0x7F) {
                return true;
            }
        }
        return false;
    }

    public Kind kind() {
        return kind;
    }

    public String raw() {
        return raw;
    }

    public boolean isTcp() {
        return kind == Kind.TCP;
    }

    /** 返回 Netty 原生 UDS 连接目标（仅 {@link Kind#UNIX} 有效）。 */
    public DomainSocketAddress toDomainSocketAddress() {
        Checks.isTrue(kind == Kind.UNIX && domainSocketAddress != null,
                () -> new IllegalStateException("仅 UNIX 端点支持 DomainSocketAddress: " + raw));
        return domainSocketAddress;
    }

    /** 返回 Netty Bootstrap 使用的远端地址（UNIX 返回缓存的 DomainSocketAddress，TCP 返回未解析地址交由 Netty 异步解析）。 */
    public SocketAddress resolveNettyAddress() {
        return kind == Kind.UNIX ? domainSocketAddress : socketAddress;
    }

    /** 返回连接目标地址；TCP 每次创建解析地址以支持 DNS 变化。 */
    public SocketAddress resolveAddress() {
        if (kind == Kind.UNIX) {
            return socketAddress;
        }
        InetSocketAddress unresolved = (InetSocketAddress) socketAddress;
        return new InetSocketAddress(unresolved.getHostString(), unresolved.getPort());
    }

    /** 打开对应协议族的非阻塞 {@link SocketChannel}。 */
    public SocketChannel openChannel() throws IOException {
        SocketChannel channel = kind == Kind.UNIX
                ? SocketChannel.open(StandardProtocolFamily.UNIX)
                : SocketChannel.open();
        try {
            channel.configureBlocking(false);
            if (kind == Kind.TCP) {
                channel.setOption(StandardSocketOptions.TCP_NODELAY, Boolean.TRUE);
                channel.setOption(StandardSocketOptions.SO_KEEPALIVE, Boolean.TRUE);
            }
            return channel;
        } catch (IOException | RuntimeException ex) {
            try {
                channel.close();
            } catch (IOException suppressed) {
                ex.addSuppressed(suppressed);
            }
            throw ex;
        }
    }

    @Override
    public String toString() {
        return raw;
    }
}
