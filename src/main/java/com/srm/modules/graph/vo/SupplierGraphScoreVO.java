package com.srm.modules.graph.vo;

import lombok.Data;

/**
 * 供应商图谱风险评分结果。
 *
 * <p>公式：HHI×权重 + graphPageRank×权重 + 关联风险穿透×权重 + LLM×权重，
 * 权重可通过配置调整。
 * 分数范围 0~1，{@code totalScore} 越高表示风险越高。</p>
 */
@Data
public class SupplierGraphScoreVO {

    /** 供应商ID */
    private Long supplierId;

    /** 供应商名称 */
    private String supplierName;

    /** 综合风险分（0~1，越高风险越高） */
    private Double totalScore;

    /** 供应商质量分（0~1，越高越好，等于 1 - totalScore） */
    private Double supplierScore;

    /** HHI 供应集中度风险分（0~1） */
    private Double hhiScore;

    /** graphPageRank 关系中心度风险分（0~1） */
    private Double pageRankScore;

    /** 关联风险穿透风险分（0~1） */
    private Double relationRiskScore;

    /** LLM 定性风险分（0~1） */
    private Double llmScore;

    /** HHI 权重 */
    private Double hhiWeight;

    /** graphPageRank 权重 */
    private Double pageRankWeight;

    /** 关联风险穿透权重 */
    private Double relationRiskWeight;

    /** LLM 权重 */
    private Double llmWeight;

    /** 风险等级：低风险 / 中风险 / 高风险 */
    private String riskLevel;

    /** LLM 评分说明 */
    private String llmReason;

    /** 是否使用了规则兜底分 */
    private Boolean llmFallback;

    /** 计算时间（epoch millis） */
    private Long computedAt;

    /** 缓存过期时间（epoch millis） */
    private Long expireAt;

    /** 本次评分来源：REDIS / POSTGRES / FORCED */
    private String cacheSource;
}
