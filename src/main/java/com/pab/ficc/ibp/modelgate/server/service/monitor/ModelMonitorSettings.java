package com.pab.ficc.ibp.modelgate.server.service.monitor;

import org.springframework.boot.context.properties.bind.Binder;
import org.springframework.core.env.Environment;

import java.net.URI;
import java.time.Instant;
import java.time.ZoneId;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;

/** 模型与部署的绑定按时间生效。端点顺序决定同一覆盖范围内的主备优先级。 */
public record ModelMonitorSettings(
        boolean enabled, Integer intervalSeconds, Integer retentionDays, Integer concurrency,
        String payloadZone, List<Deployment> deployments) {
    public static final String PREFIX = "modelgate.model-monitor";
    public static final String COLLECTOR_FLAG = "--" + PREFIX + ".collector=true";

    public ModelMonitorSettings {
        intervalSeconds = bounded(intervalSeconds, 30, 15, 300, "interval-seconds");
        retentionDays = bounded(retentionDays, 7, 1, 90, "retention-days");
        concurrency = bounded(concurrency, 4, 1, 8, "concurrency");
        payloadZone = payloadZone == null || payloadZone.isBlank() ? ZoneId.systemDefault().getId() : payloadZone;
        ZoneId.of(payloadZone);
        deployments = deployments == null ? List.of() : List.copyOf(deployments);
        Set<String> ids = new HashSet<>();
        for (var deployment : deployments) {
            if (!ids.add(deployment.id())) throw new IllegalArgumentException("监控部署 ID 重复");
            for (var other : deployments) {
                if (other != deployment && deployment.modelId().equals(other.modelId())
                        && deployment.fromMs() < other.untilMs() && other.fromMs() < deployment.untilMs()) {
                    throw new IllegalArgumentException("同一模型的监控部署生效区间重叠");
                }
            }
        }
        if (deployments.stream().mapToInt(deployment -> deployment.endpoints().size()).sum() > 160) {
            throw new IllegalArgumentException("监控端点总数超过 160");
        }
    }

    /** 关闭时跳过绑定，让普通网关节点可随时关闭指标查询。 */
    public static ModelMonitorSettings load(Environment environment) {
        if (!environment.getProperty(PREFIX + ".enabled", Boolean.class, false)) {
            return new ModelMonitorSettings(false, null, null, null, null, null);
        }
        return Binder.get(environment).bind(PREFIX, ModelMonitorSettings.class).orElseThrow(
                () -> new IllegalArgumentException("模型监控配置缺失"));
    }

    public Optional<Deployment> deploymentAt(String modelId, long epochMs) {
        return deployments.stream().filter(item -> item.modelId().equals(modelId) && item.activeAt(epochMs)).findFirst();
    }

    public record Deployment(String id, String modelId, String name, Instant effectiveFrom, Instant effectiveUntil,
                             MetricNames metrics, List<Endpoint> endpoints) {
        public Deployment {
            id = key(id, "部署 ID");
            modelId = required(modelId, "模型 ID");
            name = name == null || name.isBlank() ? id : name.strip();
            Objects.requireNonNull(effectiveFrom, "监控部署必须配置 effective-from");
            if (effectiveUntil != null && !effectiveUntil.isAfter(effectiveFrom)) {
                throw new IllegalArgumentException("监控部署结束时间必须晚于开始时间");
            }
            metrics = metrics == null ? new MetricNames(null, null, null) : metrics;
            endpoints = endpoints == null ? List.of() : List.copyOf(endpoints);
            Set<String> ids = new HashSet<>();
            if (endpoints.isEmpty() || endpoints.size() > 16 || endpoints.stream().anyMatch(e -> !ids.add(e.id()))) {
                throw new IllegalArgumentException("每个部署须配置 1 到 16 个端点，且端点 ID 唯一");
            }
        }

        public long fromMs() {
            return effectiveFrom.toEpochMilli();
        }

        public long untilMs() {
            return effectiveUntil == null ? Long.MAX_VALUE : effectiveUntil.toEpochMilli();
        }

        public boolean activeAt(long epochMs) {
            return epochMs >= fromMs() && epochMs < untilMs();
        }
    }

    /** 同一 coverage 的端点统计同一批请求，汇总时每轮只采用一个有效来源。 */
    public record Endpoint(String id, String name, String coverage, URI url, Map<String, String> labels,
                           String bearerToken) {
        public Endpoint {
            id = key(id, "端点 ID");
            name = name == null || name.isBlank() ? id : name.strip();
            coverage = coverage == null || coverage.isBlank() ? id : key(coverage, "统计范围");
            labels = labels == null ? Map.of() : Map.copyOf(labels);
            if (url == null || !("http".equalsIgnoreCase(url.getScheme()) || "https".equalsIgnoreCase(url.getScheme()))
                    || url.getHost() == null || url.getUserInfo() != null || url.getFragment() != null) {
                throw new IllegalArgumentException("监控地址应为有效的 HTTP/HTTPS 地址");
            }
        }
    }

    /** 汇总和直方图都以秒作为首 Token 原始单位，管理接口统一返回毫秒。 */
    public record MetricNames(String waiting, String running, String firstToken) {
        public MetricNames {
            waiting = metric(waiting, "vllm:num_requests_waiting");
            running = metric(running, "vllm:num_requests_running");
            firstToken = metric(firstToken, "vllm:time_to_first_token_seconds");
        }
    }

    private static String metric(String value, String defaultValue) {
        String selected = value == null || value.isBlank() ? defaultValue : value.strip();
        if (!selected.matches("[a-zA-Z_:][a-zA-Z0-9_:]{0,199}")) {
            throw new IllegalArgumentException("指标名称格式不正确");
        }
        return selected;
    }

    private static String key(String value, String label) {
        String key = required(value, label);
        if (!key.matches("[a-zA-Z0-9_-]{1,64}")) throw new IllegalArgumentException(label + "格式不正确");
        return key;
    }

    private static String required(String value, String label) {
        if (value == null || value.isBlank()) throw new IllegalArgumentException(label + "不能为空");
        return value.strip();
    }

    private static int bounded(Integer value, int fallback, int min, int max, String label) {
        if (value == null) return fallback;
        if (value < min || value > max) throw new IllegalArgumentException(label + "超出支持范围");
        return value;
    }
}
