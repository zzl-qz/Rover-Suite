package com.rover.gateway.core.plugin.builtin;

import com.rover.common.spi.filter.FilterChain;
import com.rover.common.spi.filter.RequestContext;
import com.rover.common.spi.plugin.ResponseHeaderOp;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.CompletableFuture;

/**
 * 测试用轻量 {@link RequestContext} 桩：记录请求头改写、URI 改写、响应头操作、属性与短路响应。
 */
final class StubRequestContext implements RequestContext {

    static final FilterChain NOOP_CHAIN = ctx -> CompletableFuture.completedFuture(null);

    private String method = "GET";
    private String path = "/api/test";
    private String uri = "/api/test";
    private String clientIp = "127.0.0.1";
    private final Map<String, List<String>> headers = new LinkedHashMap<>();
    private final Map<String, String> queryParams = new HashMap<>();
    private final Map<String, Object> attributes = new HashMap<>();
    private final List<ResponseHeaderOp> responseHeaderOps = new ArrayList<>();

    private boolean completed;
    private Integer responseStatus;
    private String responseContentType;
    private Map<String, String> responseHeaders;
    private String responseBody;
    private boolean chainInvoked;

    StubRequestContext method(String method) {
        this.method = method;
        return this;
    }

    StubRequestContext path(String path) {
        this.path = path;
        this.uri = path;
        return this;
    }

    StubRequestContext uri(String uri) {
        this.uri = uri;
        int q = uri.indexOf('?');
        this.path = q >= 0 ? uri.substring(0, q) : uri;
        return this;
    }

    StubRequestContext clientIp(String clientIp) {
        this.clientIp = clientIp;
        return this;
    }

    StubRequestContext header(String name, String value) {
        setRequestHeader(name, value);
        return this;
    }

    StubRequestContext query(String name, String value) {
        queryParams.put(name, value);
        return this;
    }

    FilterChain trackingChain() {
        return ctx -> {
            chainInvoked = true;
            return CompletableFuture.completedFuture(null);
        };
    }

    boolean chainInvoked() {
        return chainInvoked;
    }

    Integer responseStatus() {
        return responseStatus;
    }

    String responseContentType() {
        return responseContentType;
    }

    Map<String, String> responseHeaders() {
        return responseHeaders;
    }

    String responseBody() {
        return responseBody;
    }

    List<ResponseHeaderOp> responseHeaderOps() {
        return responseHeaderOps;
    }

    List<String> requestHeaders(String name) {
        List<String> values = headers.get(name.toLowerCase(Locale.ROOT));
        return values == null ? List.of() : List.copyOf(values);
    }

    void resetResponseState() {
        this.completed = false;
        this.responseStatus = null;
        this.responseContentType = null;
        this.responseHeaders = null;
        this.responseBody = null;
        this.chainInvoked = false;
        this.responseHeaderOps.clear();
    }

    @Override
    public Object getAttribute(String key) {
        return attributes.get(key);
    }

    @Override
    public void setAttribute(String key, Object value) {
        attributes.put(key, value);
    }

    @Override
    public String getRequestPath() {
        return path;
    }

    @Override
    public String requestMethod() {
        return method;
    }

    @Override
    public String requestUri() {
        return uri;
    }

    @Override
    public String clientIp() {
        return clientIp;
    }

    @Override
    public String queryParam(String name) {
        return queryParams.get(name);
    }

    @Override
    public String requestHeader(String name) {
        List<String> values = headers.get(name.toLowerCase(Locale.ROOT));
        return values == null || values.isEmpty() ? null : values.get(0);
    }

    @Override
    public void setRequestHeader(String name, String value) {
        List<String> list = new ArrayList<>(1);
        list.add(value);
        headers.put(name.toLowerCase(Locale.ROOT), list);
    }

    @Override
    public void addRequestHeader(String name, String value) {
        headers.computeIfAbsent(name.toLowerCase(Locale.ROOT), ignored -> new ArrayList<>()).add(value);
    }

    @Override
    public void removeRequestHeader(String name) {
        headers.remove(name.toLowerCase(Locale.ROOT));
    }

    @Override
    public void setRequestUri(String uri) {
        this.uri = uri;
    }

    @Override
    public void addResponseHeaderOp(ResponseHeaderOp op) {
        if (op != null) {
            responseHeaderOps.add(op);
        }
    }

    @Override
    public void reject(int status, String body) {
        this.completed = true;
        this.responseStatus = status;
        this.responseContentType = "text/plain; charset=UTF-8";
        this.responseHeaders = Map.of();
        this.responseBody = body;
    }

    @Override
    public void writeResponse(int status, String contentType, Map<String, String> headers, String body) {
        this.completed = true;
        this.responseStatus = status;
        this.responseContentType = contentType;
        this.responseHeaders = headers == null ? Map.of() : Map.copyOf(headers);
        this.responseBody = body;
    }

    @Override
    public boolean isCompleted() {
        return completed;
    }

    @Override
    public void markCompleted() {
        this.completed = true;
    }
}
