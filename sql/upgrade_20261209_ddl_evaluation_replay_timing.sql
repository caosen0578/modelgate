-- ModelGate 网关库。评测按原始请求间隔调度；升级后存量任务沿用原调度方式。
ALTER TABLE mg_eval_task
    ADD COLUMN replay_timing TINYINT(1) NOT NULL DEFAULT 0 COMMENT '是否按原始请求间隔执行：1 是，0 否',
    ADD COLUMN replay_last_offset_ms BIGINT DEFAULT NULL COMMENT '本轮最近领取样本的原始相对时间，毫秒，未领取为空',
    ADD COLUMN replay_last_at_ms BIGINT DEFAULT NULL COMMENT '本轮最近领取样本的实际 Unix 毫秒，未领取为空';

ALTER TABLE mg_eval_result
    ADD COLUMN replay_offset_ms BIGINT DEFAULT NULL COMMENT '源请求距评测集首条请求的毫秒数，普通评测为空';
