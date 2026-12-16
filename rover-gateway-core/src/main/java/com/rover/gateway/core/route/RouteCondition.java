package com.rover.gateway.core.route;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Locale;

/**
 * 路由匹配条件（对标 APISIX vars）：支持按请求头（header）或查询参数（query）进行多维匹配。
 *
 * <ul>
 *   <li>{@code source}: {@code "header"} 或 {@code "query"}</li>
 *   <li>{@code operator}: {@code "=="}、{@code "!="}、{@code "~="}（正则，使用 {@code Matcher.find()}，全串匹配请用 {@code ^...$}）、
 *       {@code "in"}（值在 {@code values} 集合中）、{@code "exists"}（存在且非空白）</li>
 * </ul>
 */
public record RouteCondition(
        String source,
        String name,
        String operator,
        String value,
        List<String> values) {

    public static final String SOURCE_HEADER = "header";
    public static final String SOURCE_QUERY = "query";

    public static final String OP_EQUALS = "==";
    public static final String OP_NOT_EQUALS = "!=";
    public static final String OP_REGEX = "~=";
    public static final String OP_IN = "in";
    public static final String OP_EXISTS = "exists";

    public RouteCondition {
        source = source == null ? null : source.trim().toLowerCase(Locale.ROOT);
        name = name == null ? null : name.trim();
        operator = operator == null ? null : operator.trim().toLowerCase(Locale.ROOT);
        values = freezeValues(values);
    }

    /** 构造单值匹配条件（== / != / ~=）。 */
    public static RouteCondition of(String source, String name, String operator, String value) {
        return new RouteCondition(source, name, operator, value, List.of());
    }

    /** 构造集合成员匹配条件（in）。 */
    public static RouteCondition in(String source, String name, List<String> values) {
        return new RouteCondition(source, name, OP_IN, null, values);
    }

    /** 构造存在性匹配条件（exists）。 */
    public static RouteCondition exists(String source, String name) {
        return new RouteCondition(source, name, OP_EXISTS, null, List.of());
    }

    private static List<String> freezeValues(List<String> raw) {
        if (raw == null || raw.isEmpty()) {
            return List.of();
        }
        List<String> copy = new ArrayList<>(raw.size());
        copy.addAll(raw);
        return Collections.unmodifiableList(copy);
    }
}
