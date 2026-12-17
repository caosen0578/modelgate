package com.pab.ficc.ibp.modelgate.server.registry;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.pab.ficc.ibp.modelgate.server.common.ApplicationPaths;
import com.pab.ficc.ibp.modelgate.server.common.ServiceState;
import com.pab.ficc.ibp.modelgate.server.config.UserDirectoryFeignConfig;
import com.pab.ficc.ibp.modelgate.server.controller.ConsulStatusController;
import com.pab.ficc.idp.cb.user.api.feign.TeamUsageDirectoryFeignApi;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import feign.FeignException;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.boot.web.reactive.context.ReactiveWebServerApplicationContext;
import org.springframework.boot.web.server.WebServer;
import org.springframework.context.annotation.AnnotationConfigApplicationContext;
import org.springframework.core.env.MapPropertySource;
import org.springframework.http.HttpStatus;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static java.nio.charset.StandardCharsets.UTF_8;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class ConsulRegistryTest {
    private static final String ACL = "mock-acl";
    private static final String APP_ID = "test-app";
    private static final String IDENTITY = "verified-identity";
    private static final String HEALTH = "/v1/health/service/bank-user";
    private static final String REGISTER = "/v1/agent/service/register";
    private final ObjectMapper mapper = new ObjectMapper();
    private HttpServer http;

    @BeforeEach
    void startAgent() throws IOException {
        http = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
    }

    @AfterEach
    void stopAgent() {
        http.stop(0);
    }

    @Test
    void registersAfterReadyRetriesAndDeregistersUsingActualPort(@TempDir Path directory) throws Exception {
        var config = new ServiceRegistryProperties();
        config.setPort(port());
        config.setAclToken(ACL);
        config.setServiceName("bank-modelgate");
        var serverProperties = directory.resolve("server.properties");
        Files.writeString(serverProperties, "appid=test-app\nip=10.0.0.7\nenv=test\nidc=sz\nsubenv=uat\nzone=z1\n");
        config.setServerProperties(serverProperties.toString());
        var received = new LinkedBlockingQueue<Call>();
        var attempt = new AtomicInteger();
        http.createContext(REGISTER, exchange -> {
            int status = attempt.incrementAndGet() == 1 ? 503 : 200;
            var call = call(exchange);
            respond(exchange, status, "");
            received.add(call);
        });
        String deregister = "/v1/agent/service/deregister/bank-modelgate-10x0x0x7-28765";
        http.createContext(deregister, exchange -> {
            var call = call(exchange);
            respond(exchange, 200, "");
            received.add(call);
        });
        http.start();
        var state = new ServiceState();
        var status = new ConsulStatusController(state);
        var registration = new ModelGateServiceRegistration(new ConsulAgent(config, mapper, "fallback-app"),
                config, state, new ApplicationPaths("/modelgate"));
        var web = mock(ReactiveWebServerApplicationContext.class);
        var netty = mock(WebServer.class);
        when(web.getWebServer()).thenReturn(netty);
        when(netty.getPort()).thenReturn(28765);

        try {
            assertThat(status.status().getStatusCode()).isEqualTo(HttpStatus.SERVICE_UNAVAILABLE);
            state.onReady();
            assertThat(status.status().getStatusCode()).isEqualTo(HttpStatus.OK);
            registration.ready(new ApplicationReadyEvent(new SpringApplication(), new String[0], web, Duration.ZERO));

            var first = received.poll(10, TimeUnit.SECONDS);
            var retried = received.poll(10, TimeUnit.SECONDS);
            assertThat(first).isNotNull();
            assertThat(retried).isNotNull();
            assertThat(retried.method()).isEqualTo("PUT");
            assertThat(retried.uri()).isEqualTo(REGISTER + "?replace-existing-checks=true");
            assertThat(retried.token()).isEqualTo(ACL);
            assertThat(retried.appId()).isEqualTo(APP_ID);
            var body = mapper.readTree(retried.body());
            assertThat(body.path("ID").asText()).isEqualTo("bank-modelgate-10x0x0x7-28765");
            assertThat(body.path("Name").asText()).isEqualTo("bank-modelgate");
            assertThat(body.path("Port").asInt()).isEqualTo(28765);
            var tags = new ArrayList<String>();
            body.path("Tags").forEach(tag -> tags.add(tag.asText()));
            assertThat(tags).contains("appId=test-app", "pab.instance.env=test", "pab.instance.idc=sz",
                    "pab.instance.subenv=uat", "pab.instance.zone=z1", "com.pab.halo.version=4.0.0", "cluster=default",
                    "management.base-path=/modelgate/actuator", "management.port=28765",
                    "servlet.server=nettyReactiveWebServerFactory", "service.type=server");
            var check = body.path("Check");
            assertThat(check.path("HTTP").asText())
                    .isEqualTo("http://10.0.0.7:28765/modelgate/actuator/halo/status?service=bank-modelgate");
            assertThat(check.path("Interval").asText()).isEqualTo("10s");
            assertThat(check.path("Timeout").asText()).isEqualTo("5s");
            assertThat(check.path("DeregisterCriticalServiceAfter").asText()).isEqualTo("30m");
        } finally {
            registration.close();
        }

        assertThat(status.status().getStatusCode()).isEqualTo(HttpStatus.SERVICE_UNAVAILABLE);
        var removed = received.poll(5, TimeUnit.SECONDS);
        assertThat(removed).isNotNull();
        assertThat(removed.method()).isEqualTo("PUT");
        assertThat(removed.uri()).isEqualTo(deregister);
        assertThat(removed.token()).isEqualTo(ACL);
        assertThat(removed.appId()).isEqualTo(APP_ID);
    }

    @Test
    void feignUsesPassingInstanceAndKeepsUserContract() throws Exception {
        var received = new LinkedBlockingQueue<Call>();
        http.createContext(HEALTH, exchange -> {
            received.add(call(exchange));
            respond(exchange, 200, """
                    [
                      {"Service":{"Address":"127.0.0.1","Port":%d},"Node":{"Address":"other-node.invalid"}},
                      {"Service":{"Address":"","Port":%d},"Node":{"Address":"127.0.0.1"}},
                      {"Service":{"Address":"127.0.0.1","Port":0}}
                    ]
                    """.formatted(port(), port()));
        });
        String path = "/api/user/internal/modelgate/team-usage";
        String directoryResponse = """
                {"actorUm":"TEST","mode":"SELF","grants":["c90024500"],"people":[{"um":"TEST","name":"测试用户"}]}
                """;
        http.createContext(path + "/directory", exchange -> {
            received.add(call(exchange));
            respond(exchange, 200, directoryResponse);
        });
        http.createContext(path + "/gateway-directory", exchange -> {
            received.add(call(exchange));
            respond(exchange, 200, directoryResponse);
        });
        http.createContext(path + "/personal-names", exchange -> {
            var request = call(exchange);
            received.add(request);
            if (request.uri().endsWith("keyword=reject")) {
                respond(exchange, 403, "{}");
            } else {
                respond(exchange, 200, """
                        {"TEST":"测试用户"}
                        """);
            }
        });
        http.start();

        try (var spring = clientContext(Map.of("enabled", "true", "port", Integer.toString(port()),
                "acl-token", ACL, "app-id", APP_ID, "user-service-name", "bank-user"))) {
            var client = spring.getBean(TeamUsageDirectoryFeignApi.class);
            assertThat(client.directory(IDENTITY).actorUm()).isEqualTo("TEST");
            var scope = client.gatewayDirectory(IDENTITY, "c90024500");
            assertThat(scope.actorUm()).isEqualTo("TEST");
            assertThat(scope.people().get(0).name()).isEqualTo("测试用户");
            assertThat(client.personalNames(IDENTITY, List.of("TEST"), null)).containsEntry("TEST", "测试用户");
            assertThatThrownBy(() -> client.personalNames(IDENTITY, List.of(), "reject"))
                    .isInstanceOf(FeignException.Forbidden.class);
            assertThat(client.reportNames(IDENTITY, List.of("TEST"), "c90023000")).containsEntry("TEST", "测试用户");
        }

        var sent = new ArrayList<Call>();
        received.drainTo(sent);
        assertThat(sent).extracting(Call::uri).containsExactly(HEALTH + "?passing=true", path + "/directory",
                path + "/gateway-directory?menu=c90024500", path + "/personal-names", path + "/personal-names?keyword=reject",
                path + "/personal-names?reportMenu=c90023000");
        assertThat(sent.get(0).token()).isEqualTo(ACL);
        assertThat(sent.get(0).appId()).isEqualTo(APP_ID);
        assertThat(sent.subList(1, sent.size())).allSatisfy(request -> {
            assertThat(request.identity()).isEqualTo(IDENTITY);
            assertThat(request.token()).isNull();
            assertThat(request.appId()).isNull();
        });
        assertThat(sent.get(3).body()).isEqualTo("[\"TEST\"]");
    }

    @Test
    void noHealthyInstancesNeverUsesTheLocalFallback() throws IOException {
        var discoveries = new AtomicInteger();
        http.createContext(HEALTH, exchange -> {
            discoveries.incrementAndGet();
            respond(exchange, 200, "[]");
        });
        http.start();
        try (var spring = clientContext(Map.of("enabled", "true", "port", Integer.toString(port()),
                "acl-token", ACL, "app-id", APP_ID, "user-service-name", "bank-user"))) {
            var client = spring.getBean(TeamUsageDirectoryFeignApi.class);
            for (int i = 0; i < 2; i++) {
                assertThatThrownBy(() -> client.gatewayDirectory(IDENTITY, "c90024500"))
                        .isInstanceOf(ConsulRegistryException.class).hasMessageContaining("没有健康");
            }
        }
        assertThat(discoveries.get()).isOne();
    }

    @Test
    void disabledRegistryUsesConfiguredDirectUrlAndPath() throws Exception {
        var received = new LinkedBlockingQueue<Call>();
        var path = "/user-root/custom/team-usage";
        http.createContext(path + "/personal-names", exchange -> {
            received.add(call(exchange));
            respond(exchange, 200, """
                    {"TEST":"测试用户"}
                    """);
        });
        http.start();
        try (var spring = clientContext(Map.of("user-directory-url", "http://127.0.0.1:" + port() + "/user-root/",
                "user-directory-path", "/custom/team-usage/"))) {
            assertThat(spring.getBeansOfType(ConsulAgent.class)).isEmpty();
            assertThat(spring.getBean(TeamUsageDirectoryFeignApi.class).personalNames(IDENTITY, List.of("TEST"), null))
                    .containsEntry("TEST", "测试用户");
        }
        assertThat(received).extracting(Call::uri).containsExactly(path + "/personal-names");
    }

    private AnnotationConfigApplicationContext clientContext(Map<String, String> settings) {
        var context = new AnnotationConfigApplicationContext();
        var properties = new HashMap<String, Object>();
        settings.forEach((key, value) -> properties.put("modelgate.service-registry." + key, value));
        context.getEnvironment().getPropertySources().addFirst(new MapPropertySource("test-registry", properties));
        context.registerBean(ObjectMapper.class, () -> mapper);
        context.register(UserDirectoryFeignConfig.class, UserDirectoryEndpoint.class, ConsulAgent.class);
        context.refresh();
        return context;
    }

    private int port() {
        return http.getAddress().getPort();
    }

    private static Call call(HttpExchange exchange) throws IOException {
        var headers = exchange.getRequestHeaders();
        return new Call(exchange.getRequestMethod(), exchange.getRequestURI().toString(),
                headers.getFirst("X-Consul-Token"), headers.getFirst("x-o-appid"),
                headers.getFirst(TeamUsageDirectoryFeignApi.IDENTITY_HEADER),
                new String(exchange.getRequestBody().readAllBytes(), UTF_8));
    }

    private static void respond(HttpExchange exchange, int status, String body) throws IOException {
        try (exchange) {
            exchange.getResponseHeaders().set("Content-Type", "application/json");
            byte[] bytes = body.getBytes(UTF_8);
            exchange.sendResponseHeaders(status, bytes.length == 0 ? -1 : bytes.length);
            if (bytes.length > 0) exchange.getResponseBody().write(bytes);
        }
    }

    private record Call(String method, String uri, String token, String appId, String identity, String body) {}
}
