package com.rover.gateway.core.plugin.builtin;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.rover.common.json.JsonCodec;
import com.rover.common.spi.filter.FilterChain;
import com.rover.common.spi.filter.RequestContext;
import com.rover.common.spi.plugin.PluginConfigReader;
import com.rover.common.spi.plugin.PluginMetadata;
import com.rover.common.spi.plugin.RoutePlugin;
import com.rover.common.spi.plugin.RoutePluginConstants;
import com.rover.common.spi.plugin.RoutePluginFactory;
import com.rover.common.util.Checks;
import com.rover.gateway.core.filter.GatewayRequestContext;
import io.netty.buffer.ByteBuf;
import io.netty.buffer.Unpooled;
import io.netty.channel.ChannelHandlerContext;
import io.netty.channel.ChannelInboundHandlerAdapter;
import io.netty.channel.ChannelPipeline;
import io.netty.handler.codec.http.DefaultLastHttpContent;
import io.netty.handler.codec.http.EmptyHttpHeaders;
import io.netty.handler.codec.http.FullHttpRequest;
import io.netty.handler.codec.http.HttpContent;
import io.netty.handler.codec.http.HttpHeaderNames;
import io.netty.handler.codec.http.HttpRequest;
import io.netty.handler.codec.http.HttpUtil;
import io.netty.handler.codec.http.LastHttpContent;
import io.netty.util.ReferenceCountUtil;
import java.io.ByteArrayOutputStream;
import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.NoSuchElementException;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.regex.Pattern;
import java.util.regex.PatternSyntaxException;

/**
 * 内置零新依赖请求入参前置校验插件（{@code request-validation}）：
 * 编译期预编译必填 Header/Query、Query 正则与递归 JSON Schema 规则树，
 * 运行期对违例请求立刻短路返回结构化 {@code 400 Bad Request} JSON 违例清单。
 */
public final class RequestValidationPluginFactory implements RoutePluginFactory {

    public static final String NAME = "request-validation";
    public static final int DEFAULT_PRIORITY = 115;

    public static final int DEFAULT_MAX_BODY_BYTES = 65_536;
    public static final int MAX_ALLOWED_BODY_BYTES = 10 * 1024 * 1024;
    public static final int DEFAULT_REJECT_STATUS = 400;
    public static final String BODY_INTERCEPTOR_NAME = "rover-request-validation-body";

    private static final String JSON_CONTENT_TYPE = "application/json; charset=UTF-8";
    private static final int MAX_SCHEMA_DEPTH = 32;
    private static final ObjectMapper OBJECT_MAPPER = new ObjectMapper();
    private static final Set<String> SUPPORTED_TYPES = Set.of(
            "object", "array", "string", "integer", "number", "boolean");

    private static final PluginMetadata METADATA = PluginMetadata.of(
            NAME,
            DEFAULT_PRIORITY,
            "零新依赖轻量 Header/Query 正则与递归 JSON Schema 请求入参校验插件",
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
        Map<String, Object> safe = config == null ? Map.of() : config;

        List<String> requiredHeaders = parseHeaderList(safe, "requiredHeaders");
        List<String> requiredQueryParams = parseNonBlankList(safe, "requiredQueryParams");
        Map<String, Pattern> queryPatterns = parseQueryPatterns(safe);
        int maxBodyBytes = Checks.inRange(
                PluginConfigReader.intValue(safe, "maxBodyBytes", DEFAULT_MAX_BODY_BYTES),
                1,
                MAX_ALLOWED_BODY_BYTES,
                () -> new IllegalArgumentException(
                        "配置项 'maxBodyBytes' 必须位于 1.." + MAX_ALLOWED_BODY_BYTES + " 之间"));
        int status = BuiltinPluginSupport.validateStatus(
                PluginConfigReader.intValue(safe, "status", DEFAULT_REJECT_STATUS),
                "status");
        SchemaNode bodySchema = parseBodySchema(safe.get("bodySchema"));

        return new RequestValidationPlugin(
                requiredHeaders, requiredQueryParams, queryPatterns, bodySchema, maxBodyBytes, status);
    }

    private static List<String> parseHeaderList(Map<String, Object> config, String key) {
        List<String> raw = BuiltinPluginSupport.stringOrList(config, key);
        for (String name : raw) {
            BuiltinPluginSupport.validateHeaderName(name, key);
        }
        return raw;
    }

    private static List<String> parseNonBlankList(Map<String, Object> config, String key) {
        List<String> raw = BuiltinPluginSupport.stringOrList(config, key);
        for (String item : raw) {
            Checks.isNotBlank(item, () -> new IllegalArgumentException("配置项 '" + key + "' 不能包含空白元素"));
        }
        return raw;
    }

    private static Map<String, Pattern> parseQueryPatterns(Map<String, Object> config) {
        Map<String, String> raw = PluginConfigReader.stringMap(config, "queryPatterns");
        if (raw.isEmpty()) {
            return Map.of();
        }
        Map<String, Pattern> compiled = new LinkedHashMap<>(raw.size());
        for (Map.Entry<String, String> entry : raw.entrySet()) {
            String param = Checks.isNotBlank(
                    entry.getKey(), () -> new IllegalArgumentException("配置项 'queryPatterns' 键名不能为空"));
            String regex = Checks.isNotBlank(
                    entry.getValue(),
                    () -> new IllegalArgumentException("配置项 'queryPatterns." + param + "' 正则不能为空"));
            try {
                compiled.put(param, Pattern.compile(regex));
            } catch (PatternSyntaxException ex) {
                throw new IllegalArgumentException(
                        "配置项 'queryPatterns." + param + "' 正则语法非法: " + regex, ex);
            }
        }
        return Collections.unmodifiableMap(compiled);
    }

    private static SchemaNode parseBodySchema(Object raw) {
        if (raw == null) {
            return null;
        }
        if (!(raw instanceof Map<?, ?> map)) {
            throw new IllegalArgumentException("配置项 'bodySchema' 必须为 JSON Schema 对象");
        }
        return compileSchemaNode(map, "bodySchema", 0);
    }

    private static SchemaNode compileSchemaNode(Map<?, ?> raw, String path, int depth) {
        Checks.isTrue(
                depth <= MAX_SCHEMA_DEPTH,
                () -> new IllegalArgumentException("bodySchema 嵌套深度超过上限 " + MAX_SCHEMA_DEPTH + ": " + path));

        String type = null;
        if (raw.containsKey("type") && raw.get("type") != null) {
            Object rawType = raw.get("type");
            if (!(rawType instanceof String text) || text.isBlank()) {
                throw new IllegalArgumentException(path + ".type 必须为非空字符串");
            }
            String normalized = text.strip().toLowerCase(Locale.ROOT);
            Checks.isTrue(
                    SUPPORTED_TYPES.contains(normalized),
                    () -> new IllegalArgumentException(
                            path + ".type 不支持的类型 '" + text + "'，仅支持 " + SUPPORTED_TYPES));
            type = normalized;
        }

        List<String> required = compileStringList(raw.get("required"), path + ".required");
        Integer minLength = compileNonNegativeInt(raw.get("minLength"), path + ".minLength");
        Integer maxLength = compileNonNegativeInt(raw.get("maxLength"), path + ".maxLength");
        if (minLength != null && maxLength != null && minLength > maxLength) {
            throw new IllegalArgumentException(path + ".minLength 不能大于 maxLength");
        }

        BigDecimal minimum = compileNumber(raw.get("minimum"), path + ".minimum");
        BigDecimal maximum = compileNumber(raw.get("maximum"), path + ".maximum");
        if (minimum != null && maximum != null && minimum.compareTo(maximum) > 0) {
            throw new IllegalArgumentException(path + ".minimum 不能大于 maximum");
        }

        Pattern pattern = null;
        if (raw.containsKey("pattern") && raw.get("pattern") != null) {
            if (!(raw.get("pattern") instanceof String regex) || regex.isEmpty()) {
                throw new IllegalArgumentException(path + ".pattern 必须为非空字符串");
            }
            try {
                pattern = Pattern.compile(regex);
            } catch (PatternSyntaxException ex) {
                throw new IllegalArgumentException(path + ".pattern 正则语法非法: " + regex, ex);
            }
        }

        List<Object> enumValues = null;
        if (raw.containsKey("enum") && raw.get("enum") != null) {
            if (!(raw.get("enum") instanceof Collection<?> items) || items.isEmpty()) {
                throw new IllegalArgumentException(path + ".enum 必须为非空数组");
            }
            enumValues = List.copyOf(items);
        }

        Map<String, SchemaNode> properties = Map.of();
        if (raw.containsKey("properties") && raw.get("properties") != null) {
            if (!(raw.get("properties") instanceof Map<?, ?> propMap)) {
                throw new IllegalArgumentException(path + ".properties 必须为对象映射");
            }
            Map<String, SchemaNode> compiledProps = new LinkedHashMap<>(propMap.size());
            for (Map.Entry<?, ?> entry : propMap.entrySet()) {
                if (!(entry.getKey() instanceof String propName) || propName.isEmpty()) {
                    throw new IllegalArgumentException(path + ".properties 键名必须为非空字符串");
                }
                if (!(entry.getValue() instanceof Map<?, ?> subSchema)) {
                    throw new IllegalArgumentException(
                            path + ".properties." + propName + " 必须为 JSON Schema 对象");
                }
                compiledProps.put(
                        propName,
                        compileSchemaNode(subSchema, path + ".properties." + propName, depth + 1));
            }
            properties = Collections.unmodifiableMap(compiledProps);
        }

        Boolean additionalProperties = null;
        if (raw.containsKey("additionalProperties") && raw.get("additionalProperties") != null) {
            if (!(raw.get("additionalProperties") instanceof Boolean flag)) {
                throw new IllegalArgumentException(path + ".additionalProperties 必须为布尔值");
            }
            additionalProperties = flag;
        }

        SchemaNode items = null;
        if (raw.containsKey("items") && raw.get("items") != null) {
            if (!(raw.get("items") instanceof Map<?, ?> itemSchema)) {
                throw new IllegalArgumentException(path + ".items 必须为 JSON Schema 对象");
            }
            items = compileSchemaNode(itemSchema, path + ".items", depth + 1);
        }

        Integer minItems = compileNonNegativeInt(raw.get("minItems"), path + ".minItems");
        Integer maxItems = compileNonNegativeInt(raw.get("maxItems"), path + ".maxItems");
        if (minItems != null && maxItems != null && minItems > maxItems) {
            throw new IllegalArgumentException(path + ".minItems 不能大于 maxItems");
        }

        return new SchemaNode(
                type, required, minLength, maxLength, minimum, maximum, pattern,
                enumValues, properties, additionalProperties, items, minItems, maxItems);
    }

    private static List<String> compileStringList(Object raw, String path) {
        if (raw == null) {
            return List.of();
        }
        if (!(raw instanceof Collection<?> col)) {
            throw new IllegalArgumentException(path + " 必须为字符串数组");
        }
        List<String> list = new ArrayList<>(col.size());
        for (Object item : col) {
            if (!(item instanceof String text) || text.isEmpty()) {
                throw new IllegalArgumentException(path + " 元素必须为非空字符串");
            }
            list.add(text);
        }
        return List.copyOf(list);
    }

    private static Integer compileNonNegativeInt(Object raw, String path) {
        if (raw == null) {
            return null;
        }
        if (raw instanceof Number num) {
            double d = num.doubleValue();
            if (!Double.isFinite(d) || d != Math.rint(d) || d < 0 || d > Integer.MAX_VALUE) {
                throw new IllegalArgumentException(path + " 必须为非负整数: " + raw);
            }
            return (int) d;
        }
        throw new IllegalArgumentException(path + " 必须为非负整数: " + raw);
    }

    private static BigDecimal compileNumber(Object raw, String path) {
        if (raw == null) {
            return null;
        }
        if (raw instanceof BigDecimal bd) {
            return bd;
        }
        if (raw instanceof Number num) {
            double d = num.doubleValue();
            Checks.isTrue(Double.isFinite(d), () -> new IllegalArgumentException(path + " 必须为有限数值: " + raw));
            return BigDecimal.valueOf(d);
        }
        throw new IllegalArgumentException(path + " 必须为数值: " + raw);
    }

    /** 单个字段校验违例记录。 */
    public record Violation(String field, String reason) {
    }

    /** 预编译的不可变 JSON Schema 节点。 */
    record SchemaNode(
            String type,
            List<String> required,
            Integer minLength,
            Integer maxLength,
            BigDecimal minimum,
            BigDecimal maximum,
            Pattern pattern,
            List<Object> enumValues,
            Map<String, SchemaNode> properties,
            Boolean additionalProperties,
            SchemaNode items,
            Integer minItems,
            Integer maxItems) {

        void validate(JsonNode node, String path, List<Violation> violations) {
            if (node == null || node.isNull()) {
                if (type != null) {
                    violations.add(new Violation(path, "expected type '" + type + "', got null"));
                } else if (enumValues != null && !matchesEnum(node, enumValues)) {
                    violations.add(new Violation(path, "value not in allowed enum " + enumValues));
                }
                return;
            }
            if (type != null && !matchesType(node, type)) {
                violations.add(new Violation(
                        path, "expected type '" + type + "', got " + actualTypeName(node)));
                return;
            }
            if (enumValues != null && !matchesEnum(node, enumValues)) {
                violations.add(new Violation(path, "value not in allowed enum " + enumValues));
            }
            if (node.isTextual()) {
                validateString(node.asText(), path, violations);
            } else if (node.isNumber()) {
                validateNumber(node.decimalValue(), path, violations);
            } else if (node.isObject()) {
                validateObject(node, path, violations);
            } else if (node.isArray()) {
                validateArray(node, path, violations);
            }
        }

        private void validateString(String value, String path, List<Violation> violations) {
            int len = value.length();
            if (minLength != null && len < minLength) {
                violations.add(new Violation(path, "length " + len + " is less than minLength " + minLength));
            }
            if (maxLength != null && len > maxLength) {
                violations.add(new Violation(path, "length " + len + " exceeds maxLength " + maxLength));
            }
            if (pattern != null && !pattern.matcher(value).find()) {
                violations.add(new Violation(path, "does not match pattern '" + pattern.pattern() + "'"));
            }
        }

        private void validateNumber(BigDecimal value, String path, List<Violation> violations) {
            if (minimum != null && value.compareTo(minimum) < 0) {
                violations.add(new Violation(path, "value " + value + " is less than minimum " + minimum));
            }
            if (maximum != null && value.compareTo(maximum) > 0) {
                violations.add(new Violation(path, "value " + value + " exceeds maximum " + maximum));
            }
        }

        private void validateObject(JsonNode node, String path, List<Violation> violations) {
            for (int i = 0; i < required.size(); i++) {
                String reqKey = required.get(i);
                if (!node.has(reqKey) || node.get(reqKey).isNull()) {
                    violations.add(new Violation(path + "." + reqKey, "missing required field"));
                }
            }
            for (Map.Entry<String, SchemaNode> entry : properties.entrySet()) {
                String key = entry.getKey();
                if (node.has(key)) {
                    entry.getValue().validate(node.get(key), path + "." + key, violations);
                }
            }
            if (Boolean.FALSE.equals(additionalProperties)) {
                Iterator<String> fieldNames = node.fieldNames();
                while (fieldNames.hasNext()) {
                    String name = fieldNames.next();
                    if (!properties.containsKey(name)) {
                        violations.add(new Violation(path + "." + name, "additional property is not allowed"));
                    }
                }
            }
        }

        private void validateArray(JsonNode node, String path, List<Violation> violations) {
            int size = node.size();
            if (minItems != null && size < minItems) {
                violations.add(new Violation(path, "array size " + size + " is less than minItems " + minItems));
            }
            if (maxItems != null && size > maxItems) {
                violations.add(new Violation(path, "array size " + size + " exceeds maxItems " + maxItems));
            }
            if (items != null) {
                for (int i = 0; i < size; i++) {
                    items.validate(node.get(i), path + "[" + i + "]", violations);
                }
            }
        }

        private static boolean matchesType(JsonNode node, String expected) {
            return switch (expected) {
                case "object" -> node.isObject();
                case "array" -> node.isArray();
                case "string" -> node.isTextual();
                case "integer" -> node.isIntegralNumber();
                case "number" -> node.isNumber();
                case "boolean" -> node.isBoolean();
                default -> false;
            };
        }

        private static String actualTypeName(JsonNode node) {
            if (node.isObject()) {
                return "object";
            }
            if (node.isArray()) {
                return "array";
            }
            if (node.isTextual()) {
                return "string";
            }
            if (node.isIntegralNumber()) {
                return "integer";
            }
            if (node.isNumber()) {
                return "number";
            }
            return node.isBoolean() ? "boolean" : node.getNodeType().name().toLowerCase(Locale.ROOT);
        }

        private static boolean matchesEnum(JsonNode node, List<Object> allowed) {
            for (int i = 0; i < allowed.size(); i++) {
                Object candidate = allowed.get(i);
                if (candidate == null) {
                    if (node == null || node.isNull()) {
                        return true;
                    }
                } else if (candidate instanceof String s && node.isTextual() && s.equals(node.asText())) {
                    return true;
                } else if (candidate instanceof Boolean b && node.isBoolean() && b == node.booleanValue()) {
                    return true;
                } else if (candidate instanceof Number n && node.isNumber()) {
                    BigDecimal expected = n instanceof BigDecimal bd ? bd : BigDecimal.valueOf(n.doubleValue());
                    if (expected.compareTo(node.decimalValue()) == 0) {
                        return true;
                    }
                }
            }
            return false;
        }
    }

    static final class RequestValidationPlugin implements RoutePlugin {

        private final List<String> requiredHeaders;
        private final List<String> requiredQueryParams;
        private final Map<String, Pattern> queryPatterns;
        private final SchemaNode bodySchema;
        private final int maxBodyBytes;
        private final int rejectStatus;

        RequestValidationPlugin(
                List<String> requiredHeaders, List<String> requiredQueryParams,
                Map<String, Pattern> queryPatterns, SchemaNode bodySchema, int maxBodyBytes, int rejectStatus) {
            this.requiredHeaders = requiredHeaders;
            this.requiredQueryParams = requiredQueryParams;
            this.queryPatterns = queryPatterns;
            this.bodySchema = bodySchema;
            this.maxBodyBytes = maxBodyBytes;
            this.rejectStatus = rejectStatus;
        }

        @Override
        public CompletableFuture<Void> execute(RequestContext context, FilterChain chain) {
            if (context.isCompleted()) {
                return CompletableFuture.completedFuture(null);
            }
            List<Violation> violations = new ArrayList<>();
            validateHeadersAndQuery(context, violations);

            if (bodySchema == null) {
                if (!violations.isEmpty()) {
                    rejectWithViolations(context, violations);
                    return CompletableFuture.completedFuture(null);
                }
                return chain.doFilter(context);
            }

            if (context instanceof GatewayRequestContext gw && gw.getRequest() != null) {
                HttpRequest request = gw.getRequest();
                long declaredLength = HttpUtil.getContentLength(request, -1L);
                if (declaredLength > maxBodyBytes) {
                    violations.add(new Violation(
                            "$", "body size " + declaredLength + " exceeds maxBodyBytes " + maxBodyBytes));
                    rejectWithViolations(context, violations);
                    return CompletableFuture.completedFuture(null);
                }

                if (request instanceof FullHttpRequest fullRequest) {
                    validateFullRequestBody(fullRequest.content(), violations);
                    if (!violations.isEmpty()) {
                        rejectWithViolations(context, violations);
                        return CompletableFuture.completedFuture(null);
                    }
                    return chain.doFilter(context);
                }

                boolean hasBody = declaredLength > 0L || request.headers().contains(HttpHeaderNames.TRANSFER_ENCODING);
                if (!hasBody) {
                    violations.add(new Violation("$", "request body is required"));
                    rejectWithViolations(context, violations);
                    return CompletableFuture.completedFuture(null);
                }

                // 若 Header/Query 已存在违例，无需缓冲正文直接拒绝。
                if (!violations.isEmpty()) {
                    rejectWithViolations(context, violations);
                    return CompletableFuture.completedFuture(null);
                }

                // 仅在 EventLoop 同步分发（onContent 尚未消费分片）时挂载有界拦截器，避免 bizGroup 异步线程下与已入队分片死锁。
                ChannelHandlerContext channelCtx = gw.getChannelContext();
                if (channelCtx != null && !channelCtx.isRemoved()
                        && channelCtx.channel() != null && channelCtx.channel().isActive()
                        && channelCtx.executor().inEventLoop()) {
                    return interceptStreamingBody(gw, channelCtx, chain);
                }
            }

            if (!violations.isEmpty()) {
                rejectWithViolations(context, violations);
                return CompletableFuture.completedFuture(null);
            }
            return chain.doFilter(context);
        }

        private void validateHeadersAndQuery(RequestContext context, List<Violation> violations) {
            for (int i = 0; i < requiredHeaders.size(); i++) {
                String header = requiredHeaders.get(i);
                String val = context.requestHeader(header);
                if (val == null || val.isBlank()) {
                    violations.add(new Violation("header:" + header, "missing required header"));
                }
            }
            for (int i = 0; i < requiredQueryParams.size(); i++) {
                String param = requiredQueryParams.get(i);
                String val = context.queryParam(param);
                if (val == null || val.isBlank()) {
                    violations.add(new Violation("query:" + param, "missing required query parameter"));
                }
            }
            for (Map.Entry<String, Pattern> entry : queryPatterns.entrySet()) {
                String param = entry.getKey();
                String val = context.queryParam(param);
                if (val != null && !entry.getValue().matcher(val).matches()) {
                    violations.add(new Violation(
                            "query:" + param, "does not match pattern '" + entry.getValue().pattern() + "'"));
                }
            }
        }

        private void validateFullRequestBody(ByteBuf content, List<Violation> violations) {
            int readable = content == null ? 0 : content.readableBytes();
            if (readable > maxBodyBytes) {
                violations.add(new Violation(
                        "$", "body size " + readable + " exceeds maxBodyBytes " + maxBodyBytes));
                return;
            }
            if (readable == 0) {
                violations.add(new Violation("$", "request body is required"));
                return;
            }
            String jsonText = content.toString(content.readerIndex(), readable, StandardCharsets.UTF_8);
            validateJsonBody(jsonText, violations);
        }

        void validateJsonBody(String jsonText, List<Violation> violations) {
            if (jsonText == null || jsonText.isBlank()) {
                violations.add(new Violation("$", "request body is required"));
                return;
            }
            JsonNode root;
            try {
                root = OBJECT_MAPPER.readTree(jsonText);
            } catch (JsonProcessingException ex) {
                violations.add(new Violation("$", "invalid JSON body: " + ex.getOriginalMessage()));
                return;
            }
            if (root == null) {
                violations.add(new Violation("$", "request body is required"));
                return;
            }
            bodySchema.validate(root, "$", violations);
        }

        private CompletableFuture<Void> interceptStreamingBody(
                GatewayRequestContext gw, ChannelHandlerContext channelCtx, FilterChain chain) {
            CompletableFuture<Void> result = new CompletableFuture<>();
            ChannelPipeline pipeline = channelCtx.pipeline();
            BoundedBodyValidatorHandler handler = new BoundedBodyValidatorHandler(gw, chain, result);
            try {
                if (pipeline.get(BODY_INTERCEPTOR_NAME) != null) {
                    pipeline.remove(BODY_INTERCEPTOR_NAME);
                }
                pipeline.addBefore(channelCtx.name(), BODY_INTERCEPTOR_NAME, handler);
            } catch (NoSuchElementException ex) {
                result.completeExceptionally(ex);
            }
            return result;
        }

        private void rejectWithViolations(RequestContext context, List<Violation> violations) {
            List<Map<String, String>> items = new ArrayList<>(violations.size());
            for (int i = 0; i < violations.size(); i++) {
                Violation v = violations.get(i);
                Map<String, String> row = new LinkedHashMap<>(2);
                row.put("field", v.field());
                row.put("reason", v.reason());
                items.add(row);
            }
            Map<String, Object> payload = new LinkedHashMap<>(3);
            payload.put("error", "request_validation_failed");
            payload.put("message", "Request validation failed");
            payload.put("violations", items);
            context.writeResponse(rejectStatus, JSON_CONTENT_TYPE, Map.of(), JsonCodec.toJson(payload));
        }

        /** 一次性有界请求体缓冲与校验处理器（仅用于 HTTP/1.1 流式入站且配置了 {@code bodySchema}）。 */
        private final class BoundedBodyValidatorHandler extends ChannelInboundHandlerAdapter {

            private final GatewayRequestContext gw;
            private final FilterChain chain;
            private final CompletableFuture<Void> result;
            private final ByteArrayOutputStream buffer = new ByteArrayOutputStream(256);
            private boolean overflow;
            private boolean finished;

            BoundedBodyValidatorHandler(
                    GatewayRequestContext gw, FilterChain chain, CompletableFuture<Void> result) {
                this.gw = gw;
                this.chain = chain;
                this.result = result;
            }

            @Override
            public void channelRead(ChannelHandlerContext ctx, Object msg) throws Exception {
                if (finished || !(msg instanceof HttpContent content)) {
                    ctx.fireChannelRead(msg);
                    return;
                }
                boolean isLast = content instanceof LastHttpContent;
                try {
                    ByteBuf data = content.content();
                    int readable = data.readableBytes();
                    if (!overflow && buffer.size() + readable > maxBodyBytes) {
                        overflow = true;
                        buffer.reset();
                    } else if (!overflow && readable > 0) {
                        byte[] chunk = new byte[readable];
                        data.getBytes(data.readerIndex(), chunk);
                        buffer.write(chunk, 0, chunk.length);
                    }
                } finally {
                    ReferenceCountUtil.safeRelease(content);
                }

                if (!isLast) {
                    return;
                }
                finished = true;
                removeSelf(ctx);

                List<Violation> violations = new ArrayList<>();
                if (overflow) {
                    violations.add(new Violation("$", "body exceeds maxBodyBytes " + maxBodyBytes));
                } else {
                    byte[] rawBytes = buffer.toByteArray();
                    validateJsonBody(new String(rawBytes, StandardCharsets.UTF_8), violations);
                    if (violations.isEmpty()) {
                        gw.getBodyPipe().offer(new DefaultLastHttpContent(
                                rawBytes.length == 0 ? Unpooled.EMPTY_BUFFER : Unpooled.wrappedBuffer(rawBytes),
                                EmptyHttpHeaders.INSTANCE));
                        proceedChain();
                        return;
                    }
                }
                rejectWithViolations(gw, violations);
                result.complete(null);
            }

            @Override
            public void channelInactive(ChannelHandlerContext ctx) throws Exception {
                if (!finished) {
                    finished = true;
                    result.complete(null);
                }
                super.channelInactive(ctx);
            }

            private void proceedChain() {
                try {
                    CompletableFuture<Void> next = chain.doFilter(gw);
                    if (next == null || (next.isDone() && !next.isCompletedExceptionally())) {
                        result.complete(null);
                        return;
                    }
                    next.whenComplete((ignored, err) -> {
                        if (err != null) {
                            result.completeExceptionally(err);
                        } else {
                            result.complete(null);
                        }
                    });
                } catch (Throwable ex) {
                    result.completeExceptionally(ex);
                }
            }

            private void removeSelf(ChannelHandlerContext ctx) {
                try {
                    if (ctx.pipeline().context(this) != null) {
                        ctx.pipeline().remove(this);
                    }
                } catch (NoSuchElementException ignored) {
                    // 忽略并发摘除
                }
            }
        }
    }
}
