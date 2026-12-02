package com.pab.ficc.ibp.modelgate.server.service.monitor;

import com.pab.ficc.ibp.modelgate.server.service.monitor.ModelMonitorSettings.Deployment;
import com.pab.ficc.ibp.modelgate.server.service.monitor.ModelMonitorSettings.Endpoint;

import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Objects;
import java.util.function.UnaryOperator;

/**
 * 数据库中的发布文档。保留运维指定的截止时间，运行时按下一版本生效时间截断。
 * 取消待生效部署时，之前的部署便可自动恢复到原来的截止时间。
 */
public record ModelMonitorConfiguration(Global global, List<Deployment> deployments, int legacyIntervalSeconds,
                                        long intervalChangedAtMs) {
    public ModelMonitorConfiguration {
        Objects.requireNonNull(global, "全局设置不能为空");
        deployments = List.copyOf(deployments);
    }

    public static ModelMonitorConfiguration fromSettings(ModelMonitorSettings settings) {
        return new ModelMonitorConfiguration(new Global(settings.enabled(), settings.intervalSeconds(),
                settings.retentionDays(), settings.concurrency(), settings.payloadZone()), settings.deployments(),
                settings.intervalSeconds(), 0);
    }

    /** 相同模型按时间排序，历史版本与未来版本共用这套区间计算。 */
    public ModelMonitorSettings effectiveSettings() {
        var ordered = deployments.stream().sorted(Comparator.comparing(Deployment::modelId)
                .thenComparingLong(Deployment::fromMs)).toList();
        var resolved = new ArrayList<Deployment>(ordered.size());
        for (int i = 0; i < ordered.size(); i++) {
            var deployment = ordered.get(i);
            var next = i + 1 < ordered.size() ? ordered.get(i + 1) : null;
            if (next != null && deployment.modelId().equals(next.modelId())) {
                if (deployment.fromMs() == next.fromMs()) {
                    throw new IllegalArgumentException("同一模型同一时点已有部署版本，请调整生效时间");
                }
                if (next.fromMs() < deployment.untilMs()) deployment = deployment.endingAt(next.effectiveFrom());
            }
            resolved.add(deployment);
        }
        return new ModelMonitorSettings(global.enabled(), global.intervalSeconds(), global.retentionDays(),
                global.concurrency(), global.payloadZone(), resolved);
    }

    public ModelMonitorConfiguration withGlobal(Global updated, Instant now) {
        String zone = updated.payloadZone() == null || updated.payloadZone().isBlank()
                ? global.payloadZone() : updated.payloadZone().strip();
        var normalized = new Global(updated.enabled(), updated.intervalSeconds(), updated.retentionDays(), updated.concurrency(), zone);
        return new ModelMonitorConfiguration(normalized, deployments, legacyIntervalSeconds,
                global.intervalSeconds() == updated.intervalSeconds() ? intervalChangedAtMs : now.toEpochMilli());
    }

    public ModelMonitorConfiguration withDeployments(List<Deployment> updated) {
        return new ModelMonitorConfiguration(global, updated, legacyIntervalSeconds, intervalChangedAtMs);
    }

    /** 序列化前加密、加载时解密。管理接口始终经过独立的脱敏投影。 */
    public ModelMonitorConfiguration mapTokens(UnaryOperator<String> transform) {
        return withDeployments(deployments.stream().map(deployment -> deployment.withEndpoints(deployment.endpoints()
                .stream().map(endpoint -> mapToken(endpoint, transform)).toList())).toList());
    }

    private static Endpoint mapToken(Endpoint endpoint, UnaryOperator<String> transform) {
        String token = endpoint.bearerToken();
        return token == null || token.isBlank() ? endpoint.withToken(null) : endpoint.withToken(transform.apply(token));
    }

    public record Global(boolean enabled, int intervalSeconds, int retentionDays, int concurrency, String payloadZone) {}
}
