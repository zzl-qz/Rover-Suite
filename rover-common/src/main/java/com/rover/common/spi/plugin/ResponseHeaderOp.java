package com.rover.common.spi.plugin;

import com.rover.common.util.Checks;

/**
 * 响应头改写操作记录：由插件在请求处理阶段登记，代理层在向上游响应头刷写客户端前按序应用。
 *
 * @param action 操作类型（SET / ADD / REMOVE）
 * @param name   响应头名称
 * @param value  响应头值（{@link Action#REMOVE} 时可为 {@code null}）
 */
public record ResponseHeaderOp(Action action, String name, String value) {

    /** 响应头操作类型。 */
    public enum Action {
        SET,
        ADD,
        REMOVE
    }

    public ResponseHeaderOp {
        Checks.isNotNull(action, () -> new IllegalArgumentException("响应头操作类型不能为空"));
        name = Checks.isNotBlank(name, () -> new IllegalArgumentException("响应头名称不能为空"));
        if (action != Action.REMOVE && value == null) {
            throw new IllegalArgumentException("响应头 '" + name + "' 的值不能为 null");
        }
    }

    /** 覆盖写入指定响应头。 */
    public static ResponseHeaderOp set(String name, String value) {
        return new ResponseHeaderOp(Action.SET, name, value);
    }

    /** 追加指定响应头。 */
    public static ResponseHeaderOp add(String name, String value) {
        return new ResponseHeaderOp(Action.ADD, name, value);
    }

    /** 移除指定响应头。 */
    public static ResponseHeaderOp remove(String name) {
        return new ResponseHeaderOp(Action.REMOVE, name, null);
    }
}
