package com.pab.ficc.ibp.modelgate.monitor;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.pab.ficc.ibp.modelgate.server.domain.entity.ModelMetricSampleEntity;
import com.pab.ficc.ibp.modelgate.server.mapper.ModelMonitorMapper;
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
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

/** 采集失败也写状态样本，使管理页可以区分端点异常和采集器停止。 */
@Slf4j
public class ModelMonitorCollector {
    private static final Duration FETCH_TIMEOUT = Duration.ofSeconds(3);
    private static final int MAX_METRIC_BODY_BYTES = 512 * 1024;

    private final ModelMetricParser parser = new ModelMetricParser();
    private final ModelMonitorSettings settings;
    private final ModelMonitorMapper mapper;
    private final ObjectMapper json;
    private final WebClient client;
    private long rounds;

    ModelMonitorCollector(ModelMonitorSettings settings, ModelMonitorMapper mapper, ObjectMapper json) {
        this.settings = settings;
        this.mapper = mapper;
        this.json = json;
        HttpClient http = HttpClient.create()
                .option(ChannelOption.CONNECT_TIMEOUT_MILLIS, 1000)
                .responseTimeout(FETCH_TIMEOUT)
                .followRedirect(false);
        client = WebClient.builder().clientConnector(new ReactorClientHttpConnector(http))
                .codecs(codecs -> codecs.defaultCodecs().maxInMemorySize(MAX_METRIC_BODY_BYTES)).build();
        log.info("[ModelMonitor] 独立采集进程已启动，配置部署={}，周期={}秒，保留={}天",
                settings.deployments().size(), settings.intervalSeconds(), settings.retentionDays());
    }

    @Scheduled(initialDelay = 2, fixedDelayString = "${modelgate.model-monitor.interval-seconds:30}", timeUnit = TimeUnit.SECONDS)
    public void collect() {
        try {
            long now = System.currentTimeMillis();
            long intervalMs = settings.intervalSeconds() * 1000L;
            long slot = Math.floorDiv(now, intervalMs) * intervalMs;
            Map<Address, List<Target>> addresses = targets(slot);
            if (addresses.isEmpty()) return;
            List<ModelMetricSampleEntity> samples = Flux.fromIterable(addresses.entrySet())
                    .flatMap(entry -> read(entry.getKey(), entry.getValue(), slot), settings.concurrency())
                    .flatMapIterable(rows -> rows).collectList().block();
            if (samples == null || samples.isEmpty()) return;
            mapper.saveSamples(samples);
            long failed = samples.stream().filter(row -> !"OK".equals(row.getStatus())).count();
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
    @Scheduled(initialDelay = 60, fixedDelay = 60, timeUnit = TimeUnit.SECONDS)
    public void clean() {
        try {
            mapper.deleteExpired(System.currentTimeMillis() - Duration.ofDays(settings.retentionDays()).toMillis());
        } catch (Exception error) {
            log.warn("[ModelMonitor] 清理样本失败，异常类型={}", error.getClass().getSimpleName());
        }
    }

    private Map<Address, List<Target>> targets(long slot) {
        Map<Address, List<Target>> result = new LinkedHashMap<>();
        for (var deployment : settings.deployments()) {
            if (!deployment.activeAt(slot)) continue;
            for (var endpoint : deployment.endpoints()) {
                // 一个地址按不同标签监控多个统计范围时，仍只发送一次 HTTP 读取。
                var address = new Address(endpoint.url(), endpoint.bearerToken());
                result.computeIfAbsent(address, key -> new ArrayList<>()).add(new Target(deployment, endpoint));
            }
        }
        return result;
    }

    private Mono<List<ModelMetricSampleEntity>> read(Address address, List<Target> targets, long slot) {
        return client.get().uri(address.url()).headers(headers -> {
                    if (address.token() != null && !address.token().isBlank()) headers.setBearerAuth(address.token());
                }).retrieve().bodyToMono(String.class).timeout(FETCH_TIMEOUT)
                .map(body -> targets.stream().map(target -> parse(target, slot, body)).toList())
                .defaultIfEmpty(failures(targets, slot, "NO_METRICS"))
                .onErrorResume(error -> Mono.just(failures(targets, slot,
                        error instanceof TimeoutException ? "TIMEOUT" : "ERROR")));
    }

    private ModelMetricSampleEntity parse(Target target, long slot, String body) {
        var reading = parser.parse(body, target.deployment().metrics(), target.endpoint().labels());
        var row = sample(target, slot, reading.usable() ? "OK" : "NO_METRICS");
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

    private static List<ModelMetricSampleEntity> failures(List<Target> targets, long slot, String status) {
        return targets.stream().map(target -> sample(target, slot, status)).toList();
    }

    private static ModelMetricSampleEntity sample(Target target, long slot, String status) {
        var row = new ModelMetricSampleEntity();
        row.setDeploymentId(target.deployment().id());
        row.setEndpointId(target.endpoint().id());
        row.setSampledAt(slot);
        row.setStatus(status);
        return row;
    }

    private record Address(URI url, String token) {}
    private record Target(ModelMonitorSettings.Deployment deployment, ModelMonitorSettings.Endpoint endpoint) {}
}
