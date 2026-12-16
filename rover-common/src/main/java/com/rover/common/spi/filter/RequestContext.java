package com.rover.common.spi.filter;

import com.rover.common.spi.plugin.ResponseHeaderOp;
import java.util.Map;

/**
 * Author: Daylight
 * Created: 2026-08-08 16:53:00
 * Description: 网关请求上下文契约：过滤器与路由插件间传递共享属性、读写请求/响应元信息，并用完成标记驱动链路终止
 */
public interface RequestContext {

    /**
     * 读取过滤器共享属性。
     * 例如前面鉴权 Filter 放进去的用户信息，后面 Filter 还能取到。
     *
     * @param key 属性名
     * @return 属性值，不存在时为 null
     */
    Object getAttribute(String key);

    /**
     * 写入过滤器共享属性。
     *
     * @param key   属性名
     * @param value 属性值
     */
    void setAttribute(String key, Object value);

    /**
     * 当前请求路径，不含 query。
     * 例如 /api/uu/admin/list
     *
     * @return 原始请求路径
     */
    String getRequestPath();

    /** HTTP 请求方法（如 GET、POST）；不可用时返回空字符串。 */
    default String requestMethod() {
        return "";
    }

    /** 当前请求路径（不含 query）；默认委托给 {@link #getRequestPath()}，为 null 时返回空字符串。 */
    default String requestPath() {
        String path = getRequestPath();
        return path == null ? "" : path;
    }

    /** 当前请求完整 URI（含 query，若已被插件改写则返回改写后 URI）。 */
    default String requestUri() {
        return requestPath();
    }

    /** 客户端直连 IP；不可用时返回空字符串。 */
    default String clientIp() {
        return "";
    }

    /** 读取指定名称的首个 query 参数值；不存在时返回 null。 */
    default String queryParam(String name) {
        return null;
    }

    /** 读取请求头；未找到时返回 null。 */
    default String requestHeader(String name) {
        return null;
    }

    /** 覆盖写入请求头（传给后续插件与上游请求）。 */
    default void setRequestHeader(String name, String value) {
    }

    /** 追加请求头（传给后续插件与上游请求）。 */
    default void addRequestHeader(String name, String value) {
    }

    /** 移除请求头（传给后续插件与上游请求）。 */
    default void removeRequestHeader(String name) {
    }

    /** 改写转发给上游的请求 URI（如路径替换或补写 query）。 */
    default void setRequestUri(String uri) {
    }

    /** 登记响应头改写操作；代理层在向上游响应刷回客户端前按序应用。 */
    default void addResponseHeaderOp(ResponseHeaderOp op) {
    }

    /** 直接拒绝请求并写回文本响应。 */
    default void reject(int status, String body) {
        throw new UnsupportedOperationException("request rejection is not supported");
    }

    /** 直接短路写回自定义状态码、Content-Type、响应头与 UTF-8 响应体。 */
    default void writeResponse(int status, String contentType, Map<String, String> headers, String body) {
        reject(status, body);
    }

    /**
     * 响应是否已经由某个过滤器写回客户端。
     * 为 true 时，过滤器链应停止继续转发。
     *
     * @return true 表示请求已完成
     */
    boolean isCompleted();

    /**
     * 标记请求已完成。
     * 通常在过滤器自己写完响应后调用。
     */
    void markCompleted();
}
