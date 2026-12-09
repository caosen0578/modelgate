-- ============================================================================
-- ModelGate · 完整建表脚本（全新库一次性执行）
-- ----------------------------------------------------------------------------
-- 字符集：utf8mb4          排序规则：utf8mb4_unicode_ci（字符串默认）
-- 引擎：InnoDB             时区：Asia/Shanghai
-- ----------------------------------------------------------------------------
-- 执行方式：在目标数据库下直接执行（脚本不含 CREATE DATABASE / USE，
--          请先 `USE 你的库名;` 或用 `mysql -h.. -P.. -u.. -p 库名 < modelgate_schema.sql`）。
--          主机、专用部署账号及库名使用已审批的模型库配置，不使用本地共享库示例。
-- ----------------------------------------------------------------------------
-- 内部规范基础字段：
--   creater      创建人           create_time  创建时间
--   updater      修改人           update_time  修改时间
--   is_del       删除标志(逻辑删除，'0'=未删 '1'=已删，@TableLogic 驱动)
--   creater_um   创建人 UM        updater_um   更新人 UM
--   → 由 AuditFieldMetaObjectHandler 自动填充；creater/updater/um 当前占位为 NULL。
-- 两处例外（有意为之，勿"补齐"）：
--   mg_audit_log       高频追加表，不含任何基础字段，按 create_time 物理清理
--   mg_gateway_config  含其余基础字段但**无 is_del**：config_key 即主键，软删后同 key
--                      无法重建（详见该表上方说明），改为物理删除
-- 建表顺序遵循外键依赖：先父表（mg_model / mg_app / mg_service）后子表。
-- ============================================================================

-- ============================================================================
-- 1. mg_model —— AI 模型实例
-- ============================================================================
CREATE TABLE IF NOT EXISTS mg_model (
    id             BIGINT       NOT NULL AUTO_INCREMENT           COMMENT '主键，自增',
    model_id       VARCHAR(64)  NOT NULL                          COMMENT '对外暴露的模型标识（业务唯一键），如 gpt-4o',
    -- 留空 = 直接透传 model_id；填了 = 转发前把请求体里的 model 换成它。
    -- 用途：同一真实模型部署在多个平台时，平台会以「模型 ID 重复」拒绝新增第二个地址，
    -- 于是对外换个名字、转发前再改回真实 ID。调用方无感知，审计与配额仍按对外 ID 统计。
    upstream_model_id VARCHAR(64)                                 COMMENT '上游真实模型 ID，留空则透传 model_id',
    model_name     VARCHAR(128) NOT NULL                          COMMENT '模型展示名称',
    provider       VARCHAR(32)  NOT NULL                          COMMENT '提供商：openai|azure_openai|anthropic|private|custom',
    model_type     VARCHAR(32)  NOT NULL DEFAULT 'chat'           COMMENT '模型类型：chat|embedding|image|audio',
    api_spec       VARCHAR(64)  NOT NULL DEFAULT 'openai'         COMMENT '适配器 ID，能力以 provider-adapters 目录为准',
    response_mode  VARCHAR(32)  NOT NULL DEFAULT 'PASSTHROUGH'    COMMENT 'PASSTHROUGH 原生响应；OPENAI_COMPATIBLE OpenAI 兼容响应',
    sse_heartbeat_enabled TINYINT(1) NOT NULL DEFAULT 0            COMMENT '模型业务 SSE 心跳开关：0 关闭，1 开启',
    sse_heartbeat_interval_seconds INT NOT NULL DEFAULT 30       COMMENT '下行空闲心跳间隔（秒，1～90）',
    config_version INT          NOT NULL DEFAULT 1               COMMENT '适配器配置版本',
    adapter_config TEXT                                          COMMENT '非机密协议配置 JSON；当前四适配器只接受空对象',
    upstream_url   VARCHAR(512) NOT NULL                          COMMENT '上游模型服务请求地址（协议+域名+端口，不含接口路径）',
    upstream_path  VARCHAR(256)                                   COMMENT '上游接口路径，如 /v1/chat/completions；留空则按 api_spec 取默认值（openai/custom 透传调用方路径，anthropic 用 /v1/messages，azure 忽略本字段）',
    timeout_ms     INT          NOT NULL DEFAULT 30000            COMMENT '仅管理探测/对话测试超时参考，业务模型转发不使用',
    default_params TEXT                                           COMMENT '默认参数（JSON），业务未传时注入，可被业务覆盖',
    force_params   TEXT                                           COMMENT '强制参数（JSON），强制注入，业务不可覆盖',
    param_mapping  TEXT                                           COMMENT '自定义字段映射规则（JSON），仅 api_spec=custom 时使用',
    description    VARCHAR(512)                                   COMMENT '模型描述/备注',
    enabled        TINYINT(1)   NOT NULL DEFAULT 1                COMMENT '是否启用：1=启用 0=禁用（禁用后请求该模型返回 503）',
    creater        VARCHAR(50)  CHARACTER SET utf8mb4 COLLATE utf8mb4_bin DEFAULT NULL COMMENT '创建人',
    create_time    DATETIME     DEFAULT CURRENT_TIMESTAMP         COMMENT '创建时间',
    updater        VARCHAR(50)  CHARACTER SET utf8mb4 COLLATE utf8mb4_bin DEFAULT NULL COMMENT '修改人',
    update_time    DATETIME     DEFAULT CURRENT_TIMESTAMP ON UPDATE CURRENT_TIMESTAMP COMMENT '修改时间',
    is_del         VARCHAR(50)  CHARACTER SET utf8mb4 COLLATE utf8mb4_bin DEFAULT '0' COMMENT '删除标志：1=已删除 0=未删除（逻辑删除）',
    creater_um     VARCHAR(100) DEFAULT NULL                      COMMENT '创建人 UM 账号',
    updater_um     VARCHAR(100) DEFAULT NULL                      COMMENT '更新人 UM 账号',
    PRIMARY KEY (id),
    UNIQUE KEY uk_model_id (model_id, is_del)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci COMMENT='AI 模型实例';

-- ============================================================================
-- 2. mg_model_credential —— 模型上游鉴权凭证（与 mg_model 一对一）
-- ============================================================================
CREATE TABLE IF NOT EXISTS mg_model_credential (
    id            BIGINT       NOT NULL AUTO_INCREMENT            COMMENT '主键，自增',
    model_id      VARCHAR(64)  NOT NULL                          COMMENT '关联 mg_model.model_id（一对一）',
    auth_type     VARCHAR(32)  NOT NULL                          COMMENT '上游鉴权类型：api_key|ak_sk|azure|none',
    access_key    VARCHAR(256)                                   COMMENT 'AK 或 Azure resource name（明文）',
    secret_key    VARCHAR(1024)                                  COMMENT 'SK/密钥，加密存储（AES-256-GCM，密文为小写 hex）',
    extra_config  TEXT                                           COMMENT '额外配置（JSON），如 Azure deployment_id/api_version',
    creater       VARCHAR(50)  CHARACTER SET utf8mb4 COLLATE utf8mb4_bin DEFAULT NULL COMMENT '创建人',
    create_time   DATETIME     DEFAULT CURRENT_TIMESTAMP         COMMENT '创建时间',
    updater       VARCHAR(50)  CHARACTER SET utf8mb4 COLLATE utf8mb4_bin DEFAULT NULL COMMENT '修改人',
    update_time   DATETIME     DEFAULT CURRENT_TIMESTAMP ON UPDATE CURRENT_TIMESTAMP COMMENT '修改时间',
    is_del        VARCHAR(50)  CHARACTER SET utf8mb4 COLLATE utf8mb4_bin DEFAULT '0' COMMENT '删除标志：1=已删除 0=未删除（逻辑删除）',
    creater_um    VARCHAR(100) DEFAULT NULL                      COMMENT '创建人 UM 账号',
    updater_um    VARCHAR(100) DEFAULT NULL                      COMMENT '更新人 UM 账号',
    PRIMARY KEY (id),
    UNIQUE KEY uk_model_id (model_id, is_del),
    -- model_id 允许在管理页改名；凭证业务键必须随父记录同步变化。
    CONSTRAINT fk_modelcred_model FOREIGN KEY (model_id) REFERENCES mg_model (model_id)
        ON UPDATE CASCADE
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci COMMENT='模型上游鉴权凭证';

-- ============================================================================
-- 3. mg_app —— 接入系统（调用方应用）
-- ============================================================================
CREATE TABLE IF NOT EXISTS mg_app (
    id           BIGINT       NOT NULL AUTO_INCREMENT             COMMENT '主键，自增',
    app_id       VARCHAR(64)  NOT NULL                           COMMENT '应用唯一标识（业务唯一键）',
    subject_type VARCHAR(16)  NOT NULL DEFAULT 'SYSTEM'          COMMENT '接入主体类型：SYSTEM 或 PERSONAL',
    person_um    VARCHAR(64)                                    COMMENT '个人接入规范化 UM；系统为 NULL',
    system_name  VARCHAR(128) NOT NULL                           COMMENT '所属业务系统中文名称',
    app_name     VARCHAR(128) NOT NULL                           COMMENT '应用名称',
    sys_code     VARCHAR(64)  NOT NULL                           COMMENT '所属系统编码，如 CRM、BI',
    app_code     VARCHAR(64)  NOT NULL                           COMMENT '应用编码（系统内唯一）',
    owner        VARCHAR(64)  NOT NULL                           COMMENT '负责人',
    remark       VARCHAR(512)                                    COMMENT '备注',
    enabled      TINYINT(1)   NOT NULL DEFAULT 1                 COMMENT '是否启用：1=启用 0=禁用（禁用后该系统所有凭证立即失效）',
    creater      VARCHAR(50)  CHARACTER SET utf8mb4 COLLATE utf8mb4_bin DEFAULT NULL COMMENT '创建人',
    create_time  DATETIME     DEFAULT CURRENT_TIMESTAMP          COMMENT '创建时间',
    updater      VARCHAR(50)  CHARACTER SET utf8mb4 COLLATE utf8mb4_bin DEFAULT NULL COMMENT '修改人',
    update_time  DATETIME     DEFAULT CURRENT_TIMESTAMP ON UPDATE CURRENT_TIMESTAMP COMMENT '修改时间',
    is_del       VARCHAR(50)  CHARACTER SET utf8mb4 COLLATE utf8mb4_bin DEFAULT '0' COMMENT '删除标志：1=已删除 0=未删除（逻辑删除）',
    creater_um   VARCHAR(100) DEFAULT NULL                       COMMENT '创建人 UM 账号',
    updater_um   VARCHAR(100) DEFAULT NULL                       COMMENT '更新人 UM 账号',
    PRIMARY KEY (id),
    UNIQUE KEY uk_app_id (app_id, is_del),
    UNIQUE KEY uk_app_person_um (person_um)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci COMMENT='接入主体（系统或个人）';

-- ============================================================================
-- 4. mg_app_credential —— 接入系统调用凭证
-- ============================================================================
CREATE TABLE IF NOT EXISTS mg_app_credential (
    id               BIGINT       NOT NULL AUTO_INCREMENT         COMMENT '主键，自增',
    app_id           VARCHAR(64)  NOT NULL                       COMMENT '关联 mg_app.app_id',
    cred_name        VARCHAR(128) NOT NULL                       COMMENT '凭证名称',
    cred_type        VARCHAR(32)  NOT NULL                       COMMENT '凭证类型：api_key|ak_sk',
    access_key       VARCHAR(128)                                COMMENT 'AK 明文 / API Key 末 4 位（仅展示用）',
    secret_hash      VARCHAR(128)                                COMMENT 'SHA-256(api_key) 或 SHA-256(sk)，64 位小写 hex，用于鉴权比对',
    secret_encrypted VARCHAR(512)                                COMMENT '加密后的 SK（AES-256-GCM，密文为小写 hex），仅 ak_sk 类型使用',
    enabled          TINYINT(1)   NOT NULL DEFAULT 1             COMMENT '是否启用：1=启用 0=禁用',
    expires_at       DATETIME                                    COMMENT '过期时间，NULL=永久有效（过期后返回 403）',
    remark           VARCHAR(512)                                COMMENT '备注',
    creater          VARCHAR(50)  CHARACTER SET utf8mb4 COLLATE utf8mb4_bin DEFAULT NULL COMMENT '创建人',
    create_time      DATETIME     DEFAULT CURRENT_TIMESTAMP      COMMENT '创建时间',
    updater          VARCHAR(50)  CHARACTER SET utf8mb4 COLLATE utf8mb4_bin DEFAULT NULL COMMENT '修改人',
    update_time      DATETIME     DEFAULT CURRENT_TIMESTAMP ON UPDATE CURRENT_TIMESTAMP COMMENT '修改时间',
    is_del           VARCHAR(50)  CHARACTER SET utf8mb4 COLLATE utf8mb4_bin DEFAULT '0' COMMENT '删除标志：1=已删除 0=未删除（逻辑删除）',
    creater_um       VARCHAR(100) DEFAULT NULL                   COMMENT '创建人 UM 账号',
    updater_um       VARCHAR(100) DEFAULT NULL                   COMMENT '更新人 UM 账号',
    PRIMARY KEY (id),
    KEY idx_app_id (app_id),
    KEY idx_secret_hash (secret_hash),
    CONSTRAINT fk_appcred_app FOREIGN KEY (app_id) REFERENCES mg_app (app_id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci COMMENT='接入系统调用凭证';

-- ============================================================================
-- 5. mg_app_model_auth —— 接入系统对模型的授权
--    唯一键含 is_del：软删行不占用 (app_id, model_id)，支持撤销后重新授权
-- ============================================================================
CREATE TABLE IF NOT EXISTS mg_app_model_auth (
    id             BIGINT      NOT NULL AUTO_INCREMENT            COMMENT '主键，自增',
    app_id         VARCHAR(64) NOT NULL                          COMMENT '关联 mg_app.app_id',
    model_id       VARCHAR(64) NOT NULL                          COMMENT '关联 mg_model.model_id',
    enabled        TINYINT(1)  NOT NULL DEFAULT 1                COMMENT '是否启用：1=启用 0=禁用（禁用后该系统访问该模型返回 403）',
    qps_limit      INT         NOT NULL DEFAULT 0                COMMENT '每秒请求数上限，0=不限',
    daily_limit    INT         NOT NULL DEFAULT 0                COMMENT '每日请求数上限，0=不限',
    monthly_tokens BIGINT      NOT NULL DEFAULT 0                COMMENT '每月 Token 消耗上限，0=不限',
    payload_log_enabled TINYINT(1) NOT NULL DEFAULT 0            COMMENT '请求/响应报文记录开关：1=记录到 mg_request_payload，0=不记录（默认关闭）',
    expires_at     DATETIME                                     COMMENT '授权过期时间，NULL=永久授权（过期等同禁用）',
    creater        VARCHAR(50)  CHARACTER SET utf8mb4 COLLATE utf8mb4_bin DEFAULT NULL COMMENT '创建人',
    create_time    DATETIME     DEFAULT CURRENT_TIMESTAMP        COMMENT '创建时间',
    updater        VARCHAR(50)  CHARACTER SET utf8mb4 COLLATE utf8mb4_bin DEFAULT NULL COMMENT '修改人',
    update_time    DATETIME     DEFAULT CURRENT_TIMESTAMP ON UPDATE CURRENT_TIMESTAMP COMMENT '修改时间',
    is_del         VARCHAR(50)  CHARACTER SET utf8mb4 COLLATE utf8mb4_bin DEFAULT '0' COMMENT '删除标志：1=已删除 0=未删除（逻辑删除）',
    creater_um     VARCHAR(100) DEFAULT NULL                     COMMENT '创建人 UM 账号',
    updater_um     VARCHAR(100) DEFAULT NULL                     COMMENT '更新人 UM 账号',
    PRIMARY KEY (id),
    UNIQUE KEY uk_app_model (app_id, model_id, is_del),
    KEY idx_model_id (model_id),
    CONSTRAINT fk_auth_app   FOREIGN KEY (app_id)   REFERENCES mg_app (app_id),
    -- 模型改名后授权关系继续指向同一模型；历史审计/报文表没有外键，仍保留旧 ID。
    CONSTRAINT fk_auth_model FOREIGN KEY (model_id) REFERENCES mg_model (model_id)
        ON UPDATE CASCADE
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci COMMENT='接入系统对模型的调用授权';

-- ============================================================================
-- 6. mg_access_rule —— 访问控制规则（IP / CIDR / 域名白名单，K8s 友好）
--    规则为空 = 不限制来源
-- ============================================================================
CREATE TABLE IF NOT EXISTS mg_access_rule (
    id           BIGINT       NOT NULL AUTO_INCREMENT             COMMENT '主键，自增',
    app_id       VARCHAR(64)  NOT NULL                           COMMENT '关联 mg_app.app_id',
    rule_type    VARCHAR(32)  NOT NULL                           COMMENT '规则类型：ip|cidr|domain|domain_wildcard',
    rule_value   VARCHAR(256) NOT NULL                           COMMENT '规则值：IP / CIDR 段 / 域名 / 通配域名',
    remark       VARCHAR(256)                                    COMMENT '备注',
    creater      VARCHAR(50)  CHARACTER SET utf8mb4 COLLATE utf8mb4_bin DEFAULT NULL COMMENT '创建人',
    create_time  DATETIME     DEFAULT CURRENT_TIMESTAMP          COMMENT '创建时间',
    updater      VARCHAR(50)  CHARACTER SET utf8mb4 COLLATE utf8mb4_bin DEFAULT NULL COMMENT '修改人',
    update_time  DATETIME     DEFAULT CURRENT_TIMESTAMP ON UPDATE CURRENT_TIMESTAMP COMMENT '修改时间',
    is_del       VARCHAR(50)  CHARACTER SET utf8mb4 COLLATE utf8mb4_bin DEFAULT '0' COMMENT '删除标志：1=已删除 0=未删除（逻辑删除）',
    creater_um   VARCHAR(100) DEFAULT NULL                       COMMENT '创建人 UM 账号',
    updater_um   VARCHAR(100) DEFAULT NULL                       COMMENT '更新人 UM 账号',
    PRIMARY KEY (id),
    KEY idx_app_id (app_id),
    CONSTRAINT fk_rule_app FOREIGN KEY (app_id) REFERENCES mg_app (app_id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci COMMENT='访问控制规则（K8s 友好）';

-- ============================================================================
-- 7. mg_gateway_config —— 网关全局配置（KV 结构，热更新，无需重启）
--    ⚠️ 本表**无 is_del、物理删除**，与其余 6 张管理表的约定不同，是有意为之：
--       config_key 即主键，逻辑删除后行仍在，再存同名 key 会因 selectById 被过滤而走
--       insert → 主键冲突，导致"配置项删了就加不回来"。且配置非业务数据无留痕需求
--       （追溯有 updater / update_time）。对应实体 GatewayConfigEntity 亦不含 isDel 字段。
-- ============================================================================
CREATE TABLE IF NOT EXISTS mg_gateway_config (
    config_key    VARCHAR(128) NOT NULL                          COMMENT '配置键（主键，全局唯一）',
    config_value  TEXT         NOT NULL                          COMMENT '配置值',
    description   VARCHAR(256)                                   COMMENT '配置说明',
    creater       VARCHAR(50)  CHARACTER SET utf8mb4 COLLATE utf8mb4_bin DEFAULT NULL COMMENT '创建人',
    create_time   DATETIME     DEFAULT CURRENT_TIMESTAMP         COMMENT '创建时间',
    updater       VARCHAR(50)  CHARACTER SET utf8mb4 COLLATE utf8mb4_bin DEFAULT NULL COMMENT '修改人',
    update_time   DATETIME     DEFAULT CURRENT_TIMESTAMP ON UPDATE CURRENT_TIMESTAMP COMMENT '修改时间',
    creater_um    VARCHAR(100) DEFAULT NULL                      COMMENT '创建人 UM 账号',
    updater_um    VARCHAR(100) DEFAULT NULL                      COMMENT '更新人 UM 账号',
    PRIMARY KEY (config_key)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci COMMENT='网关动态配置（KV，物理删除）';

-- 初始配置（幂等：已存在则不覆盖）
-- 注：仅保留确有代码读取的配置项。
-- 已移除 'auth.enabled' 与 'rate.limit.default'：二者全链路无任何读取方（死开关），
-- 运维在管理页改动会显示成功但毫无作用，属误导性配置，详见 spec/modelgate/11 §16。
-- ============================================================================
-- 9. mg_request_payload —— 模型调用请求/响应报文留档
--    仅当 mg_app_model_auth.payload_log_enabled=1 时才写入；通过 trace_id 关联 mg_audit_log。
--    独立成表而非给审计表加列：审计是全量高频瘦表，报文只在开关开启时产生且体积大，
--    保留期也应远短于审计（modelgate.payload-log.retention-days）。
--    ⚠️ Token 不在本表冗余：唯一真相在 mg_audit_log，统计一律走审计表。
-- ============================================================================
CREATE TABLE IF NOT EXISTS mg_request_payload (
    id              BIGINT       NOT NULL AUTO_INCREMENT        COMMENT '主键，自增',
    trace_id        VARCHAR(64)  NOT NULL                       COMMENT '全链路追踪 ID，关联 mg_audit_log.trace_id',
    traffic_type    VARCHAR(16)  NOT NULL DEFAULT 'model'       COMMENT '流量类型：model=模型流量 service=通用服务流量',
    app_id          VARCHAR(64)                                 COMMENT '调用方 appId（冗余自审计，便于按接入系统直接筛选）',
    model_id        VARCHAR(64)                                 COMMENT '模型 ID（冗余自审计，便于按模型直接筛选）',
    service_id      VARCHAR(64)                                 COMMENT '服务编码（traffic_type=service 时写入，model 流量为 NULL）',
    is_stream       TINYINT(1)   NOT NULL DEFAULT 0             COMMENT '是否流式响应：1=SSE 流式，0=一次性返回',
    request_method  VARCHAR(10)                                 COMMENT '入站请求的 HTTP 方法（回放用）。模型流量恒为 POST，服务流量由接入方接口决定；upgrade_20260829 之前的历史报文为 NULL',
    request_path    VARCHAR(512)                                COMMENT '入站请求路径含 query（回放用），如 /svc/crm/api/v2/query?x=1；upgrade_20260829 之前的历史报文为 NULL',
    request_headers MEDIUMTEXT                                  COMMENT '全部入站请求头 JSON 快照，包含 Authorization/Cookie/API Key/Token/JWT/签名等凭证字段；代码限制单值与总字符数',
    request_body    LONGTEXT                                    COMMENT '请求报文原文（JSON）。⚠️ 含用户原始 prompt，脱敏方案待定',
    response_raw    LONGTEXT                                    COMMENT '响应报文原文：流式为完整 SSE 流（含 data: 前缀与所有分帧），非流式为原始 JSON。供排查时完整复现上游返回',
    response_text   LONGTEXT                                    COMMENT '响应正文：流式为各帧 delta.content 拼接后的最终文本，非流式为 choices[0].message.content。供查询展示，人可直读',
    finish_reason   VARCHAR(32)                                 COMMENT '结束原因：stop|length|tool_calls|content_filter 等，取自响应最后一帧',
    upstream_status INT                                         COMMENT '上游返回的 HTTP 状态码',
    -- ⚠️ 当前实现只会写入 none / response 两种值（PayloadService.toEntity）。
    -- request / both 是预留取值：请求侧目前没有截断机制（BodyParseFilter 用 DataBufferUtils.join
    -- 一次性读全请求体，没有字节上限，max-capture-bytes 只作用于响应采集侧），
    -- 除非将来给请求体也加采集上限，否则这两个值永远不会出现。管理面筛选只提供 none / response。
    truncated       VARCHAR(16)  NOT NULL DEFAULT 'none'        COMMENT '截断标记：none=完整 response=响应被截（触发内存保护阈值）。request/both 为预留值，当前实现不会写入',
    create_time     DATETIME     NOT NULL DEFAULT CURRENT_TIMESTAMP COMMENT '记录写入时间（用于保留期清理）',
    PRIMARY KEY (id),
    KEY idx_trace_id        (trace_id),
    KEY idx_app_model_time  (app_id, model_id, create_time),
    KEY idx_service_time    (service_id, create_time),
    KEY idx_create_time     (create_time)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci COMMENT='模型调用请求/响应报文留档（按授权开关记录，保留期独立于审计）';


INSERT INTO mg_gateway_config (config_key, config_value, description) VALUES
    ('circuit.breaker.enabled', 'true',                  '熔断开关：true=开启（CircuitBreakerFilter 读取）')
ON DUPLICATE KEY UPDATE config_key = config_key;

-- ============================================================================
-- 8. mg_audit_log —— 调用审计日志（高频追加表，无基础字段，仅记录 create_time）
--    被 AuditCleanupService（按 create_time 清理）与用量统计 SQL 直接引用
-- ============================================================================
CREATE TABLE IF NOT EXISTS mg_audit_log (
    id             BIGINT        NOT NULL AUTO_INCREMENT          COMMENT '主键，自增',
    trace_id       VARCHAR(64)   NOT NULL                        COMMENT '全链路追踪 ID',
    traffic_type   VARCHAR(16)   NOT NULL DEFAULT 'model'       COMMENT '流量类型：model=模型流量 service=通用服务流量',
    app_id         VARCHAR(64)                                   COMMENT '调用方 appId（鉴权通过后写入）',
    model_id       VARCHAR(64)                                   COMMENT '请求的模型 ID',
    service_id     VARCHAR(64)                                   COMMENT '服务编码（traffic_type=service 时写入，model 流量为 NULL）',
    cred_type      VARCHAR(32)                                   COMMENT '凭证类型：api_key|ak_sk',
    client_ip      VARCHAR(64)                                   COMMENT '客户端 IP（X-Forwarded-For 优先）',
    caller_app_id  VARCHAR(64)                                   COMMENT '调用方系统标识（X-App-Id 请求头声明，非鉴权字段）',
    codebuddy_user_id VARCHAR(36)                                COMMENT '获准进行个人归属的 CodeBuddy 应用所提供的 UUID',
    request_path   VARCHAR(512)                                  COMMENT '请求路径，如 /v1/chat/completions',
    http_status    INT                                           COMMENT '响应 HTTP 状态码',
    latency_ms     INT                                           COMMENT '请求耗时（毫秒）',
    model_call_started_ms BIGINT DEFAULT NULL                     COMMENT '进入上游转发的模型请求的开始时间（Unix 毫秒）',
    model_call_success TINYINT(1) DEFAULT NULL                    COMMENT '模型调用结果：1成功、0失败，历史和本地拒绝为空',
    input_tokens   INT           NOT NULL DEFAULT 0              COMMENT '输入 Token 数',
    output_tokens  INT           NOT NULL DEFAULT 0              COMMENT '输出 Token 数',
    token_source   VARCHAR(16)                                   COMMENT 'Token 来源口径：usage=上游精确返回 estimated=本地估算 none=无',
    error_msg      VARCHAR(1024)                                 COMMENT '错误信息（失败时记录）',
    create_time    DATETIME      NOT NULL DEFAULT CURRENT_TIMESTAMP COMMENT '事件发生时间（写入时间）',
    PRIMARY KEY (id),
    KEY idx_trace_id    (trace_id),
    KEY idx_app_id      (app_id),
    KEY idx_model_id    (model_id),
    KEY idx_service_id  (service_id),
    KEY idx_create_time (create_time)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci COMMENT='调用审计日志';

-- ============================================================================
-- 9. mg_service —— 通用服务注册（/svc/{service_id}/** 流量的上游目标）
--    与 mg_model 平级但刻意分表：模型有 api_spec/default_params/force_params/param_mapping
--    一整套专属字段，服务一个都用不上；两者路由键也本质不同（模型在 body 的 model 字段，
--    服务在 path），合表迟早要靠 if(targetType) 分叉。详见 spec/modelgate/12 §1.1。
-- ============================================================================
CREATE TABLE IF NOT EXISTS mg_service (
    id             BIGINT       NOT NULL AUTO_INCREMENT           COMMENT '主键，自增',
    -- 对外路径就是 /svc/{service_id}/**，因此它是 URL 的一部分：一经创建不可修改
    -- （改名等于换 URL，接入方必须同步改代码，那是"新建+下线"而不是"改名"）。
    -- 与 mg_model.model_id 的差别正在于此，后者是协议字段、支持 ON UPDATE CASCADE 改名。
    service_id     VARCHAR(64)  NOT NULL                          COMMENT '服务编码（业务唯一键），对外路径 /svc/{service_id}/**；格式 ^[a-z0-9][a-z0-9-]{1,31}$，创建后不可修改',
    service_name   VARCHAR(128) NOT NULL                          COMMENT '服务展示名称',
    owner_system   VARCHAR(128)                                   COMMENT '所属业务系统中文名（与 mg_app.system_name 同口径，仅展示）',
    upstream_url   VARCHAR(512) NOT NULL                          COMMENT '上游地址（协议+域名+端口[+固定前缀路径]，末尾斜杠由代码规范化去掉）',
    strip_prefix   TINYINT(1)   NOT NULL DEFAULT 1                COMMENT '是否剥掉 /svc/{service_id} 再转发：1=剥掉（默认）0=完整路径原样转发',
    -- 每服务独立超时，通过 Route metadata 的 response-timeout 下发给 NettyRoutingFilter。
    -- 注意该值的真实语义是「等上游吐出响应头的最长时间」，管不到响应体（SSE 帧不受它约束）——
    -- 与 mg_model.timeout_ms 只用于连通性测试不同，本字段是真正生效的。详见 12 §11.1。
    timeout_ms     INT          NOT NULL DEFAULT 0                COMMENT '单请求超时（毫秒），0=沿用全局 httpclient.response-timeout',
    sse            TINYINT(1)   NOT NULL DEFAULT 0                COMMENT '是否 SSE 服务：1=是（影响管理面展示与熔断配置选择，不影响转发本身）',
    -- 连通性探测配置：接入的服务接口各有各的请求方式，固定 GET 打根路径的探测结果没参考价值。
    -- ⚠️ probe_method 选非 GET 意味着探测会对上游产生**真实副作用**（写接口可能真的建数据），
    --    网关无法替业务判断哪个接口幂等，由录入者决定，管理页面有显著警告、服务端打 WARN 留痕。
    probe_method   VARCHAR(8)   NOT NULL DEFAULT 'GET'          COMMENT '连通性探测使用的 HTTP 方法：GET(默认,无副作用)|POST|PUT|DELETE|HEAD',
    probe_path     VARCHAR(256)                                 COMMENT '连通性探测路径，如 /health；留空则探测上游根路径',
    probe_body     TEXT                                         COMMENT '连通性探测请求体（JSON），仅 probe_method 需要请求体时使用',
    -- 报文开关放在服务本身而非授权行：模型侧放授权行是因为不同接入系统合规要求不同；
    -- 服务侧的诉求是「每个接口录入时决定记不记」，粒度在接口本身，放这里更贴合且少一次查询。
    payload_log_enabled TINYINT(1) NOT NULL DEFAULT 0             COMMENT '请求/响应报文记录开关：1=记录到 mg_request_payload，0=不记录（默认关闭）',
    description    VARCHAR(512)                                   COMMENT '服务描述/备注',
    enabled        TINYINT(1)   NOT NULL DEFAULT 1                COMMENT '是否启用：1=启用 0=禁用（禁用后请求该服务返回 503）',
    creater        VARCHAR(50)  CHARACTER SET utf8mb4 COLLATE utf8mb4_bin DEFAULT NULL COMMENT '创建人',
    create_time    DATETIME     DEFAULT CURRENT_TIMESTAMP         COMMENT '创建时间',
    updater        VARCHAR(50)  CHARACTER SET utf8mb4 COLLATE utf8mb4_bin DEFAULT NULL COMMENT '修改人',
    update_time    DATETIME     DEFAULT CURRENT_TIMESTAMP ON UPDATE CURRENT_TIMESTAMP COMMENT '修改时间',
    is_del         VARCHAR(50)  CHARACTER SET utf8mb4 COLLATE utf8mb4_bin DEFAULT '0' COMMENT '删除标志：1=已删除 0=未删除（逻辑删除）',
    creater_um     VARCHAR(100) DEFAULT NULL                      COMMENT '创建人 UM 账号',
    updater_um     VARCHAR(100) DEFAULT NULL                      COMMENT '更新人 UM 账号',
    PRIMARY KEY (id),
    UNIQUE KEY uk_service_id (service_id, is_del)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci COMMENT='通用服务注册（/svc/** 流量的上游目标）';

-- ============================================================================
-- 10. mg_service_credential —— 服务上游鉴权凭证（与 mg_service 一对一）
-- ============================================================================
CREATE TABLE IF NOT EXISTS mg_service_credential (
    id            BIGINT       NOT NULL AUTO_INCREMENT            COMMENT '主键，自增',
    service_id    VARCHAR(64)  NOT NULL                          COMMENT '关联 mg_service.service_id（一对一）',
    auth_type     VARCHAR(32)  NOT NULL DEFAULT 'none'           COMMENT '上游鉴权类型：none=不注入 | api_key=Authorization Bearer | ak_sk=X-Access-Key/X-Secret-Key | custom_header=仅注入 extra_headers',
    access_key    VARCHAR(256)                                   COMMENT 'AK（明文）；auth_type=custom_header/none 时不使用',
    secret_key    VARCHAR(1024)                                  COMMENT 'SK/密钥，加密存储（AES-256-GCM，CryptoService，密文为小写 hex）',
    -- 上游要求的固定自定义头，如 {"X-Tenant":"ficc","X-Channel":"gateway"}。
    -- 整体加密：这些头里经常混着签名密钥、租户令牌一类的敏感值，不能明文落库。
    extra_headers TEXT                                           COMMENT '附加上游请求头（JSON 对象，加密存储，密文为小写 hex）',
    creater       VARCHAR(50)  CHARACTER SET utf8mb4 COLLATE utf8mb4_bin DEFAULT NULL COMMENT '创建人',
    create_time   DATETIME     DEFAULT CURRENT_TIMESTAMP         COMMENT '创建时间',
    updater       VARCHAR(50)  CHARACTER SET utf8mb4 COLLATE utf8mb4_bin DEFAULT NULL COMMENT '修改人',
    update_time   DATETIME     DEFAULT CURRENT_TIMESTAMP ON UPDATE CURRENT_TIMESTAMP COMMENT '修改时间',
    is_del        VARCHAR(50)  CHARACTER SET utf8mb4 COLLATE utf8mb4_bin DEFAULT '0' COMMENT '删除标志：1=已删除 0=未删除（逻辑删除）',
    creater_um    VARCHAR(100) DEFAULT NULL                      COMMENT '创建人 UM 账号',
    updater_um    VARCHAR(100) DEFAULT NULL                      COMMENT '更新人 UM 账号',
    PRIMARY KEY (id),
    UNIQUE KEY uk_service_id (service_id, is_del),
    CONSTRAINT fk_svccred_service FOREIGN KEY (service_id) REFERENCES mg_service (service_id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci COMMENT='服务上游鉴权凭证';

-- ============================================================================
-- 11. mg_app_service_auth —— 接入系统对通用服务的调用授权
--     唯一键含 is_del：软删行不占用 (app_id, service_id)，支持撤销后重新授权
-- ============================================================================
CREATE TABLE IF NOT EXISTS mg_app_service_auth (
    id             BIGINT      NOT NULL AUTO_INCREMENT            COMMENT '主键，自增',
    app_id         VARCHAR(64) NOT NULL                          COMMENT '关联 mg_app.app_id',
    service_id     VARCHAR(64) NOT NULL                          COMMENT '关联 mg_service.service_id',
    enabled        TINYINT(1)  NOT NULL DEFAULT 1                COMMENT '是否启用：1=启用 0=禁用（禁用后该系统访问该服务返回 403）',
    qps_limit      INT         NOT NULL DEFAULT 0                COMMENT '每秒请求数上限，0=不限',
    daily_limit    INT         NOT NULL DEFAULT 0                COMMENT '每日请求数上限，0=不限',
    -- 刻意**没有** monthly_tokens：服务不产生 Token，该维度对它无意义。
    -- RateLimitService.checkAllQuotas 的月度参数传 0，方法内 ≤0 直接跳过、不发 Redis 命令。
    expires_at     DATETIME                                      COMMENT '授权过期时间，NULL=永久授权（过期等同禁用）',
    creater        VARCHAR(50)  CHARACTER SET utf8mb4 COLLATE utf8mb4_bin DEFAULT NULL COMMENT '创建人',
    create_time    DATETIME     DEFAULT CURRENT_TIMESTAMP        COMMENT '创建时间',
    updater        VARCHAR(50)  CHARACTER SET utf8mb4 COLLATE utf8mb4_bin DEFAULT NULL COMMENT '修改人',
    update_time    DATETIME     DEFAULT CURRENT_TIMESTAMP ON UPDATE CURRENT_TIMESTAMP COMMENT '修改时间',
    is_del         VARCHAR(50)  CHARACTER SET utf8mb4 COLLATE utf8mb4_bin DEFAULT '0' COMMENT '删除标志：1=已删除 0=未删除（逻辑删除）',
    creater_um     VARCHAR(100) DEFAULT NULL                     COMMENT '创建人 UM 账号',
    updater_um     VARCHAR(100) DEFAULT NULL                     COMMENT '更新人 UM 账号',
    PRIMARY KEY (id),
    UNIQUE KEY uk_app_service (app_id, service_id, is_del),
    KEY idx_service_id (service_id),
    CONSTRAINT fk_svcauth_app     FOREIGN KEY (app_id)     REFERENCES mg_app (app_id),
    CONSTRAINT fk_svcauth_service FOREIGN KEY (service_id) REFERENCES mg_service (service_id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci COMMENT='接入系统对通用服务的调用授权';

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
    payload_id BIGINT DEFAULT NULL COMMENT '源报文 ID，关联 mg_request_payload.id，自建样本为空',
    ordinal_no INT NOT NULL COMMENT '样本在当前评测集版本中的序号，从 1 开始',
    snapshot_json LONGTEXT NOT NULL COMMENT '评测请求与历史响应的快照 JSON',
    reference_text LONGTEXT COMMENT '可编辑的样本参考答案',
    difficulty VARCHAR(16) NOT NULL DEFAULT 'UNRATED' COMMENT '样本难度：UNRATED 未分级，EASY 简单，MEDIUM 中等，HARD 困难',
    title VARCHAR(128) DEFAULT NULL COMMENT '自建样本标题',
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
    model_score_json TEXT COMMENT '评分模型、分数、理由、时间及评分调用 Token',
    model_score_owner VARCHAR(32) DEFAULT NULL COMMENT '在途模型评分的租约标识',
    model_score_lease_until DATETIME DEFAULT NULL COMMENT '模型评分的租约失效时间',
    update_time DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP COMMENT '本次执行结果最近更新时间',
    PRIMARY KEY (id),
    UNIQUE KEY uk_eval_result_attempt (task_id, case_id, attempt),
    KEY idx_eval_result_task (task_id, status),
    KEY idx_eval_result_lease (status, lease_until)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci COMMENT='评测每次执行结果、人工评分及模型评分';

-- 模型部署监控。采集进程独立写入，按部署和周期读取。
CREATE TABLE IF NOT EXISTS mg_model_metric_sample (
    deployment_id VARCHAR(64)  NOT NULL COMMENT '配置中的部署标识',
    endpoint_id VARCHAR(64)    NOT NULL COMMENT '部署内监控端点标识',
    sampled_at BIGINT          NOT NULL COMMENT '采样周期起点 Unix 毫秒',
    interval_seconds INT       NULL COMMENT '采样时实际使用的周期秒数，历史样本允许为空',
    status VARCHAR(16)         NOT NULL COMMENT 'OK/TIMEOUT/ERROR/NO_METRICS',
    waiting INT                NULL COMMENT '排队请求数',
    running INT                NULL COMMENT '执行中请求数',
    first_token_p95_ms DOUBLE  NULL COMMENT '端点直接提供的首 Token P95，毫秒',
    first_token_buckets TEXT   NULL COMMENT '首 Token 累计直方图桶，边界为秒',
    PRIMARY KEY (deployment_id, sampled_at, endpoint_id),
    KEY idx_model_metric_expiry (sampled_at)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_bin COMMENT='模型部署监控的端点采样';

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
