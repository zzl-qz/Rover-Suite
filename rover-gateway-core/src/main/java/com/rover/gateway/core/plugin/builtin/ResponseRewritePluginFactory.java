package com.rover.gateway.core.plugin.builtin;

import com.rover.common.spi.filter.FilterChain;
import com.rover.common.spi.filter.RequestContext;
import com.rover.common.spi.plugin.PluginConfigReader;
import com.rover.common.spi.plugin.PluginMetadata;
import com.rover.common.spi.plugin.ResponseHeaderOp;
import com.rover.common.spi.plugin.RoutePlugin;
import com.rover.common.spi.plugin.RoutePluginConstants;
import com.rover.common.spi.plugin.RoutePluginFactory;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;

/**
 * 内置响应头改写插件（{@code response-rewrite}）：编译期严格禁止改写 HTTP 帧头并预打包为
 * 不可变 {@link ResponseHeaderOp} 数组，热路径零分配依次登记后放行。
 */
public final class ResponseRewritePluginFactory implements RoutePluginFactory {

    public static final String NAME = "response-rewrite";
    public static final int DEFAULT_PRIORITY = 450;

    private static final PluginMetadata METADATA = PluginMetadata.of(
            NAME,
            DEFAULT_PRIORITY,
            "在上游响应刷回客户端前批量覆盖、追加或移除响应头（禁止修改 HTTP 帧头）",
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
        Map<String, String> setMap = PluginConfigReader.stringMap(config, "set");
        Map<String, String> addMap = PluginConfigReader.stringMap(config, "add");
        List<String> removeList = PluginConfigReader.stringList(config, "remove");

        int total = setMap.size() + addMap.size() + removeList.size();
        if (total == 0) {
            return (context, chain) -> chain.doFilter(context);
        }
        ResponseHeaderOp[] compiled = new ResponseHeaderOp[total];
        int idx = 0;
        for (Map.Entry<String, String> entry : setMap.entrySet()) {
            String name = validateResponseHeaderName(entry.getKey(), "set");
            String value = BuiltinPluginSupport.validateHeaderValue(entry.getValue(), "set");
            compiled[idx++] = ResponseHeaderOp.set(name, value);
        }
        for (Map.Entry<String, String> entry : addMap.entrySet()) {
            String name = validateResponseHeaderName(entry.getKey(), "add");
            String value = BuiltinPluginSupport.validateHeaderValue(entry.getValue(), "add");
            compiled[idx++] = ResponseHeaderOp.add(name, value);
        }
        for (String rawName : removeList) {
            String name = validateResponseHeaderName(rawName, "remove");
            compiled[idx++] = ResponseHeaderOp.remove(name);
        }
        if (compiled.length == 1) {
            return new SingleOpResponseRewritePlugin(compiled[0]);
        }
        return new MultiOpResponseRewritePlugin(compiled);
    }

    private static String validateResponseHeaderName(String rawName, String field) {
        String name = BuiltinPluginSupport.validateHeaderName(rawName, field);
        BuiltinPluginSupport.rejectFramingHeader(name);
        return name;
    }

    private static final class SingleOpResponseRewritePlugin implements RoutePlugin {

        private final ResponseHeaderOp op;

        private SingleOpResponseRewritePlugin(ResponseHeaderOp op) {
            this.op = op;
        }

        @Override
        public CompletableFuture<Void> execute(RequestContext context, FilterChain chain) {
            context.addResponseHeaderOp(op);
            return chain.doFilter(context);
        }
    }

    private static final class MultiOpResponseRewritePlugin implements RoutePlugin {

        private final ResponseHeaderOp[] ops;

        private MultiOpResponseRewritePlugin(ResponseHeaderOp[] ops) {
            this.ops = ops;
        }

        @Override
        public CompletableFuture<Void> execute(RequestContext context, FilterChain chain) {
            for (int i = 0; i < ops.length; i++) {
                context.addResponseHeaderOp(ops[i]);
            }
            return chain.doFilter(context);
        }
    }
}
