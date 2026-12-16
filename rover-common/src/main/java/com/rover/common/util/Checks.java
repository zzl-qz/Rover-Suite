package com.rover.common.util;

import java.util.function.Supplier;

/**
 * 轻量前置校验工具：收敛成片重复的 {@code if (...) throw} 样板，
 * 将异常类型与错误提示完全交由调用方通过 {@link Supplier} 决定。
 */
public final class Checks {

    private Checks() {
    }

    /** 断言条件成立，否则抛出调用方提供的异常。 */
    public static <E extends Throwable> void isTrue(boolean condition, Supplier<E> error) throws E {
        if (!condition) {
            throw error.get();
        }
    }

    /** 断言值非 null 并原样返回，便于直接参与赋值。 */
    public static <T, E extends Throwable> T isNotNull(T value, Supplier<E> error) throws E {
        if (value == null) {
            throw error.get();
        }
        return value;
    }

    /** 断言字符串非空白并返回 {@code strip()} 后的结果。 */
    public static <E extends Throwable> String isNotBlank(String value, Supplier<E> error) throws E {
        if (value == null || value.isBlank()) {
            throw error.get();
        }
        return value.strip();
    }

    /** 断言整数大于 0 并原样返回。 */
    public static <E extends Throwable> int isPositive(int value, Supplier<E> error) throws E {
        if (value <= 0) {
            throw error.get();
        }
        return value;
    }

    /** 断言整数落在闭区间 {@code [min, max]} 内并原样返回。 */
    public static <E extends Throwable> int inRange(int value, int min, int max, Supplier<E> error) throws E {
        if (value < min || value > max) {
            throw error.get();
        }
        return value;
    }
}
