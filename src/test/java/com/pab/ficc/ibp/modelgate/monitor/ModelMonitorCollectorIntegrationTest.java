package com.pab.ficc.ibp.modelgate.monitor;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.pab.ficc.ibp.modelgate.server.controller.PayloadController;
import com.pab.ficc.ibp.modelgate.server.common.BusinessException;
import com.pab.ficc.ibp.modelgate.server.crypto.CryptoService;
import com.pab.ficc.ibp.modelgate.server.domain.entity.ModelMetricSampleEntity;
import com.pab.ficc.ibp.modelgate.server.domain.vo.ModelMonitorAdminView.EndDeployment;
import com.pab.ficc.ibp.modelgate.server.domain.vo.ModelMonitorAdminView.EndpointInput;
import com.pab.ficc.ibp.modelgate.server.domain.vo.ModelMonitorAdminView.ReleaseDeployment;
import com.pab.ficc.ibp.modelgate.server.domain.vo.ModelMonitorAdminView.SaveSettings;
import com.pab.ficc.ibp.modelgate.server.filter.ModelRouteFilter;
import com.pab.ficc.ibp.modelgate.server.mapper.ModelMonitorMapper;
import com.pab.ficc.ibp.modelgate.server.mapper.ModelMonitorConfigMapper;
import com.pab.ficc.ibp.modelgate.server.service.AppScopeResolver;
import com.pab.ficc.ibp.modelgate.server.service.monitor.ModelMonitorAggregation;
import com.pab.ficc.ibp.modelgate.server.service.monitor.ModelMonitorConfiguration;
import com.pab.ficc.ibp.modelgate.server.service.monitor.ModelMonitorConfiguration.Global;
import com.pab.ficc.ibp.modelgate.server.service.monitor.ModelMonitorConfigurationService;
import com.pab.ficc.ibp.modelgate.server.service.monitor.ModelMonitorConfigurationService.Snapshot;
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
import org.springframework.test.annotation.DirtiesContext;

import javax.sql.DataSource;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.BooleanSupplier;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.mock;

@SpringBootTest(classes = ModelMonitorCollectorApplication.class, webEnvironment = SpringBootTest.WebEnvironment.NONE,
        properties = {
                "modelgate.model-monitor.enabled=false",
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
    @Autowired private ModelMonitorConfigMapper configMapper;
    @Autowired private CryptoService crypto;
    @Autowired private ObjectMapper json;
    @Autowired private DataSource dataSource;

    @BeforeEach
    void prepareTables() throws Exception {
        try (var connection = dataSource.getConnection(); var statement = connection.createStatement()) {
            statement.execute("""
                    CREATE TABLE IF NOT EXISTS mg_model_metric_sample (
                        deployment_id VARCHAR(64), endpoint_id VARCHAR(64), sampled_at BIGINT,
                        interval_seconds INT, status VARCHAR(16), waiting INT, running INT, first_token_p95_ms DOUBLE,
                        first_token_buckets TEXT, PRIMARY KEY(deployment_id, sampled_at, endpoint_id)
                    )
                    """);
            statement.execute("""
                    CREATE TABLE IF NOT EXISTS mg_model_monitor_config (
                        id INT PRIMARY KEY, revision BIGINT, settings_json TEXT, updated_at BIGINT, updated_by VARCHAR(64)
                    )
                    """);
            statement.execute("""
                    CREATE TABLE IF NOT EXISTS mg_model_monitor_collector_state (
                        id INT PRIMARY KEY, applied_revision BIGINT, heartbeat_at BIGINT, sample_revision BIGINT,
                        last_sample_at BIGINT, successful INT, failed INT
                    )
                    """);
            statement.execute("CREATE TABLE IF NOT EXISTS mg_model (model_id VARCHAR(64), model_name VARCHAR(64), is_del VARCHAR(2))");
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
            for (String table : List.of("mg_model_metric_sample", "mg_app", "mg_request_payload", "mg_audit_log",
                    "mg_model", "mg_model_monitor_config", "mg_model_monitor_collector_state")) {
                statement.execute("DELETE FROM " + table);
            }
            statement.execute("INSERT INTO mg_model VALUES ('m', '自部署模型', '0')");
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
            var config = new Snapshot(0, null, null, false, ModelMonitorConfiguration.fromSettings(settings), settings);
            new ModelMonitorCollector(null, mapper, configMapper, json).collect(config, settings.deployments(), System.currentTimeMillis());
            assertEquals(1, requested.get());
            List<ModelMetricSampleEntity> samples = mapper.samples("deployment", 0, Long.MAX_VALUE, 10);
            assertEquals(4, samples.size());
            assertTrue(samples.stream().allMatch(row -> row.getIntervalSeconds() == 30));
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
        var configuration = new ModelMonitorConfigurationService(configMapper, crypto, json, environment);
        configuration.refresh();
        var query = new ModelMonitorQueryService(mapper, mock(AppScopeResolver.class), json, configuration);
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

    @Test
    @DirtiesContext(methodMode = DirtiesContext.MethodMode.AFTER_METHOD)
    void hotReloadsPublishedAddressAndIntervalInAnIndependentCollector() throws Exception {
        var receivedA = new AtomicInteger();
        var receivedB = new AtomicInteger();
        var server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/old/metrics", exchange -> {
            if ("Bearer fixture-only".equals(exchange.getRequestHeaders().getFirst("Authorization"))) {
                receivedA.incrementAndGet();
            }
            reply(exchange, 200, "vllm:num_requests_waiting 5\n");
        });
        server.createContext("/new/metrics", exchange -> {
            receivedB.incrementAndGet();
            reply(exchange, 200, "vllm:num_requests_waiting 9\n");
        });
        server.start();
        try {
            String base = "http://127.0.0.1:" + server.getAddress().getPort();
            var publisher = new ModelMonitorConfigurationService(configMapper, crypto, json, new MockEnvironment());
            assertEquals(0, publisher.overview(false).revision());
            assertEquals(1, publisher.releaseDeployment(release(0, "旧部署", base + "/old/metrics", "fixture-only"), "ops"));
            await(() -> configMapper.collectorState() != null && configMapper.collectorState().appliedRevision() == 1);
            assertEquals(0, receivedA.get(), "关闭状态下独立采集器常驻，收到配置但不请求端点");
            assertFalse(configMapper.published().settingsJson().contains("fixture-only"));
            assertFalse(json.writeValueAsString(publisher.overview(false)).contains("fixture-only"));
            assertTrue(publisher.overview(false).deployments().get(0).endpoints().get(0).hasBearerToken());
            assertThrows(BusinessException.class, () -> publisher.saveSettings(new SaveSettings(0L,
                    new Global(true, 30, 7, 4, "UTC")), "ops"));

            assertEquals(2, publisher.saveSettings(new SaveSettings(1L, new Global(true, 30, 7, 4, "UTC")), "ops"));
            var old = publisher.overview(false).deployments().get(0);
            await(() -> receivedA.get() > 0 && !mapper.samples(old.id(), 0, Long.MAX_VALUE, 1).isEmpty());
            assertEquals(30, mapper.samples(old.id(), 0, Long.MAX_VALUE, 1).get(0).getIntervalSeconds());

            assertEquals(3, publisher.saveSettings(new SaveSettings(2L, new Global(true, 15, 7, 2, "UTC")), "ops"));
            var cutover = Instant.now().plusSeconds(3);
            var draft = release(3, "新部署", base + "/new/metrics", null);
            assertEquals(4, publisher.releaseDeployment(new ReleaseDeployment(3L, draft.modelId(), draft.name(),
                    old.id(), false, cutover, null, null, draft.endpoints()), "ops"));
            var next = publisher.overview(false).deployments().get(0);
            assertEquals(cutover.toEpochMilli(), publisher.overview(false).deployments().get(1).effectiveUntil());
            await(() -> receivedB.get() > 0 && Long.valueOf(4L).equals(configMapper.collectorState().sampleRevision()));
            assertTrue(mapper.samples(old.id(), 0, Long.MAX_VALUE, 50).stream().anyMatch(row -> row.getWaiting() == 5));
            var sample = mapper.samples(next.id(), 0, Long.MAX_VALUE, 1).get(0);
            assertEquals(15, sample.getIntervalSeconds());
            assertEquals(9, sample.getWaiting());
            assertTrue(sample.getSampledAt() >= cutover.toEpochMilli());
            assertEquals(old.id(), publisher.current().settings().deploymentAt("m", cutover.toEpochMilli() - 1).orElseThrow().id());
            assertEquals(next.id(), publisher.current().settings().deploymentAt("m", cutover.toEpochMilli()).orElseThrow().id());
            assertTrue(publisher.overview(true).deployments().isEmpty(), "轮询只读取回执");
            try (var connection = dataSource.getConnection(); var statement = connection.createStatement()) {
                statement.execute("INSERT INTO mg_app VALUES ('app','APP','0')");
            }
            try (var connection = dataSource.getConnection(); var insert = connection.prepareStatement(
                    "INSERT INTO mg_request_payload VALUES (?, 'm', 'app', ?, 'model', ?, 200)")) {
                insert.setLong(1, 11);
                insert.setString(2, "before-cutover");
                insert.setObject(3, LocalDateTime.ofInstant(cutover.minusSeconds(1), ZoneOffset.UTC));
                insert.executeUpdate();
                insert.setLong(1, 12);
                insert.setString(2, "after-cutover");
                insert.setObject(3, LocalDateTime.ofInstant(cutover.plusSeconds(1), ZoneOffset.UTC));
                insert.executeUpdate();
            }
            var query = new ModelMonitorQueryService(mapper, mock(AppScopeResolver.class), json, publisher);
            assertEquals("旧部署", query.lookup(11, null, false).deploymentName());
            assertEquals("新部署", query.lookup(12, null, false).deploymentName());
        } finally {
            server.stop(0);
        }
    }

    @Test
    void cancelsFutureVersionAndKeepsImportedHistoryAndDefaults() {
        String prefix = ModelMonitorSettings.PREFIX;
        String group = prefix + ".deployments[0]";
        var environment = new MockEnvironment().withProperty(prefix + ".interval-seconds", "45")
                .withProperty(group + ".id", "imported")
                .withProperty(group + ".model-id", "m")
                .withProperty(group + ".effective-from", "2026-01-01T00:00:00Z")
                .withProperty(group + ".endpoints[0].id", "a")
                .withProperty(group + ".endpoints[0].url", "http://127.0.0.1/metrics");
        var publisher = new ModelMonitorConfigurationService(configMapper, crypto, json, environment);
        var plan = release(0, "待生效", "http://127.0.0.1/other", null);
        Instant start = Instant.now().plusSeconds(120);
        assertEquals(1, publisher.releaseDeployment(new ReleaseDeployment(0L, plan.modelId(), plan.name(),
                null, false, start, null, null, plan.endpoints()), "ops"));
        var versions = publisher.overview(false).deployments();
        assertEquals(start.toEpochMilli(), versions.get(1).effectiveUntil());
        assertEquals(2, publisher.endDeployment(new EndDeployment(1L, versions.get(0).id()), "ops"));
        var imported = publisher.overview(false).deployments().get(0);
        assertEquals("imported", imported.id());
        assertNull(imported.effectiveUntil());
        assertEquals(45, publisher.current().configuration().legacyIntervalSeconds());
    }

    private static ReleaseDeployment release(long revision, String name, String url, String token) {
        return new ReleaseDeployment(revision, "m", name, null, false, null, null, null,
                List.of(new EndpointInput("a", "监控端点", "a", url, Map.of(), false, token)));
    }

    private static void await(BooleanSupplier condition) throws InterruptedException {
        long deadline = System.nanoTime() + java.time.Duration.ofSeconds(15).toNanos();
        while (!condition.getAsBoolean() && System.nanoTime() < deadline) Thread.sleep(100);
        assertTrue(condition.getAsBoolean(), "采集器在等待窗口内未加载配置或完成采样");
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
