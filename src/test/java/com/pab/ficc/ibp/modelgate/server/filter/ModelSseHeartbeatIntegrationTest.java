package com.pab.ficc.ibp.modelgate.server.filter;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.pab.ficc.ibp.modelgate.server.adapter.AnthropicAdapter;
import com.pab.ficc.ibp.modelgate.server.adapter.OpenAIAdapter;
import com.pab.ficc.ibp.modelgate.server.adapter.ProviderAdapterRegistry;
import com.pab.ficc.ibp.modelgate.server.adapter.ProviderRequestPipeline;
import com.pab.ficc.ibp.modelgate.server.adapter.RequestParamMerger;
import com.pab.ficc.ibp.modelgate.server.domain.entity.ModelCredentialEntity;
import com.pab.ficc.ibp.modelgate.server.domain.entity.ModelInstanceEntity;
import com.pab.ficc.ibp.modelgate.server.service.ModelAuthService;
import com.pab.ficc.ibp.modelgate.server.service.ModelService;
import com.pab.ficc.ibp.modelgate.server.service.ServiceRegistryService;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.cloud.gateway.config.HttpClientProperties;
import org.springframework.cloud.gateway.filter.NettyRoutingFilter;
import org.springframework.cloud.gateway.filter.NettyWriteResponseFilter;
import org.springframework.cloud.gateway.filter.RouteToRequestUrlFilter;
import org.springframework.cloud.gateway.filter.headers.HttpHeadersFilter;
import org.springframework.cloud.gateway.filter.headers.RemoveHopByHopHeadersFilter;
import org.springframework.cloud.gateway.handler.FilteringWebHandler;
import org.springframework.cloud.gateway.route.Route;
import org.springframework.cloud.gateway.support.ServerWebExchangeUtils;
import org.springframework.http.MediaType;
import org.springframework.http.server.reactive.ContextPathCompositeHandler;
import org.springframework.http.server.reactive.ReactorHttpHandlerAdapter;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.web.server.adapter.HttpWebHandlerAdapter;
import reactor.core.publisher.Mono;
import reactor.core.publisher.Sinks;
import reactor.netty.DisposableServer;
import reactor.netty.http.client.HttpClient;
import reactor.netty.http.server.HttpServer;

import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;
import static org.springframework.cloud.gateway.support.RouteMetadataUtils.RESPONSE_TIMEOUT_ATTR;

class ModelSseHeartbeatIntegrationTest {
    private static final String HEARTBEAT = ": keep-alive\n\n";
    private static final String ERROR = "{\"error\":{\"message\":\"upstream limited\"}}";
    private static final String ANTHROPIC = """
            event: message_start
            data: {"type":"message_start","message":{"id":"m","usage":{"input_tokens":3}}}

            event: message_delta
            data: {"type":"message_delta","delta":{"stop_reason":"end_turn"},"usage":{"output_tokens":2}}

            event: message_stop
            data: {"type":"message_stop"}

            """;
    private static final Duration TIMEOUT = Duration.ofSeconds(10);

    @ParameterizedTest
    @ValueSource(strings = {"PASSTHROUGH", "OPENAI_COMPATIBLE"})
    void flushesHeartbeatBeforeModelFirstEventAndCapturesOnlyModelBytes(String responseMode) {
        var releaseModelResponse = Sinks.<String>one();
        var captured = Sinks.<ResponseCapture>one();
        DisposableServer upstream = HttpServer.create().host("127.0.0.1").port(0)
                .handle((request, response) -> request.receive().aggregate().asString().then(
                        response.header("Content-Type", "text/event-stream").sendHeaders()
                                .sendString(releaseModelResponse.asMono()).then()))
                .bindNow(TIMEOUT);
        DisposableServer gateway = bindGateway(upstream, "anthropic", responseMode, true, captured);
        try {
            String body = client(gateway, true).response((response, incoming) -> {
                assertEquals(200, response.status().code());
                assertEquals("no", response.responseHeaders().get("X-Accel-Buffering"));
                var result = new StringBuilder();
                return incoming.asString().doOnNext(chunk -> {
                    result.append(chunk);
                    // 模型只在客户端实际读到完整心跳后才开始输出，验证的是网络 flush，而非合并后的正文。
                    if (result.indexOf(HEARTBEAT) >= 0) {
                        releaseModelResponse.tryEmitValue(ANTHROPIC);
                    }
                }).then(Mono.fromSupplier(result::toString));
            }).single().block(TIMEOUT);

            assertNotNull(body);
            assertTrue(body.startsWith(HEARTBEAT));
            ResponseCapture capture = captured.asMono().block(TIMEOUT);
            assertNotNull(capture);
            String recorded = new String(capture.toByteArray(), StandardCharsets.UTF_8);
            assertFalse(recorded.contains(HEARTBEAT));
            assertEquals(recorded, body.replace(HEARTBEAT, ""));
            if ("PASSTHROUGH".equals(responseMode)) {
                assertEquals(ANTHROPIC, recorded);
            } else {
                assertTrue(recorded.contains("\"total_tokens\":5"));
                assertTrue(recorded.endsWith("data: [DONE]\n\n"));
            }
        } finally {
            gateway.disposeNow();
            upstream.disposeNow();
        }
    }

    @ParameterizedTest
    @CsvSource({"429, text/event-stream, true", "200, application/json, true", "200, text/event-stream, false"})
    void preservesStatusAndBodyForErrorsNonStreamingAndDisabledModels(int status, String contentType, boolean enabled) {
        String upstreamBody = status == 429 ? ERROR : contentType.equals("text/event-stream")
                ? "data: [DONE]\n\n" : "{\"choices\":[]}";
        DisposableServer upstream = HttpServer.create().host("127.0.0.1").port(0)
                .handle((request, response) -> request.receive().aggregate().asString()
                        .then(Mono.delay(Duration.ofMillis(status == 429 ? 1200 : 0)))
                        .then(response.status(status).header("Content-Type", contentType).sendHeaders()
                                .sendString(Mono.delay(Duration.ofMillis(1200)).thenReturn(upstreamBody)).then()))
                .bindNow(TIMEOUT);
        DisposableServer gateway = bindGateway(upstream, "openai", "PASSTHROUGH", enabled, Sinks.one());
        try {
            String body = client(gateway, contentType.equals("text/event-stream")).responseSingle((response, incoming) -> {
                assertEquals(status, response.status().code());
                assertFalse(response.responseHeaders().contains("X-Accel-Buffering"));
                return incoming.asString();
            }).block(TIMEOUT);
            assertEquals(upstreamBody, body);
        } finally {
            gateway.disposeNow();
            upstream.disposeNow();
        }
    }

    @ParameterizedTest
    @ValueSource(ints = {200, 429, 500})
    void nonStreamingResponsesUseRouteTimeoutAndPreserveStatus(int status) {
        String upstreamBody = status == 200 ? "{\"choices\":[]}" : ERROR;
        DisposableServer upstream = HttpServer.create().host("127.0.0.1").port(0)
                .handle((request, response) -> request.receive().aggregate().asString()
                        .then(Mono.delay(Duration.ofMillis(800)))
                        .then(Mono.defer(() -> response.status(status).header("Content-Type", "application/json")
                                .sendString(Mono.just(upstreamBody)).then())))
                .bindNow(TIMEOUT);
        // 上游在全局时限之后、路由时限之前发送响应头，验证模型路由重建保留超时覆盖。
        DisposableServer gateway = bindGateway(upstream, "openai", "PASSTHROUGH", true, Sinks.one(),
                Duration.ofMillis(250), Map.of(RESPONSE_TIMEOUT_ATTR, 4_000));
        try {
            String body = client(gateway, false).responseSingle((response, incoming) -> {
                assertEquals(status, response.status().code());
                assertFalse(response.responseHeaders().contains("X-Accel-Buffering"));
                return incoming.asString();
            }).block(TIMEOUT);
            assertEquals(upstreamBody, body);
        } finally {
            gateway.disposeNow();
            upstream.disposeNow();
        }
    }

    private HttpClient.ResponseReceiver<?> client(DisposableServer gateway, boolean stream) {
        return HttpClient.create().port(gateway.port()).headers(headers -> headers.set("Content-Type", "application/json"))
                .post().uri("/modelgate/v1/chat/completions")
                .send((request, outbound) -> outbound.sendString(Mono.just("""
                        {"model":"alias","stream":%s,"max_tokens":64,"messages":[{"role":"user","content":"hello"}]}
                        """.formatted(stream))));
    }

    private DisposableServer bindGateway(DisposableServer upstream, String apiSpec, String responseMode,
                                         boolean enabled, Sinks.One<ResponseCapture> captured) {
        return bindGateway(upstream, apiSpec, responseMode, enabled, captured, TIMEOUT, Map.of());
    }

    private DisposableServer bindGateway(DisposableServer upstream, String apiSpec, String responseMode,
                                         boolean enabled, Sinks.One<ResponseCapture> captured,
                                         Duration globalResponseTimeout, Map<String, Object> routeMetadata) {
        var mapper = new ObjectMapper();
        var registry = new ProviderAdapterRegistry(List.of(new OpenAIAdapter(), new AnthropicAdapter(mapper)), mapper);
        var pipeline = new ProviderRequestPipeline(registry, new RequestParamMerger(mapper), mapper);
        var model = new ModelInstanceEntity();
        model.setModelId("alias");
        model.setApiSpec(apiSpec);
        model.setModelType("chat");
        model.setUpstreamUrl("http://127.0.0.1:" + upstream.port());
        model.setResponseMode(responseMode);
        model.setSseHeartbeatEnabled(enabled);
        model.setSseHeartbeatIntervalSeconds(1);
        var credential = new ModelCredentialEntity();
        credential.setAuthType("none");
        var models = mock(ModelService.class);
        when(models.getModelCached("alias")).thenReturn(Optional.of(model));
        when(models.getCredentialDecrypted("alias")).thenReturn(credential);
        var modelAuth = mock(ModelAuthService.class);
        when(modelAuth.isPayloadLogEnabled("app", "alias")).thenReturn(true);
        var capture = new PayloadCaptureFilter(modelAuth, mock(ServiceRegistryService.class));
        ReflectionTestUtils.setField(capture, "payloadLogEnabled", true);
        @SuppressWarnings("unchecked")
        ObjectProvider<List<HttpHeadersFilter>> headers = mock(ObjectProvider.class);
        when(headers.getIfAvailable()).thenReturn(List.of(new RemoveHopByHopHeadersFilter()));
        var props = new HttpClientProperties();
        props.setResponseTimeout(globalResponseTimeout);
        var route = Route.async().id("model-route").uri(model.getUpstreamUrl())
                .predicate(exchange -> true).metadata(routeMetadata).build();
        var gateway = new FilteringWebHandler(List.of(capture, new ModelRouteFilter(models, mapper, pipeline),
                new NettyWriteResponseFilter(List.of(MediaType.TEXT_EVENT_STREAM)),
                new RouteToRequestUrlFilter(), new NettyRoutingFilter(HttpClient.create(), headers, props)));
        var web = new HttpWebHandlerAdapter(exchange -> {
            exchange.getAttributes().put(ServerWebExchangeUtils.GATEWAY_ROUTE_ATTR, route);
            exchange.getAttributes().put(CredentialAuthFilter.ATTR_APP_ID, "app");
            return gateway.handle(exchange).doOnSuccess(ignored ->
                    captured.tryEmitValue(exchange.getAttribute(PayloadCaptureFilter.ATTR_RESPONSE_BYTES)));
        });
        return HttpServer.create().host("127.0.0.1").port(0)
                .handle(new ReactorHttpHandlerAdapter(new ContextPathCompositeHandler(Map.of("/modelgate", web))))
                .bindNow(TIMEOUT);
    }
}
