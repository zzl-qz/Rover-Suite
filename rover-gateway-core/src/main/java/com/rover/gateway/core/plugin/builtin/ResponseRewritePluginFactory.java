package com.rover.gateway.core.plugin.builtin;

import com.rover.common.spi.filter.FilterChain;
import com.rover.common.spi.filter.RequestContext;
import com.rover.common.spi.plugin.PluginConfigReader;
import com.rover.common.spi.plugin.PluginMetadata;
import com.rover.common.spi.plugin.ResponseHeaderOp;
import com.rover.common.spi.plugin.RoutePlugin;
import com.rover.common.spi.plugin.RoutePluginConstants;
import com.rover.common.spi.plugin.RoutePluginFactory;
import io.netty.handler.codec.http.HttpHeaders;
import io.netty.util.AsciiString;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;

/**
 * 内置响应头改写插件（{@code response-rewrite}）：编译期严格禁止改写 HTTP 帧头并预打包为
 * 不可变 {@link ResponseHeaderOp} 与预编译 {@link AsciiString} 头名/头值数组，热路径零分配依次登记后放行。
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
        CompiledResponseOp[] compiled = new CompiledResponseOp[total];
        int idx = 0;
        for (Map.Entry<String, String> entry : setMap.entrySet()) {
            String name = validateResponseHeaderName(entry.getKey(), "set");
            String value = BuiltinPluginSupport.validateHeaderValue(entry.getValue(), "set");
            compiled[idx++] = CompiledResponseOp.set(name, value);
        }
        for (Map.Entry<String, String> entry : addMap.entrySet()) {
            String name = validateResponseHeaderName(entry.getKey(), "add");
            String value = BuiltinPluginSupport.validateHeaderValue(entry.getValue(), "add");
            compiled[idx++] = CompiledResponseOp.add(name, value);
        }
        for (String rawName : removeList) {
            String name = validateResponseHeaderName(rawName, "remove");
            compiled[idx++] = CompiledResponseOp.remove(name);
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

    /** 预编译响应头操作：保存不可变 SPI 操作实例与预编译 Netty {@link AsciiString} 头名/头值。 */
    record CompiledResponseOp(ResponseHeaderOp op, AsciiString asciiName, CharSequence compiledValue) {

        static CompiledResponseOp set(String name, String value) {
            return new CompiledResponseOp(
                    ResponseHeaderOp.set(name, value),
                    AsciiString.cached(name),
                    HeaderRewritePluginFactory.compileHeaderValue(value));
        }

        static CompiledResponseOp add(String name, String value) {
            return new CompiledResponseOp(
                    ResponseHeaderOp.add(name, value),
                    AsciiString.cached(name),
                    HeaderRewritePluginFactory.compileHeaderValue(value));
        }

        static CompiledResponseOp remove(String name) {
            return new CompiledResponseOp(
                    ResponseHeaderOp.remove(name),
                    AsciiString.cached(name),
                    null);
        }

        void applyTo(HttpHeaders headers) {
            switch (op.action()) {
                case SET -> headers.set(asciiName, compiledValue);
                case ADD -> headers.add(asciiName, compiledValue);
                case REMOVE -> headers.remove(asciiName);
            }
        }
    }

    static final class SingleOpResponseRewritePlugin implements RoutePlugin {

        private final CompiledResponseOp compiledOp;
        private final ResponseHeaderOp op;

        private SingleOpResponseRewritePlugin(CompiledResponseOp compiledOp) {
            this.compiledOp = compiledOp;
            this.op = compiledOp.op();
        }

        @Override
        public CompletableFuture<Void> execute(RequestContext context, FilterChain chain) {
            context.addResponseHeaderOp(op);
            return chain.doFilter(context);
        }

        CompiledResponseOp[] compiledOps() {
            return new CompiledResponseOp[] { compiledOp };
        }
    }

    static final class MultiOpResponseRewritePlugin implements RoutePlugin {

        private final CompiledResponseOp[] compiledOps;
        private final ResponseHeaderOp[] ops;

        private MultiOpResponseRewritePlugin(CompiledResponseOp[] compiledOps) {
            this.compiledOps = compiledOps;
            this.ops = new ResponseHeaderOp[compiledOps.length];
            for (int i = 0; i < compiledOps.length; i++) {
                this.ops[i] = compiledOps[i].op();
            }
        }

        @Override
        public CompletableFuture<Void> execute(RequestContext context, FilterChain chain) {
            for (int i = 0; i < ops.length; i++) {
                context.addResponseHeaderOp(ops[i]);
            }
            return chain.doFilter(context);
        }

        CompiledResponseOp[] compiledOps() {
            return compiledOps;
        }
    }
}
