package com.pab.ficc.ibp.modelgate.server.mapper;

import com.pab.ficc.ibp.modelgate.server.domain.entity.ModelMetricSampleEntity;
import org.apache.ibatis.annotations.Delete;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Options;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;

import java.time.LocalDateTime;
import java.util.List;

/** 监控页的只读报文定位和后台采样存储。SQL 均限定查询范围，只投影小字段。 */
@Mapper
public interface ModelMonitorMapper {
    String PAYLOAD_LOCATOR = """
            SELECT id, model_id, app_id, traffic_type, create_time, upstream_status,
                   (SELECT CASE WHEN COUNT(*) = 1 THEN MAX(a.latency_ms) END
                      FROM mg_audit_log a
                     WHERE a.trace_id = mg_request_payload.trace_id
                       AND a.app_id = mg_request_payload.app_id
                       AND a.model_id = mg_request_payload.model_id) AS latency_ms
              FROM mg_request_payload WHERE id = #{id} AND
            """;

    /** 应用报文定位和原详情接口共享接入范围。 */
    @Options(timeout = 4)
    @Select(PAYLOAD_LOCATOR + RequestPayloadMapper.APPLICATION_PAYLOAD_SCOPE + " LIMIT 1")
    PayloadContext applicationPayload(@Param("id") long id);

    /** 个人查询用已解析的接入应用 ID 锁定报文归属。 */
    @Options(timeout = 4)
    @Select(PAYLOAD_LOCATOR + RequestPayloadMapper.PERSONAL_PAYLOAD_SCOPE + " AND app_id = #{appId} LIMIT 1")
    PayloadContext personalPayload(@Param("id") long id, @Param("appId") String appId);

    @Options(timeout = 4)
    @Select("""
            SELECT deployment_id, endpoint_id, sampled_at, interval_seconds, status, waiting, running,
                   first_token_p95_ms, first_token_buckets
              FROM mg_model_metric_sample
             WHERE deployment_id = #{deploymentId} AND sampled_at >= #{start} AND sampled_at <= #{end}
             ORDER BY sampled_at DESC, endpoint_id LIMIT #{limit}
            """)
    List<ModelMetricSampleEntity> samples(@Param("deploymentId") String deploymentId, @Param("start") long start,
                                          @Param("end") long end, @Param("limit") int limit);

    /** 公有模型只读同模型同接入应用的近期审计，小范围内计算网关端耗时分位数。 */
    @Options(timeout = 4)
    @Select("""
            SELECT create_time, latency_ms, http_status
              FROM mg_audit_log
             WHERE app_id = #{appId} AND model_id = #{modelId} AND traffic_type = 'model'
               AND create_time >= #{start} AND create_time <= #{end} AND latency_ms >= 0
             ORDER BY create_time DESC, id DESC LIMIT #{limit}
            """)
    List<GatewayObservation> auditObservations(@Param("appId") String appId, @Param("modelId") String modelId,
                                                @Param("start") LocalDateTime start,
                                                @Param("end") LocalDateTime end, @Param("limit") int limit);

    int saveSamples(@Param("rows") List<ModelMetricSampleEntity> rows);

    @Options(timeout = 4)
    @Delete("DELETE FROM mg_model_metric_sample WHERE sampled_at < #{cutoff} LIMIT 1000")
    int deleteExpired(@Param("cutoff") long cutoff);

    record PayloadContext(Long id, String modelId, String appId, String trafficType, LocalDateTime createTime,
                          Integer upstreamStatus, Integer latencyMs) {}

    record GatewayObservation(LocalDateTime createTime, Integer latencyMs, Integer httpStatus) {}
}
