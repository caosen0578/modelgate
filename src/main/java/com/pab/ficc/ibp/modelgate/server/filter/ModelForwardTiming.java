package com.pab.ficc.ibp.modelgate.server.filter;

import com.pab.ficc.ibp.modelgate.server.adapter.ResponseTelemetry;
import lombok.extern.slf4j.Slf4j;
import org.springframework.cloud.gateway.route.Route;
import org.springframework.core.io.buffer.DataBuffer;
import org.springframework.web.server.ResponseStatusException;
import org.springframework.web.server.ServerWebExchange;
import reactor.core.publisher.SignalType;
import reactor.netty.http.client.HttpClientResponse;

import java.time.Duration;
import java.util.concurrent.TimeUnit;

import static org.springframework.cloud.gateway.support.RouteMetadataUtils.RESPONSE_TIMEOUT_ATTR;
import static org.springframework.cloud.gateway.support.ServerWebExchangeUtils.CLIENT_RESPONSE_ATTR;

/** 旁路记录模型转发阶段，时间均相对进入 TraceFilter，-1 表示该阶段未发生。 */
@Slf4j
final class ModelForwardTiming {
    static final String ATTRIBUTE = ModelForwardTiming.class.getName();
    private static final long SLOW_REQUEST_MS = 30_000;

    private final long beganNanos = System.nanoTime();
    private final Duration globalTimeout;
    private Route route;
    private volatile long forwardStartMs = -1;
    private volatile long upstreamHeadersMs = -1;
    private volatile long firstBodyMs = -1;
    private volatile long commitMs = -1;
    private volatile int upstreamStatus;
    private volatile Throwable failure;

    ModelForwardTiming(Duration globalTimeout) {
        this.globalTimeout = globalTimeout;
    }

    void forwarding(Route route) {
        this.route = route;
        forwardStartMs = elapsedMs();
    }

    void observeUpstreamHeaders(ServerWebExchange exchange) {
        if (upstreamHeadersMs >= 0) return;
        HttpClientResponse response = exchange.getAttribute(CLIENT_RESPONSE_ATTR);
        if (response != null) {
            upstreamStatus = response.status().code();
            upstreamHeadersMs = elapsedMs();
        }
    }

    /** 记录协议适配后进入下行写入链的第一个真实正文块，心跳由后续环节追加。 */
    void observeBody(DataBuffer buffer) {
        if (firstBodyMs < 0 && buffer.readableByteCount() > 0) firstBodyMs = elapsedMs();
    }

    void committing() {
        commitMs = elapsedMs();
    }

    void failed(Throwable error) {
        failure = error;
    }

    void logCompletion(ServerWebExchange exchange, String traceId, SignalType signal, long finishedNanos) {
        if (forwardStartMs < 0) return;
        boolean responseCommitted = exchange.getResponse().isCommitted();
        var responseStatus = exchange.getResponse().getStatusCode();
        // 上游状态可在网关提交响应前写入，客户端提前断开时不能将其视为已返回的状态。
        int status = responseCommitted && responseStatus != null ? responseStatus.value() : 0;
        if (!responseCommitted && signal == SignalType.ON_ERROR && failure instanceof ResponseStatusException rejected) {
            status = rejected.getStatusCode().value();
        }
        long totalMs = TimeUnit.NANOSECONDS.toMillis(finishedNanos - beganNanos);
        ResponseTelemetry telemetry = exchange.getAttribute(ResponseTelemetry.EXCHANGE_ATTRIBUTE);
        boolean providerError = telemetry != null && telemetry.errorCode() != null;
        if (totalMs < SLOW_REQUEST_MS && status < 400 && failure == null && !providerError
                && signal == SignalType.ON_COMPLETE) return;

        // 非标准状态码可能绕过响应装饰器的 setStatusCode，最终仍可从 Netty 上游响应取得状态。
        HttpClientResponse upstream = exchange.getAttribute(CLIENT_RESPONSE_ATTR);
        int receivedStatus = upstream == null ? upstreamStatus : upstream.status().code();
        var timeout = responseTimeout();
        log.info("[ModelForward] traceId={}, modelId={}, routeId={}, responseTimeoutSource={}, responseTimeoutMs={}, "
                        + "forwardStartMs={}, upstreamHeadersMs={}, firstBodyMs={}, commitMs={}, totalMs={}, "
                        + "upstreamStatus={}, status={}, signal={}, responseCommitted={}, providerError={}, errorType={}",
                traceId, exchange.getAttribute("mg.modelId"), route == null ? null : route.getId(),
                timeout.source(), timeout.millis(), forwardStartMs, upstreamHeadersMs, firstBodyMs, commitMs, totalMs,
                receivedStatus, status, signal, responseCommitted, providerError,
                failure == null ? null : failure.getClass().getSimpleName());
    }

    private Timeout responseTimeout() {
        if (route != null && route.getMetadata().containsKey(RESPONSE_TIMEOUT_ATTR)) {
            Object value = route.getMetadata().get(RESPONSE_TIMEOUT_ATTR);
            try {
                // 与 NettyRoutingFilter 的优先级一致：路由值以毫秒为单位，负值显式关闭，非法数字回退全局。
                long millis = value == null ? -1
                        : value instanceof Number number ? number.longValue() : Long.parseLong(value.toString());
                return millis < 0 ? new Timeout("route-disabled", null) : new Timeout("route", millis);
            } catch (NumberFormatException ignored) {
                return new Timeout("global-invalid-route-value", globalTimeoutMs());
            }
        }
        return new Timeout("global", globalTimeoutMs());
    }

    private Long globalTimeoutMs() {
        return globalTimeout == null ? null : globalTimeout.toMillis();
    }

    private long elapsedMs() {
        return TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - beganNanos);
    }

    private record Timeout(String source, Long millis) {}
}
