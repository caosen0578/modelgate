package com.pab.ficc.ibp.modelgate.server.service;

import com.pab.ficc.ibp.modelgate.server.common.ApplicationPaths;
import com.pab.ficc.ibp.modelgate.server.common.BusinessException;
import com.pab.ficc.ibp.modelgate.server.domain.entity.ModelInstanceEntity;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import reactor.core.publisher.Mono;
import reactor.netty.DisposableServer;
import reactor.netty.http.server.HttpServer;

import java.net.InetSocketAddress;
import java.time.Duration;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class GatewayConnectionTestServiceTest {
    private final GatewayConfigService config = mock(GatewayConfigService.class);
    private final ModelService models = mock(ModelService.class);
    private final ModelInstanceEntity model = new ModelInstanceEntity();
    private final AtomicReference<String> receivedPath = new AtomicReference<>();
    private final AtomicReference<String> receivedAuth = new AtomicReference<>();
    private final AtomicReference<String> receivedBody = new AtomicReference<>();
    private final AtomicInteger redirectedRequests = new AtomicInteger();
    private final GatewayConnectionTestService service = new GatewayConnectionTestService(config, models, new ApplicationPaths("/modelgate"));
    private DisposableServer server;

    @BeforeEach
    void startGateway() {
        model.setModelType("chat");
        when(models.getModelCached("demo")).thenReturn(Optional.of(model));
        server = HttpServer.create().host("127.0.0.1").port(0).handle((request, response) -> {
            receivedPath.set(request.uri());
            receivedAuth.set(request.requestHeaders().get("Authorization"));
            return request.receive().aggregate().asString().flatMap(body -> {
                receivedBody.set(body);
                if (request.uri().startsWith("/redirect/")) {
                    return response.status(307).header("Location", "/other").sendString(Mono.just("redirect")).then();
                }
                if (request.uri().equals("/other")) {
                    redirectedRequests.incrementAndGet();
                    return response.sendString(Mono.just("unexpected")).then();
                }
                if (request.uri().endsWith("/embeddings")) {
                    return response.status(403).header("X-Trace-Id", "rejected").sendString(Mono.just("access denied")).then();
                }
                return response.header("Content-Type", "text/event-stream").header("X-Trace-Id", "test-trace")
                        .sendString(Mono.just("data: hello\n\ndata: [DONE]\n\n")).then();
            });
        }).bindNow();
    }

    @AfterEach
    void stopGateway() {
        server.disposeNow();
    }

    @Test
    void testsConfiguredBusinessPathAndPreservesSseTail() {
        when(config.findModelPublicBaseUrl()).thenReturn(Optional.of(base("/public")));
        var result = service.test("demo", true, "Bearer example-key", null, false).block(Duration.ofSeconds(10));
        assertThat(receivedPath.get()).isEqualTo("/public/v1/chat/completions");
        assertThat(receivedAuth.get()).isEqualTo("Bearer example-key");
        assertThat(receivedBody.get()).contains("\"model\":\"demo\"", "\"stream\":true");
        assertThat(result.status()).isEqualTo(200);
        assertThat(result.url()).isEqualTo(base("/public/v1/chat/completions"));
        assertThat(result.traceId()).isEqualTo("test-trace");
        assertThat(result.body()).isEqualTo("data: hello\n\ndata: [DONE]\n\n");
    }

    @Test
    void fallsBackToBoundPortAndReturnsBusinessRejectionAsIs() {
        when(config.findModelPublicBaseUrl()).thenReturn(Optional.empty());
        model.setModelType("embedding");
        var result = service.test("demo", false, "Bearer example-key",
                new InetSocketAddress("127.0.0.1", server.port()), true).block(Duration.ofSeconds(10));
        assertThat(receivedPath.get()).isEqualTo("/modelgate/v1/embeddings");
        assertThat(receivedBody.get()).contains("\"input\"");
        assertThat(result.status()).isEqualTo(403);
        assertThat(result.traceId()).isEqualTo("rejected");
        assertThat(result.body()).isEqualTo("access denied");
    }

    @Test
    void returnsRedirectWithoutForwardingTheCredential() {
        when(config.findModelPublicBaseUrl()).thenReturn(Optional.of(base("/redirect")));
        var result = service.test("demo", false, "AKSK example:123:" + "0".repeat(64), null, false).block(Duration.ofSeconds(10));
        assertThat(result.status()).isEqualTo(307);
        assertThat(result.message()).contains("重定向");
        assertThat(redirectedRequests.get()).isZero();
    }

    @Test
    void rejectsInvalidPersonalAuthorizationBeforeMakingNetworkRequest() {
        assertThatThrownBy(() -> service.test("demo", false, "AKSK example:123:" + "0".repeat(64), null, true)
                .block(Duration.ofSeconds(10))).isInstanceOf(BusinessException.class);
        assertThat(receivedPath.get()).isNull();
    }

    private String base(String path) {
        return "http://127.0.0.1:" + server.port() + path;
    }
}
