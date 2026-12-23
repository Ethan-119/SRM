-- 供应商风险评分字段升级脚本
-- 适用于已存在的 srm_supplier 表；新库由 sql/init.sql 直接创建。

ALTER TABLE srm_supplier ADD COLUMN IF NOT EXISTS risk_score NUMERIC(10,6);
ALTER TABLE srm_supplier ADD COLUMN IF NOT EXISTS risk_supplier_score NUMERIC(10,6);
ALTER TABLE srm_supplier ADD COLUMN IF NOT EXISTS risk_hhi_score NUMERIC(10,6);
ALTER TABLE srm_supplier ADD COLUMN IF NOT EXISTS risk_page_rank_score NUMERIC(10,6);
ALTER TABLE srm_supplier ADD COLUMN IF NOT EXISTS risk_relation_score NUMERIC(10,6);
ALTER TABLE srm_supplier ADD COLUMN IF NOT EXISTS risk_llm_score NUMERIC(10,6);
ALTER TABLE srm_supplier ADD COLUMN IF NOT EXISTS risk_hhi_weight NUMERIC(10,6);
ALTER TABLE srm_supplier ADD COLUMN IF NOT EXISTS risk_page_rank_weight NUMERIC(10,6);
ALTER TABLE srm_supplier ADD COLUMN IF NOT EXISTS risk_relation_weight NUMERIC(10,6);
ALTER TABLE srm_supplier ADD COLUMN IF NOT EXISTS risk_llm_weight NUMERIC(10,6);
ALTER TABLE srm_supplier ADD COLUMN IF NOT EXISTS risk_level VARCHAR(16);
ALTER TABLE srm_supplier ADD COLUMN IF NOT EXISTS risk_llm_reason TEXT;
ALTER TABLE srm_supplier ADD COLUMN IF NOT EXISTS risk_llm_fallback BOOLEAN DEFAULT FALSE;
ALTER TABLE srm_supplier ADD COLUMN IF NOT EXISTS risk_computed_at TIMESTAMP;
ALTER TABLE srm_supplier ADD COLUMN IF NOT EXISTS risk_expire_at TIMESTAMP;

COMMENT ON COLUMN srm_supplier.risk_score IS '综合风险分（HHI/PageRank/关联风险穿透/LLM 四项加权，0~1，越高风险越高）';
COMMENT ON COLUMN srm_supplier.risk_supplier_score IS '供应商质量分（0~1，越高越好）';
COMMENT ON COLUMN srm_supplier.risk_hhi_score IS 'HHI 供应集中度风险分（0~1）';
COMMENT ON COLUMN srm_supplier.risk_page_rank_score IS 'graphPageRank 风险分（0~1）';
COMMENT ON COLUMN srm_supplier.risk_relation_score IS '关联风险穿透风险分（0~1）';
COMMENT ON COLUMN srm_supplier.risk_llm_score IS 'LLM 定性风险分（0~1）';
COMMENT ON COLUMN srm_supplier.risk_hhi_weight IS 'HHI 风险权重';
COMMENT ON COLUMN srm_supplier.risk_page_rank_weight IS 'graphPageRank 风险权重';
COMMENT ON COLUMN srm_supplier.risk_relation_weight IS '关联风险穿透风险权重';
COMMENT ON COLUMN srm_supplier.risk_llm_weight IS 'LLM 风险权重';
COMMENT ON COLUMN srm_supplier.risk_level IS '风险等级：低风险 / 中风险 / 高风险';
COMMENT ON COLUMN srm_supplier.risk_llm_reason IS 'LLM 风险评分说明';
COMMENT ON COLUMN srm_supplier.risk_llm_fallback IS 'LLM 风险分是否使用规则兜底';
COMMENT ON COLUMN srm_supplier.risk_computed_at IS '风险评分计算时间';
COMMENT ON COLUMN srm_supplier.risk_expire_at IS '风险评分缓存失效时间';

CREATE INDEX IF NOT EXISTS idx_supplier_risk_level ON srm_supplier (risk_level);
CREATE INDEX IF NOT EXISTS idx_supplier_risk_expire_at ON srm_supplier (risk_expire_at);