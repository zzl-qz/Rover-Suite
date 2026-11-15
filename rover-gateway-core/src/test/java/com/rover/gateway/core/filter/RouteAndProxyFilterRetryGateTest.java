package com.rover.gateway.core.filter;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.rover.gateway.core.proxy.HttpProxyClient.ProxyResult;
import com.rover.gateway.core.proxy.InboundBodyPipe;
import io.netty.handler.codec.http.LastHttpContent;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/**
 * IKVCJ8：开启换台重试后，成功响应写完后仍会补写一个 502。
 *
 * <p>补写错误包的闸门是 {@link RouteAndProxyFilter#isRetryableFailure}：
 * 只有首枪真的没拿到任何响应时才算失败，否则会把一个完整响应之后的 keep-alive
 * 连接再写第二个响应。
 */
class RouteAndProxyFilterRetryGateTest {

    private static final int MAX_BODY_BYTES = 1 << 20;

    // ---------- 正常路径：上游真的返回了状态码 ----------

    @Test
    @DisplayName("200 成功响应不算失败，不会补写 502")
    void successIsNotRetryableFailure() {
        assertFalse(RouteAndProxyFilter.isRetryableFailure(ProxyResult.upstream(200, 5)));
    }

    @Test
    @DisplayName("3xx / 4xx / 5xx 都是已交付的响应，同样不补写")
    void anyDeliveredStatusIsNotRetryableFailure() {
        for (int status : new int[] { 204, 301, 304, 400, 401, 404, 429, 500, 502, 503, 504 }) {
            assertFalse(RouteAndProxyFilter.isRetryableFailure(ProxyResult.upstream(status, 5)),
                    "status " + status + " 已经有响应，不应再补写错误包");
        }
    }

    // ---------- 失败路径：首枪没拿到任何响应 ----------

    @Test
    @DisplayName("连接失败要补写")
    void connectFailureIsRetryableFailure() {
        // connect=true, timeout=false, status=0
        assertTrue(RouteAndProxyFilter.isRetryableFailure(ProxyResult.gateway(0, 5, true, false)));
    }

    @Test
    @DisplayName("请求超时要补写")
    void timeoutIsRetryableFailure() {
        assertTrue(RouteAndProxyFilter.isRetryableFailure(ProxyResult.gateway(0, 5, false, true)));
    }

    @Test
    @DisplayName("没有任何状态码（status<=0）视为未交付")
    void missingStatusIsRetryableFailure() {
        assertTrue(RouteAndProxyFilter.isRetryableFailure(
                new ProxyResult(0, 5, false, false, "GATEWAY", "PROXY_RESPONSE", false)));
    }

    @Test
    @DisplayName("网关自己生成的 502 且原因是连接失败，仍算失败")
    void gatewayGeneratedBadGatewayWithConnectFailure() {
        assertTrue(RouteAndProxyFilter.isRetryableFailure(ProxyResult.gateway(502, 5, true, false)));
    }

    // ---------- 边界 ----------

    @Test
    @DisplayName("null 结果不补写，避免空指针与重复写")
    void nullResultIsNotRetryableFailure() {
        assertFalse(RouteAndProxyFilter.isRetryableFailure(null));
    }

    @Test
    @DisplayName("status=1 这种非常规值也算已交付，不补写")
    void nonStandardPositiveStatusIsNotRetryableFailure() {
        assertFalse(RouteAndProxyFilter.isRetryableFailure(
                new ProxyResult(1, 5, false, false, "UPSTREAM", "NONE", true)));
    }

    // ---------- shouldRetry 的既有语义不能被破坏 ----------

    @Test
    @DisplayName("shouldRetry 只在「deferredError + 连接失败 + body 可重放」时为真")
    void shouldRetryOnlyForConnectFailureWithReplayableBody() {
        InboundBodyPipe replayable = new InboundBodyPipe(MAX_BODY_BYTES);
        replayable.offer(LastHttpContent.EMPTY_LAST_CONTENT);

        // 错误被推迟回写、且是连接失败 → 可以换台
        assertTrue(RouteAndProxyFilter.shouldRetry(true, deferredConnectFailure(), replayable));

        // 正常响应即使在重试开启时也不换台
        assertFalse(RouteAndProxyFilter.shouldRetry(true, ProxyResult.upstream(200, 5), replayable));

        // 超时不换台
        assertFalse(RouteAndProxyFilter.shouldRetry(true,
                new ProxyResult(0, 5, true, true, "GATEWAY", "UPSTREAM_TIMEOUT", true, true), replayable));

        // 错误没有推迟（已经写给客户端了），不能再换台
        assertFalse(RouteAndProxyFilter.shouldRetry(true,
                ProxyResult.gateway(0, 5, true, false), replayable));

        // 未开启重试
        assertFalse(RouteAndProxyFilter.shouldRetry(false, deferredConnectFailure(), replayable));

        // body 不可重放
        assertFalse(RouteAndProxyFilter.shouldRetry(true, deferredConnectFailure(), null));
    }

    /** 构造一个「错误推迟回写 + 连接失败」的结果。 */
    private static ProxyResult deferredConnectFailure() {
        return new ProxyResult(0, 5, true, false, "GATEWAY", "CONNECT", true, true);
    }

    @Test
    @DisplayName("已 abort 的 body 不可重放")
    void abortedBodyIsNotReplayable() {
        InboundBodyPipe aborted = new InboundBodyPipe(MAX_BODY_BYTES);
        aborted.abort();
        assertFalse(RouteAndProxyFilter.shouldRetry(true,
                ProxyResult.gateway(0, 5, true, false), aborted));
    }
}