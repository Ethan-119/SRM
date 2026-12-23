package com.srm.modules.agent.entity;

import com.baomidou.mybatisplus.annotation.IdType;
import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableName;
import lombok.Data;

import java.time.LocalDateTime;

/**
 * Agent 会话滚动摘要（PostgreSQL 长期保存）。
 */
@Data
@TableName("srm_agent_memory_summary")
public class AgentMemorySummary {

    @TableId(type = IdType.ASSIGN_ID)
    private Long id;

    private String sessionId;
    private Long userId;
    private String summary;
    private Long lastMessageId;
    private LocalDateTime createTime;
}
