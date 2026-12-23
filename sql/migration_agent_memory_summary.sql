-- Agent 会话滚动摘要表升级脚本
CREATE TABLE IF NOT EXISTS srm_agent_memory_summary (
    id              BIGINT        NOT NULL,
    session_id      VARCHAR(64)   NOT NULL,
    user_id         BIGINT,
    summary         TEXT          NOT NULL,
    last_message_id BIGINT        NOT NULL DEFAULT 0,
    create_time     TIMESTAMP     NOT NULL DEFAULT now(),
    CONSTRAINT pk_srm_agent_memory_summary PRIMARY KEY (id)
);
CREATE INDEX IF NOT EXISTS idx_agent_summary_session ON srm_agent_memory_summary (user_id, session_id, id DESC);
CREATE INDEX IF NOT EXISTS idx_agent_summary_last_message ON srm_agent_memory_summary (last_message_id);

COMMENT ON TABLE  srm_agent_memory_summary IS 'Agent 会话滚动摘要（PG 长期保存）';
COMMENT ON COLUMN srm_agent_memory_summary.id IS '主键 ID';
COMMENT ON COLUMN srm_agent_memory_summary.session_id IS '会话 ID';
COMMENT ON COLUMN srm_agent_memory_summary.user_id IS '所属用户 ID';
COMMENT ON COLUMN srm_agent_memory_summary.summary IS '滚动摘要内容';
COMMENT ON COLUMN srm_agent_memory_summary.last_message_id IS '摘要覆盖到的最后一条 PG 消息 ID';
COMMENT ON COLUMN srm_agent_memory_summary.create_time IS '创建时间';