package com.pab.ficc.ibp.modelgate.server.filter;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.slf4j.LoggerFactory;
import org.springframework.cloud.gateway.route.Route;
import org.springframework.http.HttpStatus;
import org.springframework.mock.http.server.reactive.MockServerHttpRequest;
import org.springframework.mock.web.server.MockServerWebExchange;
import org.springframework.web.server.ResponseStatusException;
import io.netty.handler.codec.http.HttpResponseStatus;
import reactor.core.publisher.SignalType;
import reactor.netty.http.client.HttpClientResponse;

import java.time.Duration;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;
import static org.springframework.cloud.gateway.support.ServerWebExchangeUtils.CLIENT_RESPONSE_ATTR;

class ModelForwardTimingTest {
    private final Logger logger = (Logger) LoggerFactory.getLogger(ModelForwardTiming.class);
    private final ListAppender<ILoggingEvent> capture = new ListAppender<>();
    private Level previousLevel;

    @BeforeEach
    void captureLogs() {
        previousLevel = logger.getLevel();
        logger.setLevel(Level.INFO);
        capture.start();
        logger.addAppender(capture);
    }

    @AfterEach
    void releaseLogs() {
        logger.detachAppender(capture);
        capture.stop();
        logger.setLevel(previousLevel);
    }

    @Test
    void logsActualRouteBudgetAndUnreachedStagesOnTimeout() {
        var exchange = exchange();
        var timing = new ModelForwardTiming(Duration.ofSeconds(60));
        timing.forwarding(Route.async().id("model-route").uri("http://fixture.invalid")
                .predicate(ignored -> true).metadata("response-timeout", "1200000").build());
        timing.failed(new ResponseStatusException(HttpStatus.GATEWAY_TIMEOUT, "fixture-sensitive-reason"));
        timing.logCompletion(exchange, "trace-timeout-fixture", SignalType.ON_ERROR, System.nanoTime());

        assertEquals(1, capture.list.size());
        var event = capture.list.get(0);
        assertEquals(Level.INFO, event.getLevel());
        String line = event.getFormattedMessage();
        assertTrue(line.contains("traceId=trace-timeout-fixture, modelId=model-fixture, routeId=model-route"));
        assertTrue(line.contains("responseTimeoutSource=route, responseTimeoutMs=1200000"));
        assertTrue(line.contains("upstreamHeadersMs=-1, firstBodyMs=-1, commitMs=-1"));
        assertTrue(line.contains("status=504, signal=onError, responseCommitted=false"));
        assertFalse(line.contains("fixture-sensitive"));
    }

    @Test
    void quickSuccessfulRequestsStayQuietAndCancelledRequestsLogGlobalBudget() {
        var exchange = exchange();
        var timing = new ModelForwardTiming(Duration.ofSeconds(1800));
        timing.forwarding(Route.async().id("model-route").uri("http://fixture.invalid")
                .predicate(ignored -> true).build());
        exchange.getResponse().setStatusCode(HttpStatus.OK);
        timing.logCompletion(exchange, "trace-success", SignalType.ON_COMPLETE, System.nanoTime());
        assertTrue(capture.list.isEmpty());

        // 上游已返回响应头，网关尚未提交下游响应，此时取消不能记为下游 200。
        var upstream = mock(HttpClientResponse.class);
        when(upstream.status()).thenReturn(HttpResponseStatus.OK);
        exchange.getAttributes().put(CLIENT_RESPONSE_ATTR, upstream);
        timing.observeUpstreamHeaders(exchange);
        timing.logCompletion(exchange, "trace-cancel", SignalType.CANCEL, System.nanoTime());
        assertEquals(1, capture.list.size());
        String line = capture.list.get(0).getFormattedMessage();
        assertTrue(line.contains("responseTimeoutSource=global, responseTimeoutMs=1800000"));
        assertFalse(line.contains("upstreamHeadersMs=-1"));
        assertTrue(line.contains("firstBodyMs=-1"));
        assertTrue(line.contains("upstreamStatus=200, status=0, signal=cancel, responseCommitted=false"));
    }

    private static MockServerWebExchange exchange() {
        var exchange = MockServerWebExchange.from(MockServerHttpRequest
                .post("/modelgate/v1/chat/completions?token=fixture-sensitive-query")
                .header("Authorization", "Bearer fixture-sensitive-auth"));
        exchange.getAttributes().put("mg.modelId", "model-fixture");
        return exchange;
    }
}
