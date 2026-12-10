-- ModelGate 网关库。日汇总按模型调用开始时间读取单日范围。
ALTER TABLE mg_audit_log ADD INDEX idx_mg_audit_model_started (model_call_started_ms);
