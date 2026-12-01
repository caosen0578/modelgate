package com.pab.ficc.ibp.modelgate.server.domain.vo;

import java.util.List;

/** 报文诊断只返回小字段与采样序列，端点地址和凭证留在服务端。 */
public record ModelMonitorView(
        String state, RequestInfo request, String deploymentName, long fromMs, long toMs,
        boolean stale, boolean limited, int expectedCoverage, List<Point> points, List<EndpointTrend> endpoints) {

    public static ModelMonitorView empty(String state, RequestInfo request, String deploymentName, long from, long to) {
        return new ModelMonitorView(state, request, deploymentName, from, to, false, false, 0, List.of(), List.of());
    }

    /** startedAtMs 由唯一匹配的审计耗时估算，recordedAtMs 是报文记录时间。 */
    public record RequestInfo(String modelId, long recordedAtMs, Long startedAtMs,
                              Integer latencyMs, Integer upstreamStatus) {}

    public record EndpointTrend(String id, String name, String coverage, List<Point> points) {}

    public record Point(long timeMs, String status, Long waiting, Long running, Double firstTokenP95Ms,
                        Integer gatewayP95Ms, int availableEndpoints, int coveredScopes,
                        int requestCount, int errorCount) {}
}
