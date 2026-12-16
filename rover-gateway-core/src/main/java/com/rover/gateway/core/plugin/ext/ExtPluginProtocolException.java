package com.rover.gateway.core.plugin.ext;

import java.io.IOException;

/**
 * RVRP 二进制 RPC 协议或响应语义校验异常（魔数错误、版本不兼容、帧超限、非法响应头或帧头注入等）。
 */
public class ExtPluginProtocolException extends IOException {

    public ExtPluginProtocolException(String message) {
        super(message);
    }

    public ExtPluginProtocolException(String message, Throwable cause) {
        super(message, cause);
    }
}
