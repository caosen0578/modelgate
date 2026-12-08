-- ModelGate 网关库。上线新网关及算力推送前执行一次。
ALTER TABLE mg_audit_log
    ADD COLUMN model_call_started_ms BIGINT DEFAULT NULL COMMENT '进入上游转发的模型请求的开始时间（Unix 毫秒）',
    ADD COLUMN model_call_success TINYINT(1) DEFAULT NULL COMMENT '模型调用结果：1成功、0失败，历史和本地拒绝为空';
