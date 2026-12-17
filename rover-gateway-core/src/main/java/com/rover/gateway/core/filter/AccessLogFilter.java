package com.rover.gateway.core.filter;

import com.rover.common.spi.filter.Filter;
import com.rover.common.spi.filter.FilterChain;
import com.rover.common.spi.filter.RequestContext;
import com.rover.gateway.core.logging.AccessLogRecord;
import com.rover.gateway.core.logging.AccessLogSettings;
import com.rover.gateway.core.logging.AsyncAccessLogWriter;
import com.rover.gateway.core.proxy.HttpProxyClient;
import com.rover.gateway.core.route.RouteConfig;
import com.rover.gateway.core.trace.W3cTraceContext;
import java.util.concurrent.CompletableFuture;
import lombok.extern.slf4j.Slf4j;

/**
 * Author: Daylight
 * Created: 2026-08-08 15:36:00
 * Description: 内置访问日志过滤器；默认 debug 静默零开销，亦可选挂载异步无锁结构化日志引擎。
 */
@Slf4j
public class AccessLogFilter implements Filter, AutoCloseable {

    /** 尽量靠前执行，保证大部分请求都能打到访问日志。 */
    public static final int ORDER = Integer.MIN_VALUE + 100;

    private static final long NANOS_PER_MILLI = 1_000_000L;
    private static final int DEFAULT_OK_STATUS = 200;
    private static final int DEFAULT_ERROR_STATUS = 500;

    private final AsyncAccessLogWriter asyncWriter;
    private final AccessLogSettings asyncSettings;
    private final boolean ownsWriter;

    /** 默认构造：保持原有低开销行为（仅在 DEBUG 级别激活日志，默认 INFO 热路径零分配透传）。 */
    public AccessLogFilter() {
        this.asyncWriter = null;
        this.asyncSettings = null;
        this.ownsWriter = false;
    }

    /** 可选构造：挂载共享的异步无锁访问日志写入引擎。 */
    public AccessLogFilter(AsyncAccessLogWriter asyncWriter, AccessLogSettings asyncSettings) {
        this(asyncWriter, asyncSettings, false);
    }

    /** 可选构造：按配置创建过滤器独占的异步无锁访问日志引擎。 */
    public AccessLogFilter(AccessLogSettings asyncSettings) {
        this(new AsyncAccessLogWriter(asyncSettings), asyncSettings, true);
    }

    private AccessLogFilter(AsyncAccessLogWriter asyncWriter, AccessLogSettings asyncSettings, boolean ownsWriter) {
        this.asyncWriter = asyncWriter;
        this.asyncSettings = asyncSettings != null
                ? asyncSettings
                : (asyncWriter == null ? null : asyncWriter.settings());
        this.ownsWriter = ownsWriter;
    }

    /** @return 过滤器名称 */
    @Override
    public String getName() {
        return "access-log";
    }

    /** @return 执行顺序，尽量靠前保证可观测性 */
    @Override
    public int getOrder() {
        return ORDER;
    }

    /**
     * 请求结束后记录访问日志：
     * 未挂载异步引擎且 logger 未开 DEBUG 时直接透传，零 Future 阶段与零对象分配。
     */
    @Override
    public CompletableFuture<Void> doFilter(RequestContext context, FilterChain chain) {
        boolean debugEnabled = log.isDebugEnabled();
        if (asyncWriter == null && !debugEnabled) {
            return chain.doFilter(context);
        }
        long startNanos = context instanceof GatewayRequestContext gw ? gw.getStartNanos() : System.nanoTime();
        return chain.doFilter(context).whenComplete((ignored, err) -> {
            long costMillis = Math.max(0L, (System.nanoTime() - startNanos) / NANOS_PER_MILLI);
            if (debugEnabled && log.isDebugEnabled() && context instanceof GatewayRequestContext gatewayContext) {
                log.debug("{}", formatAccessLog(gatewayContext, costMillis));
            }
            if (asyncWriter != null) {
                emitAsyncLog(context, err, costMillis);
            }
        });
    }

    @Override
    public void close() {
        if (ownsWriter && asyncWriter != null) {
            asyncWriter.close();
        }
    }

    /** 格式化结构化访问日志行，包含 W3C {@code traceId} 与 {@code spanId}。 */
    public static String formatAccessLog(GatewayRequestContext gatewayContext, long costMillis) {
        W3cTraceContext traceContext = gatewayContext.traceContext();
        RouteConfig route = gatewayContext.getRoute();
        Integer statusCode = gatewayContext.getStatusCode();
        String targetUrl = gatewayContext.getTargetUrl() == null
                ? "-"
                : HttpProxyClient.redactTargetUrl(gatewayContext.getTargetUrl());
        return "Gateway request completed: traceId=" + traceContext.traceId()
                + " spanId=" + traceContext.spanId()
                + ", method=" + gatewayContext.getRequest().method()
                + ", requestPath=" + gatewayContext.getRequestPath()
                + ", routeId=" + (route == null ? "-" : route.getId())
                + ", businessPrefix=" + (route == null ? "-" : route.getBusinessPrefix())
                + ", targetUrl=" + targetUrl
                + ", statusCode=" + (statusCode == null ? "-" : statusCode)
                + ", costMillis=" + costMillis;
    }

    private void emitAsyncLog(RequestContext context, Throwable err, long costMillis) {
        int status = resolveStatus(context, err);
        if (asyncSettings != null && !asyncSettings.shouldSample(status, costMillis)) {
            return;
        }
        AccessLogRecord record = AccessLogRecord.fromContext(context, asyncSettings, status, costMillis);
        asyncWriter.offer(record);
    }

    private static int resolveStatus(RequestContext context, Throwable err) {
        if (context instanceof GatewayRequestContext gw && gw.getStatusCode() != null) {
            return gw.getStatusCode();
        }
        return err != null ? DEFAULT_ERROR_STATUS : DEFAULT_OK_STATUS;
    }
}
