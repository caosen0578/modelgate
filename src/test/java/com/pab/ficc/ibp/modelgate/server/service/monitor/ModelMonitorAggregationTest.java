package com.pab.ficc.ibp.modelgate.server.service.monitor;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.pab.ficc.ibp.modelgate.server.domain.entity.ModelMetricSampleEntity;
import org.junit.jupiter.api.Test;

import java.net.URI;
import java.time.Instant;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

class ModelMonitorAggregationTest {
    private final ModelMonitorAggregation aggregation = new ModelMonitorAggregation(new ObjectMapper());

    @Test
    void parsesOnlyOneSeriesPerMetricAfterLabelSelection() {
        var parser = new ModelMetricParser();
        var result = parser.parse("""
                # TYPE vllm:num_requests_waiting gauge
                vllm:num_requests_waiting{model_name="model-a",replica="a"} 0
                vllm:num_requests_waiting{model_name="model-b",replica="a"} 120
                vllm:num_requests_running{model_name="model-a",replica="a"} 4
                vllm:num_requests_running{model_name="model-a",replica="b"} 8
                vllm:time_to_first_token_seconds{model_name="model-a",quantile="0.95"} 0.125
                vllm:time_to_first_token_seconds_bucket{model_name="model-a",le="0.1"} 7
                vllm:time_to_first_token_seconds_bucket{model_name="model-a",le="+Inf"} 9
                """, new ModelMonitorSettings.MetricNames(null, null, null), Map.of("model_name", "model-a"));
        assertEquals(0, result.waiting());
        assertNull(result.running(), "重叠标签的多个序列应单独筛选");
        assertEquals(125.0, result.firstTokenP95Ms());
        assertEquals(9L, result.buckets().get(Double.POSITIVE_INFINITY));
    }

    @Test
    void mergesHistogramIncrementsAndUsesOnlyOneEndpointPerCoverage() {
        var deployment = deployment();
        var rows = List.of(
                sample("primary", 30_000, 8, "OK", "{\"1.0\":20,\"2.0\":20,\"Infinity\":20}", null),
                sample("backup", 30_000, 25, "OK", null, 1400.0),
                sample("other", 30_000, 3, "OK", "{\"1.0\":20,\"2.0\":20,\"Infinity\":20}", null),
                sample("primary", 60_000, 10, "OK", "{\"1.0\":35,\"2.0\":40,\"Infinity\":40}", null),
                sample("backup", 60_000, 99, "OK", null, 1500.0),
                sample("other", 60_000, 2, "OK", "{\"1.0\":35,\"2.0\":40,\"Infinity\":40}", null),
                sample("primary", 90_000, null, "TIMEOUT", null, null),
                sample("backup", 90_000, 7, "OK", null, 1600.0),
                sample("other", 90_000, null, "ERROR", null, null));
        var result = aggregation.aggregate(deployment, rows, 60_000, 30_000);
        assertEquals(2, result.expectedCoverage());
        assertEquals(List.of(60_000L, 90_000L), result.points().stream().map(point -> point.timeMs()).toList());
        var complete = result.points().get(0);
        assertEquals(12L, complete.waiting());
        assertEquals(3, complete.availableEndpoints());
        assertEquals(1800.0, complete.firstTokenP95Ms(), 0.001);
        var partial = result.points().get(1);
        assertEquals("PARTIAL", partial.status());
        assertEquals(7L, partial.waiting());
        assertEquals(1, partial.coveredScopes());
        assertNull(partial.firstTokenP95Ms());
        assertEquals(1600.0, result.endpoints().get(1).points().get(1).firstTokenP95Ms());
    }

    @Test
    void resetAndIncompatibleBucketsStayUnaggregated() {
        var result = aggregation.aggregate(deployment(), List.of(
                sample("primary", 30_000, 1, "OK", "{\"1.0\":80,\"Infinity\":100}", null),
                sample("other", 30_000, 1, "OK", "{\"2.0\":1,\"Infinity\":1}", null),
                sample("primary", 60_000, 2, "OK", "{\"1.0\":1,\"Infinity\":2}", null),
                sample("other", 60_000, 2, "OK", "{\"2.0\":9,\"Infinity\":10}", null),
                sample("primary", 90_000, 1, "OK", "{\"1.0\":10,\"Infinity\":11}", null),
                sample("other", 90_000, 1, "OK", "{\"2.0\":19,\"Infinity\":20}", null)), 60_000, 30_000);
        assertNull(result.points().get(0).firstTokenP95Ms());
        assertNull(result.points().get(1).firstTokenP95Ms());
        assertNotNull(result.endpoints().get(2).points().get(1).firstTokenP95Ms());
    }

    @Test
    void keepsLegacyCycleAndStartsANewHistogramAtTheCycleChange() {
        var deployment = new ModelMonitorSettings.Deployment("a", "model-a", "A", Instant.EPOCH, null,
                null, List.of(endpoint("primary", "a")));
        var old = sample("primary", 0, 5, "OK", "{\"1.0\":1,\"Infinity\":1}", null);
        var before = sample("primary", 30_000, 6, "OK", "{\"1.0\":21,\"Infinity\":21}", null);
        var switched = sample("primary", 45_000, 4, "OK", "{\"1.0\":41,\"Infinity\":41}", null);
        switched.setIntervalSeconds(15);
        var after = sample("primary", 60_000, 9, "OK", "{\"1.0\":61,\"Infinity\":61}", null);
        after.setIntervalSeconds(15);

        var points = aggregation.aggregate(deployment, List.of(old, before, switched, after), 0, 30_000).points();
        assertEquals(950.0, points.get(1).firstTokenP95Ms(), 0.001);
        assertNull(points.get(2).firstTokenP95Ms());
        assertEquals(4L, points.get(2).waiting());
        assertEquals(950.0, points.get(3).firstTokenP95Ms(), 0.001);
    }

    private static ModelMonitorSettings.Deployment deployment() {
        return new ModelMonitorSettings.Deployment("deployment-a", "model-a", "A",
                Instant.EPOCH, null, null, List.of(endpoint("primary", "a"), endpoint("backup", "a"), endpoint("other", "b")));
    }

    private static ModelMonitorSettings.Endpoint endpoint(String id, String coverage) {
        return new ModelMonitorSettings.Endpoint(id, id, coverage, URI.create("http://127.0.0.1/metrics"), Map.of(), null);
    }

    private static ModelMetricSampleEntity sample(String endpoint, long time, Integer waiting, String status,
                                                  String buckets, Double direct) {
        var sample = new ModelMetricSampleEntity();
        sample.setEndpointId(endpoint);
        sample.setSampledAt(time);
        sample.setWaiting(waiting);
        sample.setStatus(status);
        sample.setFirstTokenBuckets(buckets);
        sample.setFirstTokenP95Ms(direct);
        return sample;
    }
}
