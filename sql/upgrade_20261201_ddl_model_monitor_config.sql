-- ModelGate 库增量，先执行模型监控样本表 DDL。已有历史样本的 interval_seconds 保持为空。
ALTER TABLE mg_model_metric_sample
    ADD COLUMN interval_seconds INT NULL COMMENT '采样时实际使用的周期秒数，历史样本允许为空' AFTER sampled_at;

CREATE TABLE IF NOT EXISTS mg_model_monitor_config (
    id            TINYINT     NOT NULL COMMENT '固定为 1',
    revision      BIGINT      NOT NULL COMMENT '完整监控配置的发布版本',
    settings_json MEDIUMTEXT  NOT NULL COMMENT '全局设置与部署版本，端点鉴权为加密值',
    updated_at    BIGINT      NOT NULL COMMENT '发布时间 Unix 毫秒',
    updated_by    VARCHAR(64) NOT NULL COMMENT '发布人',
    PRIMARY KEY (id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_bin COMMENT='模型监控配置';

CREATE TABLE IF NOT EXISTS mg_model_monitor_collector_state (
    id               TINYINT NOT NULL COMMENT '固定为 1',
    applied_revision BIGINT  NOT NULL COMMENT '采集器已加载的配置版本',
    heartbeat_at     BIGINT  NOT NULL COMMENT '采集器心跳 Unix 毫秒',
    sample_revision  BIGINT  NULL COMMENT '最近采样所用的配置版本',
    last_sample_at   BIGINT  NULL COMMENT '最近一轮已入库的采样开始时间 Unix 毫秒',
    successful       INT     NULL COMMENT '最近一轮成功的端点数',
    failed           INT     NULL COMMENT '最近一轮失败或无指标的端点数',
    PRIMARY KEY (id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_bin COMMENT='独立监控采集器状态';
