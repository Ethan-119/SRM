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

    /** 消融模式：FULL / NO_GRAPH / NO_RERANK / VECTOR_ONLY */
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
