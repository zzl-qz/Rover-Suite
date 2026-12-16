package com.rover.common.spi.plugin;

import com.rover.common.util.Checks;
import java.math.BigDecimal;
import java.math.BigInteger;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 插件配置类型安全读取工具：将 YAML / JSON 反序列化得到的 {@code Map<String, Object>}
 * 安全提取为强类型字段，并在类型不匹配或缺失必填项时抛出清晰的中文 {@link IllegalArgumentException}。
 */
public final class PluginConfigReader {

    /** {@code (double) Long.MAX_VALUE} 会上舍入到 2^63，做 double -> long 范围校验时需严格小于该上界。 */
    private static final double DOUBLE_LONG_UPPER_EXCLUSIVE = 9223372036854775808.0d;
    private static final double DOUBLE_LONG_LOWER_INCLUSIVE = -9223372036854775808.0d;

    private PluginConfigReader() {
    }

    /** 读取可选字符串，缺失或为 null 时返回 {@code null}。 */
    public static String string(Map<String, Object> config, String key) {
        return string(config, key, null);
    }

    /** 读取可选字符串，缺失或为 null 时返回 {@code defaultValue}。 */
    public static String string(Map<String, Object> config, String key, String defaultValue) {
        Object raw = rawValue(config, key);
        if (raw == null) {
            return defaultValue;
        }
        if (raw instanceof String value) {
            return value;
        }
        throw new IllegalArgumentException("配置项 '" + key + "' 必须为字符串类型");
    }

    /** 读取必填非空白字符串，自动去除首尾空白。 */
    public static String requiredString(Map<String, Object> config, String key) {
        String value = string(config, key, null);
        return Checks.isNotBlank(value, () -> new IllegalArgumentException("缺少必填配置项 '" + key + "'"));
    }

    /** 读取整型配置项，支持整数数值与十进制数字字符串，拒绝小数与溢出值。 */
    public static int intValue(Map<String, Object> config, String key, int defaultValue) {
        Object raw = rawValue(config, key);
        if (raw == null) {
            return defaultValue;
        }
        if (raw instanceof Integer value) {
            return value;
        }
        if (raw instanceof Short || raw instanceof Byte) {
            return ((Number) raw).intValue();
        }
        if (raw instanceof Long value) {
            if (value < Integer.MIN_VALUE || value > Integer.MAX_VALUE) {
                throw new IllegalArgumentException("配置项 '" + key + "' 超出整数范围: " + value);
            }
            return value.intValue();
        }
        if (raw instanceof BigInteger value) {
            try {
                return value.intValueExact();
            } catch (ArithmeticException ex) {
                throw new IllegalArgumentException("配置项 '" + key + "' 超出整数范围: " + value, ex);
            }
        }
        if (raw instanceof BigDecimal value) {
            try {
                return value.intValueExact();
            } catch (ArithmeticException ex) {
                throw new IllegalArgumentException("配置项 '" + key + "' 必须为合法整数: " + value, ex);
            }
        }
        if (raw instanceof Number number) {
            double value = number.doubleValue();
            if (!Double.isFinite(value)
                    || value != Math.rint(value)
                    || value < Integer.MIN_VALUE
                    || value > Integer.MAX_VALUE) {
                throw new IllegalArgumentException("配置项 '" + key + "' 必须为合法整数: " + raw);
            }
            return (int) value;
        }
        if (raw instanceof String text) {
            try {
                return Integer.parseInt(text.strip());
            } catch (NumberFormatException ex) {
                throw new IllegalArgumentException("配置项 '" + key + "' 必须为整数: " + text, ex);
            }
        }
        throw new IllegalArgumentException("配置项 '" + key + "' 必须为整数类型");
    }

    /** 读取长整型配置项，支持整数数值与十进制数字字符串，拒绝小数与溢出值。 */
    public static long longValue(Map<String, Object> config, String key, long defaultValue) {
        Object raw = rawValue(config, key);
        if (raw == null) {
            return defaultValue;
        }
        if (raw instanceof Long || raw instanceof Integer || raw instanceof Short || raw instanceof Byte) {
            return ((Number) raw).longValue();
        }
        if (raw instanceof BigInteger value) {
            try {
                return value.longValueExact();
            } catch (ArithmeticException ex) {
                throw new IllegalArgumentException("配置项 '" + key + "' 超出长整数范围: " + value, ex);
            }
        }
        if (raw instanceof BigDecimal value) {
            try {
                return value.longValueExact();
            } catch (ArithmeticException ex) {
                throw new IllegalArgumentException("配置项 '" + key + "' 必须为合法长整数: " + value, ex);
            }
        }
        if (raw instanceof Number number) {
            double value = number.doubleValue();
            if (!Double.isFinite(value)
                    || value != Math.rint(value)
                    || value < DOUBLE_LONG_LOWER_INCLUSIVE
                    || value >= DOUBLE_LONG_UPPER_EXCLUSIVE) {
                throw new IllegalArgumentException("配置项 '" + key + "' 必须为合法长整数: " + raw);
            }
            return (long) value;
        }
        if (raw instanceof String text) {
            try {
                return Long.parseLong(text.strip());
            } catch (NumberFormatException ex) {
                throw new IllegalArgumentException("配置项 '" + key + "' 必须为长整数: " + text, ex);
            }
        }
        throw new IllegalArgumentException("配置项 '" + key + "' 必须为长整数类型");
    }

    /** 读取浮点配置项，支持有限数值与数字字符串，拒绝 NaN / Infinity。 */
    public static double doubleValue(Map<String, Object> config, String key, double defaultValue) {
        Object raw = rawValue(config, key);
        if (raw == null) {
            return defaultValue;
        }
        if (raw instanceof Number number) {
            double value = number.doubleValue();
            Checks.isTrue(
                    Double.isFinite(value),
                    () -> new IllegalArgumentException("配置项 '" + key + "' 必须为有限数值: " + raw));
            return value;
        }
        if (raw instanceof String text) {
            try {
                double value = Double.parseDouble(text.strip());
                Checks.isTrue(
                        Double.isFinite(value),
                        () -> new IllegalArgumentException("配置项 '" + key + "' 必须为有限数值: " + text));
                return value;
            } catch (NumberFormatException ex) {
                throw new IllegalArgumentException("配置项 '" + key + "' 必须为数值: " + text, ex);
            }
        }
        throw new IllegalArgumentException("配置项 '" + key + "' 必须为数值类型");
    }

    /** 读取布尔配置项，支持 {@link Boolean} 与 {@code "true"} / {@code "false"} 字符串。 */
    public static boolean boolValue(Map<String, Object> config, String key, boolean defaultValue) {
        Object raw = rawValue(config, key);
        if (raw == null) {
            return defaultValue;
        }
        if (raw instanceof Boolean value) {
            return value;
        }
        if (raw instanceof String text) {
            String trimmed = text.strip();
            if ("true".equalsIgnoreCase(trimmed)) {
                return true;
            }
            if ("false".equalsIgnoreCase(trimmed)) {
                return false;
            }
            throw new IllegalArgumentException("配置项 '" + key + "' 必须为布尔值(true/false): " + text);
        }
        throw new IllegalArgumentException("配置项 '" + key + "' 必须为布尔类型");
    }

    /** 读取不可变字符串列表，缺失或为 null 时返回空列表。 */
    public static List<String> stringList(Map<String, Object> config, String key) {
        Object raw = rawValue(config, key);
        if (raw == null) {
            return List.of();
        }
        if (!(raw instanceof Collection<?> items)) {
            throw new IllegalArgumentException("配置项 '" + key + "' 必须为字符串列表");
        }
        if (items.isEmpty()) {
            return List.of();
        }
        List<String> result = new ArrayList<>(items.size());
        for (Object item : items) {
            if (!(item instanceof String text)) {
                throw new IllegalArgumentException("配置项 '" + key + "' 的列表元素必须全部为非空字符串");
            }
            result.add(text);
        }
        return List.copyOf(result);
    }

    /** 读取保持插入顺序的不可变字符串映射，缺失或为 null 时返回空映射。 */
    public static Map<String, String> stringMap(Map<String, Object> config, String key) {
        Object raw = rawValue(config, key);
        if (raw == null) {
            return Map.of();
        }
        if (!(raw instanceof Map<?, ?> map)) {
            throw new IllegalArgumentException("配置项 '" + key + "' 必须为字符串键值映射");
        }
        if (map.isEmpty()) {
            return Map.of();
        }
        Map<String, String> result = new LinkedHashMap<>(map.size());
        for (Map.Entry<?, ?> entry : map.entrySet()) {
            if (!(entry.getKey() instanceof String entryKey) || entryKey.isBlank()) {
                throw new IllegalArgumentException("配置项 '" + key + "' 的映射键必须为非空字符串");
            }
            if (!(entry.getValue() instanceof String entryValue)) {
                throw new IllegalArgumentException("配置项 '" + key + "' 中键 '" + entryKey + "' 的值必须为字符串");
            }
            result.put(entryKey, entryValue);
        }
        return Collections.unmodifiableMap(result);
    }

    private static Object rawValue(Map<String, Object> config, String key) {
        Checks.isNotBlank(key, () -> new IllegalArgumentException("配置项键名不能为空"));
        if (config == null) {
            return null;
        }
        return config.get(key);
    }
}
