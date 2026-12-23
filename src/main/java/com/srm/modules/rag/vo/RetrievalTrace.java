package com.srm.modules.rag.vo;

import lombok.Data;

import java.util.List;
import java.util.Map;

/**
 * 一次检索的分层 trace：记录各阶段中间输出，用于评测归因。
 */
@Data
public class RetrievalTrace {

    /** 查询意图 */
    private String queryIntent;

    /** pgvector 原始 top-N 命中（docId + 余弦相似度 + 排名，未做任何过滤/重排）。 */
    private List<LayerHit> vectorRawHits;

    /** 合规前置过滤可推荐供应商数量。 */
    private Integer eligibleSupplierCount;

    /** 风险过滤剔除的文档 ID（兼容原有字段）。 */
    private List<String> filterDroppedDocIds;


    /** Neo4j 风险分析检查的供应商 ID。 */
    private List<Long> riskCheckedSupplierIds;

    /** Neo4j 风险分析剔除的高风险供应商 ID。 */
    private List<Long> riskDroppedSupplierIds;

    /** 候选供应商风险分（0~1，越高风险越高）。 */
    private Map<Long, Double> supplierRiskScores;

    /** 最终排序后的命中（rerank 分或结构化排序后的相似度）；跳过时为空。 */
    private List<LayerHit> rerankHits;

    /** 各层耗时（毫秒）：vector / graph / rerank。 */
    private Map<String, Long> layerLatencyMs;
}
