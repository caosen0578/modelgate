package com.pab.ficc.ibp.modelgate.server.service.monitor;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.pab.ficc.ibp.modelgate.server.domain.entity.ModelMetricSampleEntity;
import com.pab.ficc.ibp.modelgate.server.domain.vo.ModelMonitorView.EndpointTrend;
import com.pab.ficc.ibp.modelgate.server.domain.vo.ModelMonitorView.Point;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.function.Function;

/** 同一采样周期按统计范围挑选有效来源，计算可比较的部署级指标。 */
public final class ModelMonitorAggregation {
    private static final TypeReference<Map<Double, Long>> BUCKETS = new TypeReference<>() {};
    private final ObjectMapper json;

    public ModelMonitorAggregation(ObjectMapper json) {
        this.json = json;
    }

    public Series aggregate(ModelMonitorSettings.Deployment deployment, List<ModelMetricSampleEntity> rows,
                            long from, long legacyIntervalMs) {
        Map<Long, Map<String, ModelMetricSampleEntity>> frames = new TreeMap<>();
        for (var row : rows) {
            frames.computeIfAbsent(row.getSampledAt(), ignored -> new HashMap<>()).put(row.getEndpointId(), row);
        }
        List<Point> total = new ArrayList<>();
        Map<String, List<Point>> endpointPoints = new LinkedHashMap<>();
        deployment.endpoints().forEach(endpoint -> endpointPoints.put(endpoint.id(), new ArrayList<>()));
        int expected = (int) deployment.endpoints().stream().map(ModelMonitorSettings.Endpoint::coverage).distinct().count();
        Map<String, Histogram> previous = new HashMap<>();
        long previousFrame = Long.MIN_VALUE;
        long previousInterval = legacyIntervalMs;
        for (var frame : frames.entrySet()) {
            long time = frame.getKey();
            long intervalMs = frame.getValue().values().stream().map(ModelMetricSampleEntity::getIntervalSeconds)
                    .filter(java.util.Objects::nonNull).findFirst().map(seconds -> seconds * 1000L).orElse(legacyIntervalMs);
            if (previousFrame >= from && time - previousFrame > Math.max(intervalMs, previousInterval) * 2) {
                long gap = previousFrame + previousInterval;
                total.add(empty(gap, "MISSING"));
                endpointPoints.values().forEach(points -> points.add(empty(gap, "MISSING")));
            }
            Map<String, Observation> coverage = new LinkedHashMap<>();
            int available = 0;
            for (var endpoint : deployment.endpoints()) {
                var row = frame.getValue().get(endpoint.id());
                var observation = observe(row, previous, endpoint.id(), time, intervalMs);
                if (time >= from) endpointPoints.get(endpoint.id()).add(observation.point());
                if ("OK".equals(observation.point().status())) {
                    available++;
                    coverage.putIfAbsent(endpoint.coverage(), observation);
                }
            }
            if (time >= from) {
                total.add(combine(time, coverage.values().stream().toList(), available, expected));
            }
            previousFrame = time;
            previousInterval = intervalMs;
        }
        var endpoints = deployment.endpoints().stream().map(endpoint ->
                new EndpointTrend(endpoint.id(), endpoint.name(), endpoint.coverage(), endpointPoints.get(endpoint.id()))).toList();
        return new Series(expected, total, endpoints);
    }

    private Observation observe(ModelMetricSampleEntity row, Map<String, Histogram> previous,
                                String endpoint, long time, long intervalMs) {
        if (row == null || !"OK".equals(row.getStatus())) {
            previous.remove(endpoint);
            return new Observation(empty(time, row == null ? "MISSING" : row.getStatus()), Map.of());
        }
        Map<Double, Long> counts = buckets(row.getFirstTokenBuckets());
        Histogram prior = previous.put(endpoint, new Histogram(time, intervalMs, counts));
        Map<Double, Long> delta = prior == null || prior.intervalMs() != intervalMs || time - prior.time() > intervalMs * 2
                ? Map.of() : increments(prior.buckets(), counts);
        Double p95 = percentile(delta);
        return new Observation(new Point(time, "OK", asLong(row.getWaiting()), asLong(row.getRunning()),
                p95 == null ? row.getFirstTokenP95Ms() : p95, null, 1, 1, 0, 0), delta);
    }

    private static Point combine(long time, List<Observation> scopes, int available, int expected) {
        if (scopes.isEmpty()) return empty(time, "UNAVAILABLE");
        Double p95 = percentile(merge(scopes));
        if (p95 == null && expected == 1) p95 = scopes.get(0).point().firstTokenP95Ms();
        return new Point(time, scopes.size() < expected ? "PARTIAL" : "OK", sum(scopes, Point::waiting),
                sum(scopes, Point::running), p95, null, available, scopes.size(), 0, 0);
    }

    /** 缺字段返回空值，保留零值以及仅因端点不可用而减少的覆盖范围。 */
    private static Long sum(List<Observation> scopes, Function<Point, Long> value) {
        long total = 0;
        for (var scope : scopes) {
            Long reading = value.apply(scope.point());
            if (reading == null) return null;
            total += reading;
        }
        return total;
    }

    /** 同一端点的计数器回退或桶配置变化时，跳过这段增量。 */
    private static Map<Double, Long> increments(Map<Double, Long> before, Map<Double, Long> after) {
        if (before.isEmpty() || !before.keySet().equals(after.keySet())) return Map.of();
        Map<Double, Long> delta = new TreeMap<>();
        long previous = 0;
        for (var bucket : new TreeMap<>(after).entrySet()) {
            long count = bucket.getValue() - before.get(bucket.getKey());
            if (count < previous) return Map.of();
            delta.put(bucket.getKey(), count);
            previous = count;
        }
        return delta;
    }

    private static Map<Double, Long> merge(List<Observation> scopes) {
        Map<Double, Long> combined = new TreeMap<>(scopes.get(0).delta());
        if (combined.isEmpty()) return Map.of();
        for (int index = 1; index < scopes.size(); index++) {
            var other = scopes.get(index).delta();
            if (!combined.keySet().equals(other.keySet())) return Map.of();
            for (var bucket : other.entrySet()) {
                long existing = combined.get(bucket.getKey());
                if (Long.MAX_VALUE - existing < bucket.getValue()) return Map.of();
                combined.put(bucket.getKey(), existing + bucket.getValue());
            }
        }
        return combined;
    }

    /** 从区间的累计桶增量插值得到 P95。若落在无界桶，则该区间无法估算。 */
    private static Double percentile(Map<Double, Long> delta) {
        long observations = delta.getOrDefault(Double.POSITIVE_INFINITY, 0L);
        if (observations == 0) return null;
        double rank = observations * 0.95;
        double previousBound = 0;
        long previousCount = 0;
        for (var bucket : new TreeMap<>(delta).entrySet()) {
            double bound = bucket.getKey();
            long count = bucket.getValue();
            if (count >= rank) {
                if (!Double.isFinite(bound) || count == previousCount) return null;
                double ms = (previousBound + (bound - previousBound) * (rank - previousCount) / (count - previousCount)) * 1000;
                return Double.isFinite(ms) ? ms : null;
            }
            previousBound = bound;
            previousCount = count;
        }
        return null;
    }

    private Map<Double, Long> buckets(String encoded) {
        if (encoded == null) return Map.of();
        try {
            Map<Double, Long> value = json.readValue(encoded, BUCKETS);
            return value == null ? Map.of() : value;
        } catch (JsonProcessingException ignored) {
            return Map.of();
        }
    }

    private static Long asLong(Integer value) {
        return value == null ? null : value.longValue();
    }

    private static Point empty(long time, String status) {
        return new Point(time, status, null, null, null, null, 0, 0, 0, 0);
    }

    private record Histogram(long time, long intervalMs, Map<Double, Long> buckets) {}
    private record Observation(Point point, Map<Double, Long> delta) {}
    public record Series(int expectedCoverage, List<Point> points, List<EndpointTrend> endpoints) {}
}
