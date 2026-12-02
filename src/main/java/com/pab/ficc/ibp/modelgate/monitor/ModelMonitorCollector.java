package com.pab.ficc.ibp.modelgate.monitor;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.pab.ficc.ibp.modelgate.server.domain.entity.ModelMetricSampleEntity;
import com.pab.ficc.ibp.modelgate.server.mapper.ModelMonitorConfigMapper;
import com.pab.ficc.ibp.modelgate.server.mapper.ModelMonitorConfigMapper.CollectorState;
import com.pab.ficc.ibp.modelgate.server.mapper.ModelMonitorMapper;
import com.pab.ficc.ibp.modelgate.server.service.monitor.ModelMonitorConfigurationService;
import com.pab.ficc.ibp.modelgate.server.service.monitor.ModelMonitorConfigurationService.Snapshot;
import com.pab.ficc.ibp.modelgate.server.service.monitor.ModelMetricParser;
import com.pab.ficc.ibp.modelgate.server.service.monitor.ModelMonitorSettings;
import io.netty.channel.ChannelOption;
import lombok.extern.slf4j.Slf4j;
import org.springframework.http.client.reactive.ReactorClientHttpConnector;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.web.reactive.function.client.WebClient;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;
import reactor.netty.http.client.HttpClient;

import java.net.URI;
import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeoutException;

/** 采集失败也写状态样本，使管理页可以区分端点异常和采集器停止。 */
@Slf4j
public class ModelMonitorCollector {
    private static final Duration FETCH_TIMEOUT = Duration.ofSeconds(3);
    private static final int MAX_METRIC_BODY_BYTES = 512 * 1024;

    private final ModelMetricParser parser = new ModelMetricParser();
    private final ModelMonitorConfigurationService configuration;
    private final ModelMonitorMapper mapper;
    private final ModelMonitorConfigMapper configMapper;
    private final ObjectMapper json;
    private final WebClient client;
    private long rounds;
    private long nextCollection;
    private long nextCleanup;
    private long nextHeartbeat;
    private long acknowledgedRevision = -1;
    private long intervalChangedAt;
    private List<String> activeIds = List.of();

    ModelMonitorCollector(ModelMonitorConfigurationService configuration, ModelMonitorMapper mapper,
                          ModelMonitorConfigMapper configMapper, ObjectMapper json) {
        this.configuration = configuration;
        this.mapper = mapper;
        this.configMapper = configMapper;
        this.json = json;
        HttpClient http = HttpClient.create()
                .option(ChannelOption.CONNECT_TIMEOUT_MILLIS, 1000)
                .responseTimeout(FETCH_TIMEOUT)
                .followRedirect(false);
        client = WebClient.builder().clientConnector(new ReactorClientHttpConnector(http))
                .codecs(codecs -> codecs.defaultCodecs().maxInMemorySize(MAX_METRIC_BODY_BYTES)).build();
        log.info("[ModelMonitor] 独立采集进程已启动，等待监控配置");
    }

    /** 固定节拍检查何时到期，实际采集间隔由每轮取得的配置决定。单线程保证轮次不重叠。 */
    @Scheduled(initialDelay = 1000, fixedDelay = 1000, scheduler = "modelMonitorCollectorScheduler")
    public void tick() {
        var snapshot = configuration.current();
        if (snapshot == null) return;
        long now = System.currentTimeMillis();
        if (now >= nextCleanup) {
            nextCleanup = now + 60_000;
            clean(snapshot.settings().retentionDays(), now);
        }
        var settings = snapshot.settings();
        var deployments = settings.enabled()
                ? settings.deployments().stream().filter(deployment -> deployment.activeAt(now)).toList()
                : List.<ModelMonitorSettings.Deployment>of();
        var ids = deployments.stream().map(ModelMonitorSettings.Deployment::id).toList();
        long changedAt = snapshot.configuration().intervalChangedAtMs();
        if (!activeIds.equals(ids) || intervalChangedAt != changedAt) {
            activeIds = ids;
            intervalChangedAt = changedAt;
            nextCollection = now;
        }
        if (deployments.isEmpty() || now < nextCollection) return;
        collect(snapshot, deployments, now);
        nextCollection = System.currentTimeMillis() + settings.intervalSeconds() * 1000L;
    }

    /** 应用回执与采样线程分开。端点响应慢时也能确认新配置已加载。 */
    @Scheduled(initialDelay = 1000, fixedDelay = 1000, scheduler = "modelMonitorRefreshScheduler")
    public void heartbeat() {
        var snapshot = configuration.current();
        if (snapshot == null) return;
        long now = System.currentTimeMillis();
        if (now < nextHeartbeat && snapshot.revision() == acknowledgedRevision) return;
        if (report(new CollectorState(snapshot.revision(), now, null, null, null, null))) {
            acknowledgedRevision = snapshot.revision();
            nextHeartbeat = now + 10_000;
        }
    }

    void collect(Snapshot snapshot, List<ModelMonitorSettings.Deployment> deployments, long now) {
        try {
            var settings = snapshot.settings();
            long intervalMs = settings.intervalSeconds() * 1000L;
            // 周期或部署在时间桶中途切换时，用真实边界区分新旧样本。
            long slot = Math.max(Math.floorDiv(now, intervalMs) * intervalMs, snapshot.configuration().intervalChangedAtMs());
            Map<Address, List<Target>> addresses = targets(deployments, slot, settings.intervalSeconds());
            if (addresses.isEmpty()) return;
            List<ModelMetricSampleEntity> samples = Flux.fromIterable(addresses.entrySet())
                    .flatMap(entry -> read(entry.getKey(), entry.getValue()), settings.concurrency())
                    .flatMapIterable(rows -> rows).collectList().block();
            if (samples == null || samples.isEmpty()) return;
            mapper.saveSamples(samples);
            int failed = Math.toIntExact(samples.stream().filter(row -> !"OK".equals(row.getStatus())).count());
            report(new CollectorState(snapshot.revision(), System.currentTimeMillis(), snapshot.revision(), now,
                    samples.size() - failed, failed));
            boolean heartbeat = rounds++ % 20 == 0;
            if (failed > 0) {
                log.warn("[ModelMonitor] 采样结束，周期={}，已写入={}，失败或无可识别指标={}", slot, samples.size(), failed);
            } else if (heartbeat) {
                log.info("[ModelMonitor] 采样完成，周期={}，已写入={}", slot, samples.size());
            }
        } catch (Exception error) {
            log.warn("[ModelMonitor] 保存采样失败，下轮继续，异常类型={}", error.getClass().getSimpleName());
        }
    }

    /** 等下一次清理继续回收，单次删除限定批量以减少共享数据库的竞争。 */
    private void clean(int retentionDays, long now) {
        try {
            mapper.deleteExpired(now - Duration.ofDays(retentionDays).toMillis());
        } catch (Exception error) {
            log.warn("[ModelMonitor] 清理样本失败，异常类型={}", error.getClass().getSimpleName());
        }
    }

    private boolean report(CollectorState status) {
        try {
            configMapper.report(status);
            return true;
        } catch (RuntimeException error) {
            log.debug("[ModelMonitor] 采集回执写入失败，下轮继续，异常类型={}", error.getClass().getSimpleName());
            return false;
        }
    }

    private static Map<Address, List<Target>> targets(List<ModelMonitorSettings.Deployment> deployments,
                                                     long slot, int intervalSeconds) {
        Map<Address, List<Target>> result = new LinkedHashMap<>();
        for (var deployment : deployments) {
            for (var endpoint : deployment.endpoints()) {
                // 一个地址按不同标签监控多个统计范围时，仍只发送一次 HTTP 读取。
                var address = new Address(endpoint.url(), endpoint.bearerToken());
                result.computeIfAbsent(address, key -> new ArrayList<>())
                        .add(new Target(deployment, endpoint, Math.max(deployment.fromMs(), slot), intervalSeconds));
            }
        }
        return result;
    }

    private Mono<List<ModelMetricSampleEntity>> read(Address address, List<Target> targets) {
        return client.get().uri(address.url()).headers(headers -> {
                    if (address.token() != null && !address.token().isBlank()) headers.setBearerAuth(address.token());
                }).retrieve().bodyToMono(String.class).timeout(FETCH_TIMEOUT)
                .map(body -> targets.stream().map(target -> parse(target, body)).toList())
                .defaultIfEmpty(failures(targets, "NO_METRICS"))
                .onErrorResume(error -> Mono.just(failures(targets,
                        error instanceof TimeoutException ? "TIMEOUT" : "ERROR")));
    }

    private ModelMetricSampleEntity parse(Target target, String body) {
        var reading = parser.parse(body, target.deployment().metrics(), target.endpoint().labels());
        var row = sample(target, reading.usable() ? "OK" : "NO_METRICS");
        row.setWaiting(reading.waiting());
        row.setRunning(reading.running());
        row.setFirstTokenP95Ms(reading.firstTokenP95Ms());
        if (!reading.buckets().isEmpty()) {
            try {
                row.setFirstTokenBuckets(json.writeValueAsString(reading.buckets()));
            } catch (JsonProcessingException error) {
                throw new IllegalStateException("无法编码首 Token 直方图", error);
            }
        }
        return row;
    }

    private static List<ModelMetricSampleEntity> failures(List<Target> targets, String status) {
        return targets.stream().map(target -> sample(target, status)).toList();
    }

    private static ModelMetricSampleEntity sample(Target target, String status) {
        var row = new ModelMetricSampleEntity();
        row.setDeploymentId(target.deployment().id());
        row.setEndpointId(target.endpoint().id());
        row.setSampledAt(target.sampledAt());
        row.setIntervalSeconds(target.intervalSeconds());
        row.setStatus(status);
        return row;
    }

    private record Address(URI url, String token) {}
    private record Target(ModelMonitorSettings.Deployment deployment, ModelMonitorSettings.Endpoint endpoint,
                          long sampledAt, int intervalSeconds) {}
}
