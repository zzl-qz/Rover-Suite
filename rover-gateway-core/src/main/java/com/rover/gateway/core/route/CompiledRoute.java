package com.rover.gateway.core.route;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.function.Function;
import java.util.regex.Pattern;

/**
 * 预编译的单条路由匹配单元：在构建 {@link RadixRouteTree} 时一次性编译方法位掩码、规范化 Host、
 * 正则条件、集合条件与多维特异性分值，使运行时匹配保持 O(1) 位运算与零正则编译开销。
 */
final class CompiledRoute {

    static final int METHOD_NONE = 0;
    static final int METHOD_GET = 1 << 0;
    static final int METHOD_POST = 1 << 1;
    static final int METHOD_PUT = 1 << 2;
    static final int METHOD_DELETE = 1 << 3;
    static final int METHOD_PATCH = 1 << 4;
    static final int METHOD_HEAD = 1 << 5;
    static final int METHOD_OPTIONS = 1 << 6;
    static final int METHOD_TRACE = 1 << 7;
    static final int METHOD_CONNECT = 1 << 8;
    private static final int METHOD_UNKNOWN = 1 << 30;

    private static final int SCORE_EXACT_HOST = 4;
    private static final int SCORE_WILDCARD_HOST = 2;
    private static final int SCORE_METHODS = 2;
    private static final int SCORE_PER_CONDITION = 2;

    /** 节点内候选列表降序比较器：优先级与特异性高者排前。 */
    static final Comparator<CompiledRoute> DESCENDING_SPECIFICITY = (a, b) -> {
        if (a == b) {
            return 0;
        }
        return a.beats(b) ? -1 : 1;
    };

    private enum ConditionOp {
        EQUALS,
        NOT_EQUALS,
        REGEX,
        IN,
        EXISTS
    }

    private static final class CompiledCondition {
        final boolean header;
        final String name;
        final ConditionOp op;
        final String expectedValue;
        final Pattern regex;
        final Set<String> allowedValues;

        CompiledCondition(
                boolean header,
                String name,
                ConditionOp op,
                String expectedValue,
                Pattern regex,
                Set<String> allowedValues) {
            this.header = header;
            this.name = name;
            this.op = op;
            this.expectedValue = expectedValue;
            this.regex = regex;
            this.allowedValues = allowedValues;
        }
    }

    final RouteConfig route;
    final RoutePathPattern pattern;
    final int methodBitmask;
    final String[] exactHosts;
    final String[] wildcardSuffixes;
    final boolean hasHostRestriction;
    final CompiledCondition[] conditions;
    final int priority;
    final int staticSegmentCount;
    final int patternKindRank;
    final int pathLength;
    final int dimensionScore;
    final int registrationOrder;
    final String[] paramNames;
    final String wildcardName;
    final boolean hasNamedWildcard;

    private CompiledRoute(
            RouteConfig route,
            RoutePathPattern pattern,
            int methodBitmask,
            String[] exactHosts,
            String[] wildcardSuffixes,
            CompiledCondition[] conditions,
            int registrationOrder) {
        this.route = route;
        this.pattern = pattern;
        this.methodBitmask = methodBitmask;
        this.exactHosts = exactHosts;
        this.wildcardSuffixes = wildcardSuffixes;
        this.hasHostRestriction = exactHosts.length > 0 || wildcardSuffixes.length > 0;
        this.conditions = conditions;
        this.priority = route.getPriority() == null ? 0 : route.getPriority();
        this.staticSegmentCount = pattern.staticSegmentCount();
        this.patternKindRank = pattern.kind().rank();
        this.pathLength = pattern.pathLength();
        this.dimensionScore = computeDimensionScore(exactHosts, wildcardSuffixes, methodBitmask, conditions);
        this.registrationOrder = registrationOrder;
        this.paramNames = pattern.paramNames();
        this.wildcardName = pattern.wildcardName();
        this.hasNamedWildcard = wildcardName != null && !wildcardName.isEmpty();
    }

    static CompiledRoute compile(RouteConfig route, RoutePathPattern pattern, int registrationOrder) {
        int bitmask = compileMethodBitmask(route.getMethods());
        List<String> exactList = new ArrayList<>();
        List<String> wildcardList = new ArrayList<>();
        compileHosts(route.getHosts(), exactList, wildcardList);
        CompiledCondition[] compiledConditions = compileConditions(route.getConditions());
        return new CompiledRoute(
                route,
                pattern,
                bitmask,
                exactList.toArray(String[]::new),
                wildcardList.toArray(String[]::new),
                compiledConditions,
                registrationOrder);
    }

    /** 校验非路径维度（Method 位掩码 -> Host -> Header/Query 条件），按成本从低到高短路。 */
    boolean matchesDimensions(RouteMatchRequest request, int requestMethodBit, String normalizedHost) {
        if (methodBitmask != METHOD_NONE && (methodBitmask & requestMethodBit) == 0) {
            return false;
        }
        if (hasHostRestriction && !matchesHost(normalizedHost)) {
            return false;
        }
        return conditions.length == 0 || matchesConditions(request);
    }

    /**
     * 比较两条候选路由的综合优先级：
     * {@code (priority, staticSegmentCount, patternKindRank, pathLength, dimensionScore, -registrationOrder)}。
     */
    boolean beats(CompiledRoute other) {
        if (other == null) {
            return true;
        }
        if (priority != other.priority) {
            return priority > other.priority;
        }
        if (staticSegmentCount != other.staticSegmentCount) {
            return staticSegmentCount > other.staticSegmentCount;
        }
        if (patternKindRank != other.patternKindRank) {
            return patternKindRank > other.patternKindRank;
        }
        if (pathLength != other.pathLength) {
            return pathLength > other.pathLength;
        }
        if (dimensionScore != other.dimensionScore) {
            return dimensionScore > other.dimensionScore;
        }
        return registrationOrder < other.registrationOrder;
    }

    /** 无分配将 HTTP 方法名转为单比特掩码。 */
    static int methodBit(String method) {
        if (method == null || method.isEmpty()) {
            return METHOD_NONE;
        }
        return switch (method.length()) {
            case 3 -> {
                if ("GET".equalsIgnoreCase(method)) {
                    yield METHOD_GET;
                }
                if ("PUT".equalsIgnoreCase(method)) {
                    yield METHOD_PUT;
                }
                yield METHOD_NONE;
            }
            case 4 -> {
                if ("POST".equalsIgnoreCase(method)) {
                    yield METHOD_POST;
                }
                if ("HEAD".equalsIgnoreCase(method)) {
                    yield METHOD_HEAD;
                }
                yield METHOD_NONE;
            }
            case 5 -> {
                if ("PATCH".equalsIgnoreCase(method)) {
                    yield METHOD_PATCH;
                }
                if ("TRACE".equalsIgnoreCase(method)) {
                    yield METHOD_TRACE;
                }
                yield METHOD_NONE;
            }
            case 6 -> "DELETE".equalsIgnoreCase(method) ? METHOD_DELETE : METHOD_NONE;
            case 7 -> {
                if ("OPTIONS".equalsIgnoreCase(method)) {
                    yield METHOD_OPTIONS;
                }
                if ("CONNECT".equalsIgnoreCase(method)) {
                    yield METHOD_CONNECT;
                }
                yield METHOD_NONE;
            }
            default -> METHOD_NONE;
        };
    }

    /** 规范化入站 HTTP Host 头：去空白、去 :port（兼容 IPv6 [::1]:8080）、转小写。 */
    static String normalizeRequestHost(String rawHost) {
        if (rawHost == null) {
            return null;
        }
        String host = rawHost.trim();
        if (host.isEmpty()) {
            return null;
        }
        if (host.charAt(0) == '[') {
            int close = host.indexOf(']');
            if (close > 0) {
                host = host.substring(0, close + 1);
            }
        } else {
            int colon = host.indexOf(':');
            if (colon >= 0) {
                host = host.substring(0, colon);
            }
        }
        return host.isEmpty() ? null : host.toLowerCase(Locale.ROOT);
    }

    private boolean matchesHost(String normalizedHost) {
        if (normalizedHost == null || normalizedHost.isEmpty()) {
            return false;
        }
        for (String exact : exactHosts) {
            if (exact.equals(normalizedHost)) {
                return true;
            }
        }
        for (String suffix : wildcardSuffixes) {
            if (normalizedHost.length() > suffix.length() && normalizedHost.endsWith(suffix)) {
                return true;
            }
        }
        return false;
    }

    private boolean matchesConditions(RouteMatchRequest request) {
        for (CompiledCondition cond : conditions) {
            Function<String, String> lookup = cond.header ? request.headerLookup() : request.queryLookup();
            if (lookup == null) {
                return false;
            }
            String actual = lookup.apply(cond.name);
            boolean matched = switch (cond.op) {
                case EQUALS -> actual != null && actual.equals(cond.expectedValue);
                case NOT_EQUALS -> actual == null || !actual.equals(cond.expectedValue);
                case REGEX -> actual != null && cond.regex.matcher(actual).find();
                case IN -> actual != null && cond.allowedValues.contains(actual);
                case EXISTS -> actual != null && !actual.isBlank();
            };
            if (!matched) {
                return false;
            }
        }
        return true;
    }

    private static int compileMethodBitmask(List<String> methods) {
        if (methods == null || methods.isEmpty()) {
            return METHOD_NONE;
        }
        int mask = METHOD_NONE;
        for (String raw : methods) {
            if (raw != null && !raw.isBlank()) {
                int bit = methodBit(raw.trim());
                mask |= bit == METHOD_NONE ? METHOD_UNKNOWN : bit;
            }
        }
        return mask;
    }

    private static void compileHosts(
            List<String> hosts, List<String> exactOut, List<String> wildcardSuffixOut) {
        if (hosts == null || hosts.isEmpty()) {
            return;
        }
        for (String raw : hosts) {
            if (raw == null || raw.isBlank()) {
                continue;
            }
            String normalized = raw.trim().toLowerCase(Locale.ROOT);
            if (normalized.startsWith("*.")) {
                // 保留前导点 ".example.com"，确保 "evil-example.com" 不会误匹配 "*.example.com"
                wildcardSuffixOut.add(normalized.substring(1));
            } else {
                exactOut.add(normalized);
            }
        }
    }

    private static CompiledCondition[] compileConditions(List<RouteCondition> rawConditions) {
        if (rawConditions == null || rawConditions.isEmpty()) {
            return new CompiledCondition[0];
        }
        List<CompiledCondition> compiled = new ArrayList<>(rawConditions.size());
        for (RouteCondition cond : rawConditions) {
            if (cond == null) {
                continue;
            }
            boolean isHeader = RouteCondition.SOURCE_HEADER.equals(cond.source());
            ConditionOp op = parseOp(cond.operator());
            Pattern regex = op == ConditionOp.REGEX ? Pattern.compile(cond.value()) : null;
            Set<String> allowed = op == ConditionOp.IN ? Set.copyOf(cond.values()) : Set.of();
            compiled.add(new CompiledCondition(isHeader, cond.name(), op, cond.value(), regex, allowed));
        }
        return compiled.toArray(CompiledCondition[]::new);
    }

    private static ConditionOp parseOp(String operator) {
        if (RouteCondition.OP_EQUALS.equals(operator)) {
            return ConditionOp.EQUALS;
        }
        if (RouteCondition.OP_NOT_EQUALS.equals(operator)) {
            return ConditionOp.NOT_EQUALS;
        }
        if (RouteCondition.OP_REGEX.equals(operator)) {
            return ConditionOp.REGEX;
        }
        if (RouteCondition.OP_IN.equals(operator)) {
            return ConditionOp.IN;
        }
        if (RouteCondition.OP_EXISTS.equals(operator)) {
            return ConditionOp.EXISTS;
        }
        throw new IllegalArgumentException("不支持的条件操作符: " + operator);
    }

    private static int computeDimensionScore(
            String[] exactHosts,
            String[] wildcardSuffixes,
            int methodBitmask,
            CompiledCondition[] conditions) {
        int score = 0;
        if (exactHosts.length > 0) {
            score += SCORE_EXACT_HOST;
        } else if (wildcardSuffixes.length > 0) {
            score += SCORE_WILDCARD_HOST;
        }
        if (methodBitmask != METHOD_NONE) {
            score += SCORE_METHODS;
        }
        score += conditions.length * SCORE_PER_CONDITION;
        return score;
    }
}
