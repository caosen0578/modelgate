CREATE TABLE IF NOT EXISTS mg_eval_dataset (
    id VARCHAR(32) NOT NULL COMMENT '评测集版本 ID',
    root_id VARCHAR(32) NOT NULL COMMENT '所属版本链的根评测集 ID，首版取本行 ID',
    name VARCHAR(128) NOT NULL COMMENT '评测集名称',
    version INT NOT NULL COMMENT '同一评测集的版本序号，从 1 开始',
    created_by VARCHAR(100) DEFAULT NULL COMMENT '创建人 UM 账号',
    create_time DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP COMMENT '版本创建时间',
    PRIMARY KEY (id),
    UNIQUE KEY uk_eval_dataset_version (root_id, version)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci COMMENT='固定版本的模型评测集';

CREATE TABLE IF NOT EXISTS mg_eval_case (
    id VARCHAR(32) NOT NULL COMMENT '样本 ID',
    dataset_id VARCHAR(32) NOT NULL COMMENT '所属评测集版本 ID，关联 mg_eval_dataset.id',
    payload_id BIGINT NOT NULL COMMENT '源报文 ID，关联 mg_request_payload.id',
    ordinal_no INT NOT NULL COMMENT '样本在当前评测集版本中的序号，从 1 开始',
    snapshot_json LONGTEXT NOT NULL COMMENT '评测请求与历史响应的快照 JSON',
    reference_text LONGTEXT COMMENT '可编辑的样本参考答案',
    PRIMARY KEY (id),
    UNIQUE KEY uk_eval_case_payload (dataset_id, payload_id),
    KEY idx_eval_case_dataset (dataset_id, ordinal_no)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci COMMENT='评测请求与历史响应快照';

CREATE TABLE IF NOT EXISTS mg_eval_task (
    id VARCHAR(32) NOT NULL COMMENT '评测任务 ID',
    name VARCHAR(128) NOT NULL COMMENT '评测任务名称',
    dataset_id VARCHAR(32) NOT NULL COMMENT '本任务固定使用的评测集版本 ID，关联 mg_eval_dataset.id',
    target_model_id VARCHAR(64) NOT NULL COMMENT '被评测的网关模型 ID',
    model_snapshot LONGTEXT NOT NULL COMMENT '任务创建时的目标模型配置快照 JSON',
    overrides_json LONGTEXT NOT NULL COMMENT '本次任务覆盖的模型请求参数 JSON',
    concurrency INT NOT NULL COMMENT '本任务同时执行的最大样本数',
    timeout_seconds INT NOT NULL COMMENT '单个样本执行的超时时间，单位为秒',
    status VARCHAR(24) NOT NULL COMMENT '任务状态：QUEUED 排队，RUNNING 执行中，COMPLETED 全部成功，PARTIAL 存在未成功样本，CANCELLED 已取消',
    created_by VARCHAR(100) DEFAULT NULL COMMENT '创建人 UM 账号',
    create_time DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP COMMENT '任务创建时间',
    update_time DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP COMMENT '任务最近更新时间',
    PRIMARY KEY (id),
    KEY idx_eval_task_status (status, create_time),
    KEY idx_eval_task_dataset (dataset_id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci COMMENT='持久化模型评测任务';

CREATE TABLE IF NOT EXISTS mg_eval_result (
    id VARCHAR(32) NOT NULL COMMENT '样本执行结果 ID',
    task_id VARCHAR(32) NOT NULL COMMENT '所属评测任务 ID，关联 mg_eval_task.id',
    case_id VARCHAR(32) NOT NULL COMMENT '执行的样本 ID，关联 mg_eval_case.id',
    attempt INT NOT NULL COMMENT '同一任务下该样本的执行轮次，从 1 开始，重跑时递增',
    status VARCHAR(24) NOT NULL COMMENT '执行状态：WAITING 待执行，RUNNING 执行中，SUCCESS 成功，FAILED 失败，TIMEOUT 超时，TRUNCATED 超出响应上限，UNCERTAIN 租约过期且执行结果未知，CANCELLED 已取消',
    lease_owner VARCHAR(64) DEFAULT NULL COMMENT '领取该次执行的工作进程标识',
    lease_until DATETIME DEFAULT NULL COMMENT '执行租约到期时间，用于识别失联任务',
    started_time DATETIME DEFAULT NULL COMMENT '本次执行的开始时间',
    finished_time DATETIME DEFAULT NULL COMMENT '本次执行的结束时间',
    request_json LONGTEXT COMMENT '样本执行使用的请求正文 JSON',
    response_json LONGTEXT COMMENT '执行结果快照 JSON，包含原始响应及解析结果',
    http_status INT DEFAULT NULL COMMENT '上游 HTTP 状态码，未收到响应时为空',
    latency_ms BIGINT DEFAULT NULL COMMENT '本次样本执行耗时，单位为毫秒',
    input_tokens INT DEFAULT NULL COMMENT '评测模型调用的输入 Token 数',
    output_tokens INT DEFAULT NULL COMMENT '评测模型调用的输出 Token 数',
    token_source VARCHAR(16) DEFAULT NULL COMMENT 'Token 统计来源：usage 上游用量，estimated 网关估算，none 无用量',
    response_complete TINYINT(1) DEFAULT NULL COMMENT '模型响应是否完整，1 完整，0 不完整，空为尚无判定',
    verdict VARCHAR(16) NOT NULL DEFAULT 'PENDING' COMMENT '人工评审结论：PENDING 待评，PASS 通过，FAIL 不通过',
    score INT DEFAULT NULL COMMENT '人工评分，取值 0 至 100',
    note TEXT COMMENT '人工评语',
    update_time DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP COMMENT '本次执行结果最近更新时间',
    PRIMARY KEY (id),
    UNIQUE KEY uk_eval_result_attempt (task_id, case_id, attempt),
    KEY idx_eval_result_task (task_id, status),
    KEY idx_eval_result_lease (status, lease_until)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci COMMENT='评测每次执行结果及人工评分';
