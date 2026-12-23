-- RAG 检索中间态审计表升级脚本

CREATE TABLE IF NOT EXISTS srm_rag_retrieval_trace (
    id                      BIGINT        NOT NULL,
    trace_id                VARCHAR(64)   NOT NULL,
    scene                   VARCHAR(32)   NOT NULL,
    ref_id                  BIGINT,
    case_id                 VARCHAR(64),
    query_text              TEXT,
    query_intent            VARCHAR(32),
    retrieve_mode           VARCHAR(32),
    top_k                   INTEGER,
    result_count            INTEGER,
    vector_raw_hits         TEXT,
    eligible_supplier_count INTEGER,
    filter_dropped_doc_ids  TEXT,
    risk_checked_supplier_ids TEXT,
    risk_dropped_supplier_ids TEXT,
    supplier_risk_scores    TEXT,
    rerank_hits             TEXT,
    layer_latency_ms        TEXT,
    final_doc_ids           TEXT,
    create_time             TIMESTAMP     NOT NULL DEFAULT now(),
    CONSTRAINT pk_srm_rag_retrieval_trace PRIMARY KEY (id),
    CONSTRAINT uk_rag_retrieval_trace_id UNIQUE (trace_id)
);
CREATE INDEX IF NOT EXISTS idx_rag_trace_scene_time ON srm_rag_retrieval_trace (scene, create_time DESC);
CREATE INDEX IF NOT EXISTS idx_rag_trace_ref ON srm_rag_retrieval_trace (ref_id, case_id);
CREATE INDEX IF NOT EXISTS idx_rag_trace_intent ON srm_rag_retrieval_trace (query_intent);

COMMENT ON TABLE  srm_rag_retrieval_trace IS 'RAG 检索中间态审计（生产检索、Agent 工具、评测）';
COMMENT ON COLUMN srm_rag_retrieval_trace.trace_id IS '链路追踪 ID';
COMMENT ON COLUMN srm_rag_retrieval_trace.scene IS '场景: RAG_API / AGENT_TOOL / RAG_EVAL';
COMMENT ON COLUMN srm_rag_retrieval_trace.ref_id IS '关联业务 ID，如评测批次 ID';
COMMENT ON COLUMN srm_rag_retrieval_trace.case_id IS '评测用例 ID（评测场景可选）';
COMMENT ON COLUMN srm_rag_retrieval_trace.query_text IS '用户问题';
COMMENT ON COLUMN srm_rag_retrieval_trace.query_intent IS '识别出的查询意图';
COMMENT ON COLUMN srm_rag_retrieval_trace.retrieve_mode IS '检索模式';
COMMENT ON COLUMN srm_rag_retrieval_trace.top_k IS '请求 Top-K';
COMMENT ON COLUMN srm_rag_retrieval_trace.result_count IS '最终返回文档数量';
COMMENT ON COLUMN srm_rag_retrieval_trace.vector_raw_hits IS 'pgvector 原始命中（JSON）';
COMMENT ON COLUMN srm_rag_retrieval_trace.eligible_supplier_count IS '前置合规过滤可推荐供应商数量';
COMMENT ON COLUMN srm_rag_retrieval_trace.filter_dropped_doc_ids IS '风险阶段剔除的文档 ID（JSON）';
COMMENT ON COLUMN srm_rag_retrieval_trace.risk_checked_supplier_ids IS 'Neo4j 风险检查的供应商 ID（JSON）';
COMMENT ON COLUMN srm_rag_retrieval_trace.risk_dropped_supplier_ids IS 'Neo4j 风险阶段剔除的高风险供应商 ID（JSON）';
COMMENT ON COLUMN srm_rag_retrieval_trace.supplier_risk_scores IS '候选供应商风险分（JSON）';
COMMENT ON COLUMN srm_rag_retrieval_trace.rerank_hits IS '最终重排/结构化排序命中（JSON）';
COMMENT ON COLUMN srm_rag_retrieval_trace.layer_latency_ms IS '各层耗时（JSON）';
COMMENT ON COLUMN srm_rag_retrieval_trace.final_doc_ids IS '最终文档 ID 列表（JSON）';
COMMENT ON COLUMN srm_rag_retrieval_trace.create_time IS '创建时间';