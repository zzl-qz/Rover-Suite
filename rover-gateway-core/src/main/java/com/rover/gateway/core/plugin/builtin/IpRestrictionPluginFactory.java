package com.rover.gateway.core.plugin.builtin;

import com.rover.common.spi.plugin.PluginConfigReader;
import com.rover.common.spi.plugin.PluginMetadata;
import com.rover.common.spi.plugin.RoutePlugin;
import com.rover.common.spi.plugin.RoutePluginConstants;
import com.rover.common.spi.plugin.RoutePluginFactory;
import com.rover.common.util.Checks;
import java.util.Map;
import java.util.concurrent.CompletableFuture;

/**
 * 内置 IP 黑白名单插件（{@code ip-restriction}）：支持 IPv4/IPv6 CIDR 与 IPv4-mapped IPv6，
 * 优先命中黑名单拒绝，再校验白名单。
 */
public final class IpRestrictionPluginFactory implements RoutePluginFactory {

    public static final String NAME = "ip-restriction";
    public static final int DEFAULT_PRIORITY = 100;

    private static final int DEFAULT_STATUS = 403;
    private static final String DEFAULT_MESSAGE = "Forbidden";
    private static final PluginMetadata METADATA = PluginMetadata.of(
            NAME,
            DEFAULT_PRIORITY,
            "基于预编译 IPv4/IPv6 CIDR 规则执行客户端 IP 黑白名单访问控制",
            RoutePluginConstants.SOURCE_BUILTIN);

    @Override
    public String name() {
        return NAME;
    }

    @Override
    public int defaultPriority() {
        return DEFAULT_PRIORITY;
    }

    @Override
    public PluginMetadata metadata() {
        return METADATA;
    }

    @Override
    public RoutePlugin create(Map<String, Object> config) {
        IpMatcher whitelist = IpMatcher.compile(PluginConfigReader.stringList(config, "whitelist"), "whitelist");
        IpMatcher blacklist = IpMatcher.compile(PluginConfigReader.stringList(config, "blacklist"), "blacklist");
        Checks.isTrue(
                !whitelist.isEmpty() || !blacklist.isEmpty(),
                () -> new IllegalArgumentException("ip-restriction 插件必须至少配置 whitelist 或 blacklist 之一"));
        int status = BuiltinPluginSupport.validateStatus(
                PluginConfigReader.intValue(config, "status", DEFAULT_STATUS),
                "status");
        String message = PluginConfigReader.string(config, "message", DEFAULT_MESSAGE);
        boolean hasBlacklist = !blacklist.isEmpty();
        boolean hasWhitelist = !whitelist.isEmpty();
        return (context, chain) -> {
            String clientIp = context.clientIp();
            if (hasBlacklist && blacklist.matches(clientIp)) {
                context.reject(status, message);
                return CompletableFuture.completedFuture(null);
            }
            if (hasWhitelist && !whitelist.matches(clientIp)) {
                context.reject(status, message);
                return CompletableFuture.completedFuture(null);
            }
            return chain.doFilter(context);
        };
    }
}
