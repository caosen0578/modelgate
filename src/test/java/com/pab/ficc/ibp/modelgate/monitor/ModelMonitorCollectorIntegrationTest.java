package com.pab.ficc.ibp.modelgate.monitor;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.pab.ficc.ibp.modelgate.server.controller.PayloadController;
import com.pab.ficc.ibp.modelgate.server.domain.entity.ModelMetricSampleEntity;
import com.pab.ficc.ibp.modelgate.server.filter.ModelRouteFilter;
import com.pab.ficc.ibp.modelgate.server.mapper.ModelMonitorMapper;
import com.pab.ficc.ibp.modelgate.server.service.AppScopeResolver;
import com.pab.ficc.ibp.modelgate.server.service.monitor.ModelMonitorAggregation;
import com.pab.ficc.ibp.modelgate.server.service.monitor.ModelMonitorQueryService;
import com.pab.ficc.ibp.modelgate.server.service.monitor.ModelMonitorSettings;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.ApplicationContext;
import org.springframework.mock.env.MockEnvironment;

import javax.sql.DataSource;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.mock;

@SpringBootTest(classes = ModelMonitorCollectorApplication.class, webEnvironment = SpringBootTest.WebEnvironment.NONE,
        properties = {
                "modelgate.model-monitor.enabled=true",
                "datasource.local.driver-class-name=org.h2.Driver",
                "datasource.local.url=jdbc:h2:mem:model-monitor;MODE=MySQL;DB_CLOSE_DELAY=-1;DATABASE_TO_LOWER=TRUE",
                "datasource.local.username=sa",
                "datasource.local.password=",
                "datasource.local.pool.init-size=0",
                "datasource.local.pool.min-idle=0"
        })
class ModelMonitorCollectorIntegrationTest {
    @Autowired private ApplicationContext context;
    @Autowired private ModelMonitorMapper mapper;
    @Autowired private DataSource dataSource;

    @BeforeEach
    void prepareTables() throws Exception {
        try (var connection = dataSource.getConnection(); var statement = connection.createStatement()) {
            statement.execute("""
                    CREATE TABLE IF NOT EXISTS mg_model_metric_sample (
                        deployment_id VARCHAR(64), endpoint_id VARCHAR(64), sampled_at BIGINT,
                        status VARCHAR(16), waiting INT, running INT, first_token_p95_ms DOUBLE,
                        first_token_buckets TEXT, PRIMARY KEY(deployment_id, sampled_at, endpoint_id)
                    )
                    """);
            statement.execute("CREATE TABLE IF NOT EXISTS mg_app (app_id VARCHAR(64), subject_type VARCHAR(16), is_del VARCHAR(2))");
            statement.execute("""
                    CREATE TABLE IF NOT EXISTS mg_request_payload (
                        id BIGINT PRIMARY KEY, model_id VARCHAR(64), app_id VARCHAR(64), trace_id VARCHAR(64),
                        traffic_type VARCHAR(16), create_time DATETIME, upstream_status INT
                    )
                    """);
            statement.execute("""
                    CREATE TABLE IF NOT EXISTS mg_audit_log (
                        id BIGINT PRIMARY KEY, model_id VARCHAR(64), app_id VARCHAR(64), trace_id VARCHAR(64),
                        traffic_type VARCHAR(16), create_time DATETIME, latency_ms INT, http_status INT
                    )
                    """);
            for (String table : List.of("mg_model_metric_sample", "mg_app", "mg_request_payload", "mg_audit_log")) {
                statement.execute("DELETE FROM " + table);
            }
        }
    }

    @Test
    void separateContextCollectsFourEndpointsWithoutLoadingGateway() throws Exception {
        assertTrue(context.getBeansOfType(ModelRouteFilter.class).isEmpty());
        assertTrue(context.getBeansOfType(PayloadController.class).isEmpty());
        var requested = new AtomicInteger();
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/metrics", exchange -> {
            requested.incrementAndGet();
            reply(exchange, 200, """
                    vllm:num_requests_waiting{shard="a"} 7
                    vllm:num_requests_waiting{shard="b"} 3
                    vllm:num_requests_running{shard="a"} 11
                    vllm:num_requests_running{shard="b"} 5
                    """);
        });
        server.createContext("/unavailable", exchange -> reply(exchange, 503, ""));
        server.start();
        try {
            String base = "http://127.0.0.1:" + server.getAddress().getPort();
            var overload = URI.create(base + "/unavailable");
            var metrics = URI.create(base + "/metrics");
            var deployment = new ModelMonitorSettings.Deployment("deployment", "model", "集群",
                    Instant.EPOCH, null, null, List.of(
                    endpoint("a", "a", overload, Map.of()),
                    endpoint("a-backup", "a", metrics, Map.of("shard", "a")),
                    endpoint("b", "b", metrics, Map.of("shard", "b")),
                    endpoint("c", "c", overload, Map.of())));
            var settings = new ModelMonitorSettings(true, 30, 7, 4, "UTC", List.of(deployment));
            new ModelMonitorCollector(settings, mapper, new ObjectMapper()).collect();
            assertEquals(1, requested.get());
            List<ModelMetricSampleEntity> samples = mapper.samples("deployment", 0, Long.MAX_VALUE, 10);
            assertEquals(4, samples.size());
            var timeline = new ModelMonitorAggregation(new ObjectMapper()).aggregate(deployment, samples, 0, 30_000);
            var snapshot = timeline.points().get(0);
            assertEquals(10L, snapshot.waiting());
            assertEquals(16L, snapshot.running());
            assertEquals("PARTIAL", snapshot.status());
            assertEquals(2, snapshot.availableEndpoints());
            assertEquals(3, timeline.expectedCoverage());
            ModelMetricSampleEntity failedRetry = samples.stream().filter(row -> row.getEndpointId().equals("a-backup")).findFirst().orElseThrow();
            failedRetry.setStatus("ERROR");
            failedRetry.setWaiting(null);
            mapper.saveSamples(List.of(failedRetry));
            assertTrue(mapper.samples("deployment", 0, Long.MAX_VALUE, 10).stream()
                    .anyMatch(row -> "a-backup".equals(row.getEndpointId()) && "OK".equals(row.getStatus()) && row.getWaiting() == 7));
            assertEquals(4, mapper.deleteExpired(Long.MAX_VALUE));
        } finally {
            server.stop(0);
        }
    }

    @Test
    void matchesOnlyUniqueAuditAndKeepsApplicationAndPersonalScopesSeparate() throws Exception {
        try (var connection = dataSource.getConnection(); var statement = connection.createStatement()) {
            statement.execute("INSERT INTO mg_app VALUES ('app','APP','0'),('person','PERSONAL','0')");
            statement.execute("""
                    INSERT INTO mg_request_payload VALUES
                      (1,'m','app','trace','model','2026-12-01 09:00:00',200),
                      (2,'m','person','trace','model','2026-12-01 09:00:00',200)
                    """);
            statement.execute("""
                    INSERT INTO mg_audit_log VALUES
                      (1,'m','app','trace','model','2026-12-01 09:00:00',1200,200),
                      (2,'another','app','trace','model','2026-12-01 09:00:00',3500,200),
                      (3,'m','person','trace','model','2026-12-01 09:00:00',1500,200),
                      (4,'m','person','trace','model','2026-12-01 09:00:00',2000,200)
                    """);
        }
        assertEquals(1200, mapper.applicationPayload(1).latencyMs());
        assertNull(mapper.applicationPayload(2));
        assertNull(mapper.personalPayload(2, "someone-else"));
        assertNull(mapper.personalPayload(2, "person").latencyMs());
        var environment = new MockEnvironment().withProperty(ModelMonitorSettings.PREFIX + ".enabled", "true")
                .withProperty(ModelMonitorSettings.PREFIX + ".payload-zone", "UTC");
        var query = new ModelMonitorQueryService(mapper, mock(AppScopeResolver.class), new ObjectMapper(), environment);
        var gateway = query.lookup(1, null, false);
        assertEquals("GATEWAY_ONLY", gateway.state());
        assertEquals(1200, gateway.request().latencyMs());
        var observations = gateway.points().stream().filter(point -> point.requestCount() != 0).toList();
        assertEquals(1, observations.size());
        assertEquals(1, observations.get(0).requestCount());
        assertEquals(1200, observations.get(0).gatewayP95Ms());
    }

    @Test
    void bindsTimeZoneLabelsAndDeploymentsFromConfiguration() {
        String prefix = ModelMonitorSettings.PREFIX;
        String group = prefix + ".deployments[0]";
        var environment = new MockEnvironment()
                .withProperty(prefix + ".enabled", "true")
                .withProperty(group + ".id", "prod-a")
                .withProperty(group + ".model-id", "model")
                .withProperty(group + ".effective-from", "2026-12-01T09:00:00+08:00")
                .withProperty(group + ".endpoints[0].id", "endpoint")
                .withProperty(group + ".endpoints[0].url", "http://127.0.0.1/metrics")
                .withProperty(group + ".endpoints[0].labels.[model_name]", "model");
        var settings = ModelMonitorSettings.load(environment);
        var deployment = settings.deploymentAt("model", Instant.parse("2026-12-01T01:00:00Z").toEpochMilli()).orElseThrow();
        assertEquals(Map.of("model_name", "model"), deployment.endpoints().get(0).labels());
    }

    private static ModelMonitorSettings.Endpoint endpoint(String id, String coverage, URI url, Map<String, String> labels) {
        return new ModelMonitorSettings.Endpoint(id, id, coverage, url, labels, null);
    }

    private static void reply(HttpExchange exchange, int status, String text) throws IOException {
        byte[] bytes = text.getBytes(StandardCharsets.UTF_8);
        try (exchange) {
            exchange.getResponseHeaders().set("Content-Type", "text/plain");
            exchange.sendResponseHeaders(status, bytes.length);
            exchange.getResponseBody().write(bytes);
        }
    }
}
