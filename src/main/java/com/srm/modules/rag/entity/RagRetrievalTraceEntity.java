package com.srm.modules.rag.entity;

import com.baomidou.mybatisplus.annotation.IdType;
import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableName;
import lombok.Data;

import java.time.LocalDateTime;

/**
 * RAG 检索中间态审计记录。
 */
@Data
@TableName("srm_rag_retrieval_trace")
public class RagRetrievalTraceEntity {

    @TableId(type = IdType.ASSIGN_ID)
    private Long id;

    /** 链路追踪 ID */
    private String traceId;

    /** 场景: RAG_API / AGENT_TOOL / RAG_EVAL */
    private String scene;

    /** 关联业务 ID（如评测批次 ID） */
    private Long refId;

    /** 评测用例 ID */
    private String caseId;

    /** 用户问题 */
    private String queryText;

    /** 查询意图 */
    private String queryIntent;

    /** 检索模式 */
    private String retrieveMode;

    /** 请求 Top-K */
    private Integer topK;

    /** 最终返回文档数量 */
    private Integer resultCount;

    /** pgvector 原始命中（JSON） */
    private String vectorRawHits;

    /** 前置合规过滤可推荐供应商数量 */
    private Integer eligibleSupplierCount;

    /** 风险阶段剔除的文档 ID（JSON） */
    private String filterDroppedDocIds;

    /** Neo4j 风险检查的供应商 ID（JSON） */
    private String riskCheckedSupplierIds;

    /** Neo4j 风险阶段剔除的高风险供应商 ID（JSON） */
    private String riskDroppedSupplierIds;

    /** 候选供应商风险分（JSON） */
    private String supplierRiskScores;

    /** 最终重排/结构化排序命中（JSON） */
    private String rerankHits;

    /** 各层耗时（JSON） */
    private String layerLatencyMs;

    /** 最终文档 ID 列表（JSON） */
    private String finalDocIds;

    /** 创建时间 */
    private LocalDateTime createTime;
}
