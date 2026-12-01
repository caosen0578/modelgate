package com.pab.ficc.ibp.modelgate.server.service.monitor;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.pab.ficc.ibp.modelgate.server.common.BusinessException;
import com.pab.ficc.ibp.modelgate.server.common.ErrorCode;
import com.pab.ficc.ibp.modelgate.server.domain.vo.ModelMonitorView;
import com.pab.ficc.ibp.modelgate.server.domain.vo.ModelMonitorView.Point;
import com.pab.ficc.ibp.modelgate.server.domain.vo.ModelMonitorView.RequestInfo;
import com.pab.ficc.ibp.modelgate.server.mapper.ModelMonitorMapper;
import com.pab.ficc.ibp.modelgate.server.mapper.ModelMonitorMapper.GatewayObservation;
import com.pab.ficc.ibp.modelgate.server.mapper.ModelMonitorMapper.PayloadContext;
import com.pab.ficc.ibp.modelgate.server.service.AppScopeResolver;
import lombok.extern.slf4j.Slf4j;
import org.springframework.core.env.Environment;
import org.springframework.stereotype.Service;

import java.time.Duration;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;

/** 授权后的报文定位、部署关联与有界指标读取都在管理侧执行。 */
@Service
@Slf4j
public class ModelMonitorQueryService {
    private static final long MARGIN_MS = Duration.ofMinutes(5).toMillis();
    private static final long MAX_WINDOW_MS = Duration.ofMinutes(40).toMillis();
    private static final int MAX_SAMPLE_ROWS = 3000;
    private static final int MAX_AUDIT_ROWS = 2000;

    private final ModelMonitorMapper mapper;
    private final AppScopeResolver scopeResolver;
    private final ModelMonitorAggregation aggregation;
    private final ModelMonitorSettings settings;

    public ModelMonitorQueryService(ModelMonitorMapper mapper, AppScopeResolver scopeResolver,
                                    ObjectMapper json, Environment environment) {
        this.mapper = mapper;
        this.scopeResolver = scopeResolver;
        aggregation = new ModelMonitorAggregation(json);
        settings = load(environment);
    }

    public ModelMonitorView lookup(long id, String um, boolean current) {
        if (settings == null) return ModelMonitorView.empty("CONFIG_ERROR", null, null, 0, 0);
        if (!settings.enabled()) return ModelMonitorView.empty("DISABLED", null, null, 0, 0);
        PayloadContext payload = um == null
                ? mapper.applicationPayload(id)
                : mapper.personalPayload(id, scopeResolver.requirePersonalByUm(um).getAppId());
        if (payload == null) throw new BusinessException(ErrorCode.RESOURCE_NOT_FOUND, "报文不存在或已清理");
        if (payload.modelId() == null || !"model".equals(payload.trafficType())) {
            return ModelMonitorView.empty("NOT_MODEL", null, null, 0, 0);
        }

        ZoneId zone = ZoneId.of(settings.payloadZone());
        long recordedAt = payload.createTime().atZone(zone).toInstant().toEpochMilli();
        Integer latency = payload.latencyMs();
        Long began = latency == null || latency < 0 ? null : recordedAt - latency;
        var request = new RequestInfo(payload.modelId(), recordedAt, began, latency, payload.upstreamStatus());
        long now = System.currentTimeMillis();
        long anchor = began == null ? recordedAt : began;
        long end = current ? now : recordedAt + MARGIN_MS;
        long start = current ? now - 2 * MARGIN_MS : Math.max(anchor - MARGIN_MS, end - MAX_WINDOW_MS);
        var deployment = settings.deploymentAt(payload.modelId(), current ? now : anchor);
        if (deployment.isEmpty()) {
            if (settings.deployments().stream().anyMatch(item -> item.modelId().equals(payload.modelId()))) {
                return ModelMonitorView.empty("DEPLOYMENT_UNKNOWN", request, null, start, end);
            }
            return gatewayOnly(payload, request, start, end, zone);
        }

        long intervalMs = settings.intervalSeconds() * 1000L;
        var group = deployment.get();
        var rows = mapper.samples(group.id(), Math.max(group.fromMs(), start - 2 * intervalMs),
                Math.min(end, group.untilMs() - 1), MAX_SAMPLE_ROWS + 1);
        boolean limited = rows.size() > MAX_SAMPLE_ROWS;
        var series = aggregation.aggregate(group, limited ? rows.subList(0, MAX_SAMPLE_ROWS) : rows, start, intervalMs);
        var points = series.points();
        boolean stale = current && !points.isEmpty() && now - points.get(points.size() - 1).timeMs() > intervalMs * 2;
        return new ModelMonitorView(points.isEmpty() ? "NO_SAMPLES" : "READY", request, group.name(),
                start, end, stale, limited, series.expectedCoverage(), points, series.endpoints());
    }

    private ModelMonitorView gatewayOnly(PayloadContext payload, RequestInfo request, long start, long end, ZoneId zone) {
        var audit = mapper.auditObservations(payload.appId(), payload.modelId(), date(start, zone), date(end, zone),
                MAX_AUDIT_ROWS + 1);
        boolean limited = audit.size() > MAX_AUDIT_ROWS;
        Map<Long, List<GatewayObservation>> bySlot = new TreeMap<>();
        long intervalMs = settings.intervalSeconds() * 1000L;
        for (var row : limited ? audit.subList(0, MAX_AUDIT_ROWS) : audit) {
            long epoch = row.createTime().atZone(zone).toInstant().toEpochMilli();
            long slot = Math.floorDiv(epoch, intervalMs) * intervalMs;
            bySlot.computeIfAbsent(slot, ignored -> new ArrayList<>()).add(row);
        }
        var points = new ArrayList<Point>();
        for (long slot = Math.floorDiv(start, intervalMs) * intervalMs; slot <= end; slot += intervalMs) {
            long time = Math.max(slot, start);
            var observations = bySlot.get(slot);
            if (observations == null) {
                points.add(new Point(time, "MISSING", null, null, null, null, 0, 0, 0, 0));
                continue;
            }
            var latencies = observations.stream().map(GatewayObservation::latencyMs).sorted().toList();
            int p95 = latencies.get((int) Math.ceil(latencies.size() * 0.95) - 1);
            int errors = (int) observations.stream().filter(item ->
                    item.httpStatus() != null && (item.httpStatus() == 0 || item.httpStatus() >= 400)).count();
            points.add(new Point(time, "OK", null, null, null, p95, 0, 0, observations.size(), errors));
        }
        return new ModelMonitorView("GATEWAY_ONLY", request, null, start, end, false, limited, 0, points, List.of());
    }

    private static LocalDateTime date(long epoch, ZoneId zone) {
        return LocalDateTime.ofInstant(Instant.ofEpochMilli(epoch), zone);
    }

    /** 监控配置错误只在标签内报告，使网关继续正常启动。 */
    private static ModelMonitorSettings load(Environment environment) {
        try {
            return ModelMonitorSettings.load(environment);
        } catch (RuntimeException error) {
            log.warn("[ModelMonitor] 监控配置无效，已隔离指标查询，异常类型={}", error.getClass().getSimpleName());
            return null;
        }
    }
}
