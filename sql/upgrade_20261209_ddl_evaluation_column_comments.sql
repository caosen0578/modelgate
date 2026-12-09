-- ModelGate 网关库，补充模型评测已有表的字段注释。
-- 已执行 upgrade_20261117_model_evaluation.sql 和 upgrade_20261118_evaluation_samples.sql 的库执行本增量。
-- 保留存量字段类型、默认值、可空性和索引。自建样本的 payload_id 继续允许为空。

ALTER TABLE `mg_eval_dataset`
    MODIFY COLUMN `id` VARCHAR(32) NOT NULL COMMENT '评测集版本 ID',
    MODIFY COLUMN `root_id` VARCHAR(32) NOT NULL COMMENT '所属版本链的根评测集 ID，首版取本行 ID',
    MODIFY COLUMN `name` VARCHAR(128) NOT NULL COMMENT '评测集名称',
    MODIFY COLUMN `version` INT NOT NULL COMMENT '同一评测集的版本序号，从 1 开始',
    MODIFY COLUMN `created_by` VARCHAR(100) DEFAULT NULL COMMENT '创建人 UM 账号',
    MODIFY COLUMN `create_time` DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP COMMENT '版本创建时间';

ALTER TABLE `mg_eval_case`
    MODIFY COLUMN `id` VARCHAR(32) NOT NULL COMMENT '样本 ID',
    MODIFY COLUMN `dataset_id` VARCHAR(32) NOT NULL COMMENT '所属评测集版本 ID，关联 mg_eval_dataset.id',
    MODIFY COLUMN `payload_id` BIGINT NULL COMMENT '源报文 ID，关联 mg_request_payload.id，自建样本为空',
    MODIFY COLUMN `ordinal_no` INT NOT NULL COMMENT '样本在当前评测集版本中的序号，从 1 开始',
    MODIFY COLUMN `snapshot_json` LONGTEXT NOT NULL COMMENT '评测请求与历史响应的快照 JSON',
    MODIFY COLUMN `reference_text` LONGTEXT COMMENT '可编辑的样本参考答案';

ALTER TABLE `mg_eval_task`
    MODIFY COLUMN `id` VARCHAR(32) NOT NULL COMMENT '评测任务 ID',
    MODIFY COLUMN `name` VARCHAR(128) NOT NULL COMMENT '评测任务名称',
    MODIFY COLUMN `dataset_id` VARCHAR(32) NOT NULL COMMENT '本任务固定使用的评测集版本 ID，关联 mg_eval_dataset.id',
    MODIFY COLUMN `target_model_id` VARCHAR(64) NOT NULL COMMENT '被评测的网关模型 ID',
    MODIFY COLUMN `model_snapshot` LONGTEXT NOT NULL COMMENT '任务创建时的目标模型配置快照 JSON',
    MODIFY COLUMN `overrides_json` LONGTEXT NOT NULL COMMENT '本次任务覆盖的模型请求参数 JSON',
    MODIFY COLUMN `concurrency` INT NOT NULL COMMENT '本任务同时执行的最大样本数',
    MODIFY COLUMN `timeout_seconds` INT NOT NULL COMMENT '单个样本执行的超时时间，单位为秒',
    MODIFY COLUMN `status` VARCHAR(24) NOT NULL COMMENT '任务状态：QUEUED 排队，RUNNING 执行中，COMPLETED 全部成功，PARTIAL 存在未成功样本，CANCELLED 已取消',
    MODIFY COLUMN `created_by` VARCHAR(100) DEFAULT NULL COMMENT '创建人 UM 账号',
    MODIFY COLUMN `create_time` DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP COMMENT '任务创建时间',
    MODIFY COLUMN `update_time` DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP COMMENT '任务最近更新时间';

ALTER TABLE `mg_eval_result`
    MODIFY COLUMN `id` VARCHAR(32) NOT NULL COMMENT '样本执行结果 ID',
    MODIFY COLUMN `task_id` VARCHAR(32) NOT NULL COMMENT '所属评测任务 ID，关联 mg_eval_task.id',
    MODIFY COLUMN `case_id` VARCHAR(32) NOT NULL COMMENT '执行的样本 ID，关联 mg_eval_case.id',
    MODIFY COLUMN `attempt` INT NOT NULL COMMENT '同一任务下该样本的执行轮次，从 1 开始，重跑时递增',
    MODIFY COLUMN `status` VARCHAR(24) NOT NULL COMMENT '执行状态：WAITING 待执行，RUNNING 执行中，SUCCESS 成功，FAILED 失败，TIMEOUT 超时，TRUNCATED 超出响应上限，UNCERTAIN 租约过期且执行结果未知，CANCELLED 已取消',
    MODIFY COLUMN `lease_owner` VARCHAR(64) DEFAULT NULL COMMENT '领取该次执行的工作进程标识',
    MODIFY COLUMN `lease_until` DATETIME DEFAULT NULL COMMENT '执行租约到期时间，用于识别失联任务',
    MODIFY COLUMN `started_time` DATETIME DEFAULT NULL COMMENT '本次执行的开始时间',
    MODIFY COLUMN `finished_time` DATETIME DEFAULT NULL COMMENT '本次执行的结束时间',
    MODIFY COLUMN `request_json` LONGTEXT COMMENT '样本执行使用的请求正文 JSON',
    MODIFY COLUMN `response_json` LONGTEXT COMMENT '执行结果快照 JSON，包含原始响应及解析结果',
    MODIFY COLUMN `http_status` INT DEFAULT NULL COMMENT '上游 HTTP 状态码，未收到响应时为空',
    MODIFY COLUMN `latency_ms` BIGINT DEFAULT NULL COMMENT '本次样本执行耗时，单位为毫秒',
    MODIFY COLUMN `input_tokens` INT DEFAULT NULL COMMENT '评测模型调用的输入 Token 数',
    MODIFY COLUMN `output_tokens` INT DEFAULT NULL COMMENT '评测模型调用的输出 Token 数',
    MODIFY COLUMN `token_source` VARCHAR(16) DEFAULT NULL COMMENT 'Token 统计来源：usage 上游用量，estimated 网关估算，none 无用量',
    MODIFY COLUMN `response_complete` TINYINT(1) DEFAULT NULL COMMENT '模型响应是否完整，1 完整，0 不完整，空为尚无判定',
    MODIFY COLUMN `verdict` VARCHAR(16) NOT NULL DEFAULT 'PENDING' COMMENT '人工评审结论：PENDING 待评，PASS 通过，FAIL 不通过',
    MODIFY COLUMN `score` INT DEFAULT NULL COMMENT '人工评分，取值 0 至 100',
    MODIFY COLUMN `note` TEXT COMMENT '人工评语',
    MODIFY COLUMN `update_time` DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP COMMENT '本次执行结果最近更新时间';
