package com.srm.modules.rag.entity;

import com.baomidou.mybatisplus.annotation.TableName;
import com.srm.common.BaseEntity;
import lombok.Data;
import lombok.EqualsAndHashCode;

/**
 * RAG 评测批次（一次批量评测的聚合结果）。
 */
@Data
@EqualsAndHashCode(callSuper = true)
@TableName("srm_rag_eval_run")
public class RagEvalRun extends BaseEntity {

    /** 批次号 */
    private String runNo;

    /** 数据集来源 */
    private String dataset;

    /** 评测 K 值 */
    private Integer topK;

    /**
     * 消融模式（对照实验，定位漏召回来自哪一层）：
     * FULL=完整链路基线 / NO_GRAPH=跳过 Neo4j 合规过滤 / NO_RERANK=跳过 rerank 精排 /
     * VECTOR_ONLY=纯向量。
     * 取值与解析逻辑见 {@link com.srm.modules.rag.service.RetrieveMode}，空值按 FULL 处理。
     */
    private String ablate;

    /** 状态: PENDING-排队中 RUNNING-执行中 COMPLETED-已完成 FAILED-失败 */
    private String status;

    /** 用例总数 */
    private Integer totalCases;

    private Double avgRecall;
    private Double avgPrecision;
    private Double mrr;
    private Double avgNdcg;
    private Double avgHitRate;
    private Double avgAccuracy;
    private Double avgFaithfulness;
    private Double refusalAccuracy;
    private Double emptyRecallRate;

    private Long latencyP50;
    private Long latencyP95;
    private Long latencyP99;
}
