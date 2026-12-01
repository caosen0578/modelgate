-- 模型网关库增量。采集进程独立写入，按部署和周期读取。
CREATE TABLE IF NOT EXISTS mg_model_metric_sample (
    deployment_id VARCHAR(64)  NOT NULL COMMENT '配置中的部署标识',
    endpoint_id VARCHAR(64)    NOT NULL COMMENT '部署内监控端点标识',
    sampled_at BIGINT          NOT NULL COMMENT '采样周期起点 Unix 毫秒',
    status VARCHAR(16)         NOT NULL COMMENT 'OK/TIMEOUT/ERROR/NO_METRICS',
    waiting INT                NULL COMMENT '排队请求数',
    running INT                NULL COMMENT '执行中请求数',
    first_token_p95_ms DOUBLE  NULL COMMENT '端点直接提供的首 Token P95，毫秒',
    first_token_buckets TEXT   NULL COMMENT '首 Token 累计直方图桶，边界为秒',
    PRIMARY KEY (deployment_id, sampled_at, endpoint_id),
    KEY idx_model_metric_expiry (sampled_at)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_bin COMMENT='模型部署监控的端点采样';
