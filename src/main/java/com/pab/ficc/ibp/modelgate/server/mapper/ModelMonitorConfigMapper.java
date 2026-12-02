package com.pab.ficc.ibp.modelgate.server.mapper;

import org.apache.ibatis.annotations.Insert;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Options;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;
import org.apache.ibatis.annotations.Update;

import java.util.List;

/** 两个进程在模型库中共享发布版本及采集器的应用回执。 */
@Mapper
public interface ModelMonitorConfigMapper {
    @Options(timeout = 4)
    @Select("SELECT revision FROM mg_model_monitor_config WHERE id = 1 LIMIT 1")
    Long revision();

    @Options(timeout = 4)
    @Select("SELECT revision, settings_json, updated_at, updated_by FROM mg_model_monitor_config WHERE id = 1 LIMIT 1")
    Published published();

    @Options(timeout = 4)
    @Insert("""
            INSERT INTO mg_model_monitor_config (id, revision, settings_json, updated_at, updated_by)
            VALUES (1, 1, #{settings}, #{now}, #{operator})
            """)
    int insert(@Param("settings") String settings, @Param("now") long now, @Param("operator") String operator);

    @Options(timeout = 4)
    @Update("""
            UPDATE mg_model_monitor_config
               SET settings_json = #{settings}, revision = revision + 1, updated_at = #{now}, updated_by = #{operator}
             WHERE id = 1 AND revision = #{expected}
            """)
    int replace(@Param("expected") long expected, @Param("settings") String settings,
                @Param("now") long now, @Param("operator") String operator);

    @Options(timeout = 4)
    @Select("""
            SELECT model_id, model_name AS name
              FROM mg_model WHERE is_del = '0' ORDER BY model_id
            """)
    List<ModelOption> models();

    @Options(timeout = 4)
    @Select("""
            SELECT model_id, model_name AS name
              FROM mg_model WHERE is_del = '0' AND model_id = #{id} LIMIT 1
            """)
    ModelOption model(@Param("id") String id);

    @Options(timeout = 4)
    @Select("""
            SELECT applied_revision, heartbeat_at, sample_revision, last_sample_at, successful, failed
              FROM mg_model_monitor_collector_state WHERE id = 1 LIMIT 1
            """)
    CollectorState collectorState();

    /** 采集结果和心跳共用一行。相邻轮次的心跳不会覆盖上一轮采样结果。 */
    @Options(timeout = 4)
    @Insert("""
            INSERT INTO mg_model_monitor_collector_state
                (id, applied_revision, heartbeat_at, sample_revision, last_sample_at, successful, failed)
            VALUES (1, #{appliedRevision}, #{heartbeatAt}, #{sampleRevision}, #{lastSampleAt}, #{successful}, #{failed})
            ON DUPLICATE KEY UPDATE
                sample_revision = CASE WHEN VALUES(last_sample_at) >= COALESCE(last_sample_at, 0) THEN VALUES(sample_revision) ELSE sample_revision END,
                successful = CASE WHEN VALUES(last_sample_at) >= COALESCE(last_sample_at, 0) THEN VALUES(successful) ELSE successful END,
                failed = CASE WHEN VALUES(last_sample_at) >= COALESCE(last_sample_at, 0) THEN VALUES(failed) ELSE failed END,
                last_sample_at = CASE WHEN VALUES(last_sample_at) >= COALESCE(last_sample_at, 0) THEN VALUES(last_sample_at) ELSE last_sample_at END,
                heartbeat_at = GREATEST(heartbeat_at, VALUES(heartbeat_at)),
                applied_revision = GREATEST(applied_revision, VALUES(applied_revision))
            """)
    int report(CollectorState state);

    record Published(long revision, String settingsJson, long updatedAt, String updatedBy) {}
    record ModelOption(String modelId, String name) {}
    record CollectorState(long appliedRevision, long heartbeatAt, Long sampleRevision, Long lastSampleAt,
                          Integer successful, Integer failed) {}
}
