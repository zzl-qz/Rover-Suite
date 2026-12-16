package com.rover.gateway.core.route;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.regex.Pattern;

/**
 * 路由路径模式解析器：将 {@code businessPrefix} 编译为结构化段序列，供校验器与 Radix Tree 共用。
 *
 * <p>支持的四种路径语义（100% 兼容存量前缀路由）：
 * <ul>
 *   <li>精确匹配：{@code =/api/health}（前导 {@code =} 表示仅匹配完全一致的路径）</li>
 *   <li>参数段匹配：{@code /api/users/:id}、{@code /api/users/:id/orders/:orderId}</li>
 *   <li>通配符兜底：{@code /static/*filepath}（捕获剩余路径到 {@code filepath}，必须位于末段）</li>
 *   <li>传统前缀匹配：{@code /api/order}（匹配 {@code /api/order} 及 {@code /api/order/...}，{@code /} 匹配所有路径）</li>
 * </ul>
 */
public final class RoutePathPattern {

    public static final char EXACT_MARKER = '=';
    public static final char PARAM_MARKER = ':';
    public static final char WILDCARD_MARKER = '*';

    private static final Pattern PARAM_NAME_PATTERN = Pattern.compile("[A-Za-z_][A-Za-z0-9_-]*");

    /** 模式类型及其用于同静态段数裁决的优先级秩（越大越具体）。 */
    public enum Kind {
        PREFIX(1),
        WILDCARD(2),
        PARAM(3),
        EXACT(4);

        private final int rank;

        Kind(int rank) {
            this.rank = rank;
        }

        public int rank() {
            return rank;
        }
    }

    /** 路径模式中的单个段。 */
    public record Segment(boolean param, boolean wildcard, String text) {
        public boolean isStatic() {
            return !param && !wildcard;
        }
    }

    private final String normalizedPattern;
    private final Kind kind;
    private final List<Segment> segments;
    private final int staticSegmentCount;
    private final int pathLength;
    private final String[] paramNames;
    private final String wildcardName;

    private RoutePathPattern(
            String normalizedPattern,
            Kind kind,
            List<Segment> segments,
            int staticSegmentCount,
            int pathLength,
            String[] paramNames,
            String wildcardName) {
        this.normalizedPattern = normalizedPattern;
        this.kind = kind;
        this.segments = List.copyOf(segments);
        this.staticSegmentCount = staticSegmentCount;
        this.pathLength = pathLength;
        this.paramNames = paramNames;
        this.wildcardName = wildcardName;
    }

    /** 去掉可选的前导精确匹配标记 {@code =}，便于 stripPrefix 等路径前缀校验。 */
    public static String stripExactMarker(String pattern) {
        if (pattern == null) {
            return null;
        }
        String trimmed = pattern.trim();
        if (!trimmed.isEmpty() && trimmed.charAt(0) == EXACT_MARKER) {
            return trimmed.substring(1);
        }
        return trimmed;
    }

    /** 解析并校验路径模式，非法语法抛出 {@link IllegalArgumentException}。 */
    public static RoutePathPattern parse(String rawPattern) {
        String normalized = RouteConfig.normalizePrefix(rawPattern);
        if (normalized == null || normalized.isBlank()) {
            throw new IllegalArgumentException("businessPrefix 不能为空");
        }
        boolean explicitExact = normalized.charAt(0) == EXACT_MARKER;
        String path = explicitExact ? normalized.substring(1) : normalized;
        if (!path.startsWith("/")) {
            throw new IllegalArgumentException("businessPrefix 必须以 / 开头: " + rawPattern);
        }

        List<Segment> segments = new ArrayList<>();
        List<String> paramNames = new ArrayList<>();
        Set<String> seenNames = new HashSet<>();
        String wildcardName = null;
        int staticCount = 0;

        if (!"/".equals(path)) {
            int pos = 1;
            int len = path.length();
            while (pos <= len) {
                int nextSlash = path.indexOf('/', pos);
                int end = nextSlash < 0 ? len : nextSlash;
                String rawSeg = path.substring(pos, end);
                if (rawSeg.isEmpty()) {
                    throw new IllegalArgumentException("businessPrefix 包含空路径段: " + rawPattern);
                }
                boolean isLast = nextSlash < 0;
                char first = rawSeg.charAt(0);
                if (first == PARAM_MARKER) {
                    String name = rawSeg.substring(1);
                    validateCaptureName(name, rawPattern, seenNames);
                    segments.add(new Segment(true, false, name));
                    paramNames.add(name);
                } else if (first == WILDCARD_MARKER) {
                    if (explicitExact) {
                        throw new IllegalArgumentException("精确匹配 (=) 不能与通配符 (*) 混用: " + rawPattern);
                    }
                    if (!isLast) {
                        throw new IllegalArgumentException("通配符段 (*) 必须位于路径末尾: " + rawPattern);
                    }
                    String name = rawSeg.substring(1);
                    if (!name.isEmpty()) {
                        validateCaptureName(name, rawPattern, seenNames);
                    }
                    wildcardName = name;
                    segments.add(new Segment(false, true, name));
                } else {
                    segments.add(new Segment(false, false, rawSeg));
                    staticCount++;
                }
                if (isLast) {
                    break;
                }
                pos = nextSlash + 1;
            }
        }

        Kind kind = resolveKind(explicitExact, !paramNames.isEmpty(), wildcardName != null);
        return new RoutePathPattern(
                normalized,
                kind,
                segments,
                staticCount,
                path.length(),
                paramNames.toArray(String[]::new),
                wildcardName);
    }

    private static Kind resolveKind(boolean explicitExact, boolean hasParam, boolean hasWildcard) {
        if (explicitExact) {
            return Kind.EXACT;
        }
        if (hasWildcard) {
            return Kind.WILDCARD;
        }
        if (hasParam) {
            return Kind.PARAM;
        }
        return Kind.PREFIX;
    }

    private static void validateCaptureName(String name, String rawPattern, Set<String> seenNames) {
        if (name.isEmpty() || !PARAM_NAME_PATTERN.matcher(name).matches()) {
            throw new IllegalArgumentException("路径参数名非法 '" + name + "': " + rawPattern);
        }
        if (!seenNames.add(name)) {
            throw new IllegalArgumentException("路径参数名重复 '" + name + "': " + rawPattern);
        }
    }

    public String normalizedPattern() {
        return normalizedPattern;
    }

    public Kind kind() {
        return kind;
    }

    public List<Segment> segments() {
        return segments;
    }

    public int staticSegmentCount() {
        return staticSegmentCount;
    }

    public int pathLength() {
        return pathLength;
    }

    public String[] paramNames() {
        return paramNames;
    }

    public String wildcardName() {
        return wildcardName;
    }

    public boolean hasWildcard() {
        return wildcardName != null;
    }

    public boolean hasCaptures() {
        return paramNames.length > 0 || (wildcardName != null && !wildcardName.isEmpty());
    }
}
