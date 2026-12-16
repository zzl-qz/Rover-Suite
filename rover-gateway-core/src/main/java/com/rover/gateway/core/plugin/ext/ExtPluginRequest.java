package com.rover.gateway.core.plugin.ext;

import com.rover.common.util.Checks;
import java.util.List;
import java.util.Map;

/**
 * 发送给外部多语言 Runner 的 {@code REQ_CALL} 请求载荷。
 *
 * @param conf     本次路由按序执行的外部插件配置列表
 * @param method   HTTP 方法（如 GET/POST）
 * @param path     请求路径（不含 query）
 * @param uri      完整请求 URI（含 query）
 * @param clientIp 客户端直连 IP
 * @param headers  当前请求头快照
 */
public record ExtPluginRequest(
        List<ExtPluginConf> conf,
        String method,
        String path,
        String uri,
        String clientIp,
        Map<String, String> headers) {

    public ExtPluginRequest {
        Checks.isNotNull(conf, () -> new IllegalArgumentException("外部插件 conf 列表不能为 null"));
        method = method == null ? "" : method;
        path = path == null ? "" : path;
        uri = uri == null ? path : uri;
        clientIp = clientIp == null ? "" : clientIp;
        headers = headers == null ? Map.of() : headers;
    }
}
