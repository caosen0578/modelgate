-- ModelGate 网关库。已部署模型评测的存量环境执行一次。
ALTER TABLE mg_eval_result
    ADD COLUMN model_score_json TEXT COMMENT '评分模型、分数、理由、时间及评分调用 Token',
    ADD COLUMN model_score_owner VARCHAR(32) DEFAULT NULL COMMENT '在途模型评分的租约标识',
    ADD COLUMN model_score_lease_until DATETIME DEFAULT NULL COMMENT '模型评分的租约失效时间';
