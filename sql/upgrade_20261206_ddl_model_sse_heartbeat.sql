-- ModelGate 库增量。已有模型默认关闭 SSE 心跳，新后端上线前执行一次。
ALTER TABLE mg_model
    ADD COLUMN sse_heartbeat_enabled TINYINT(1) NOT NULL DEFAULT 0 COMMENT '模型业务 SSE 心跳开关：0 关闭，1 开启' AFTER response_mode,
    ADD COLUMN sse_heartbeat_interval_seconds INT NOT NULL DEFAULT 30 COMMENT '下行空闲心跳间隔（秒，1～90）' AFTER sse_heartbeat_enabled;
