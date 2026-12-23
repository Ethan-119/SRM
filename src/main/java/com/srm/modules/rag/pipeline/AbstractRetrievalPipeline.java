package com.srm.modules.rag.pipeline;

import com.srm.modules.rag.service.RagDocumentService;
import com.srm.modules.rag.service.RerankService;
import com.srm.modules.rag.service.StructuredPriceRanker;
import com.srm.modules.rag.service.SupplierEligibilityService;
import com.srm.modules.rag.service.SupplierRiskService;
import com.srm.modules.rag.vo.LayerHit;
import com.srm.modules.rag.vo.RagDocumentMetadata;
import com.srm.modules.rag.vo.RagRetrievalResult;
import com.srm.modules.rag.vo.RagSearchFilter;
import com.srm.modules.rag.vo.RetrievalTrace;
import com.srm.modules.rag.vo.VectorDocument;
import com.srm.modules.rag.vo.VectorHit;
import org.springframework.beans.factory.annotation.Value;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * RAG 检索管道模板。
 *
 * <p>统一主链路：查询意图识别 → 前置合规过滤（条件）→ pgvector 召回 →
 * Neo4j 隐性风险分析（条件）→ 结构化价格排序 / rerank → Top-K。</p>
 *
 * <p>状态和资质过滤在 PostgreSQL 规则层完成，Neo4j 不再重复做资质过滤，
 * 只负责候选供应商的隐性风险和多跳关系分析。</p>
 */
public abstract class AbstractRetrievalPipeline {

    @Value("${srm.pgvector.top-k:50}")
    protected int vectorTopK;

    protected final RagDocumentService ragDocumentService;
    protected final RerankService rerankService;
    protected final QueryIntentClassifier queryIntentClassifier;
    protected final SupplierEligibilityService supplierEligibilityService;
    protected final SupplierRiskService supplierRiskService;
    protected final StructuredPriceRanker structuredPriceRanker;

    protected AbstractRetrievalPipeline(RagDocumentService ragDocumentService,
                                        RerankService rerankService,
                                        QueryIntentClassifier queryIntentClassifier,
                                        SupplierEligibilityService supplierEligibilityService,
                                        SupplierRiskService supplierRiskService,
                                        StructuredPriceRanker structuredPriceRanker) {
        this.ragDocumentService = ragDocumentService;
        this.rerankService = rerankService;
        this.queryIntentClassifier = queryIntentClassifier;
        this.supplierEligibilityService = supplierEligibilityService;
        this.supplierRiskService = supplierRiskService;
        this.structuredPriceRanker = structuredPriceRanker;
    }


    /**
     * 评测入口：按钩子开关跑完整链路，返回最终文档 + 分层 trace。
     */
    public final RagRetrievalResult execute(String query, int topK) {
        RetrievalTrace trace = new RetrievalTrace();
        Map<String, Long> lat = new LinkedHashMap<>();
        QueryIntent intent = queryIntentClassifier.classify(query);
        trace.setQueryIntent(intent.name());

        // 1. 前置合规过滤 + pgvector 语义召回
        long t0 = System.nanoTime();
        RagSearchFilter searchFilter = buildSearchFilter(intent, trace);
        RagDocumentService.SearchResult searchResult = ragDocumentService.searchWithHits(query, vectorTopK, searchFilter);
        lat.put("vector", ms(t0));
        trace.setVectorRawHits(toLayerHits(searchResult.hits()));

        List<VectorDocument> candidates = searchResult.documents();
        if (candidates.isEmpty()) {
            trace.setLayerLatencyMs(lat);
            return new RagRetrievalResult(List.of(), trace);
        }

        // 2. Neo4j 隐性风险分析：只检查候选供应商，不再做资质/状态过滤
        List<VectorDocument> afterRisk = candidates;
        if (isGraphEnabled() && queryIntentClassifier.requiresRiskAnalysis(intent)) {
            long t1 = System.nanoTime();
            RiskFilterResult riskResult = applyRiskAnalysis(candidates);
            afterRisk = riskResult.documents();
            lat.put("graph", ms(t1));
            trace.setFilterDroppedDocIds(riskResult.droppedDocIds());

            trace.setRiskCheckedSupplierIds(riskResult.checkedSupplierIds());
            trace.setRiskDroppedSupplierIds(riskResult.droppedSupplierIds());
            trace.setSupplierRiskScores(riskResult.riskScores());
        } else {
            lat.put("graph", 0L);
        }

        if (afterRisk.isEmpty()) {
            trace.setLayerLatencyMs(lat);
            return new RagRetrievalResult(List.of(), trace);
        }

        // 3. 最终排序：价格类走结构化排序，其余语义查询按开关使用 rerank
        List<VectorDocument> finalDocs;
        if (isStructuredRankingEnabled() && queryIntentClassifier.requiresPriceRanking(intent)) {
            long t2 = System.nanoTime();
            finalDocs = structuredPriceRanker.rank(afterRisk, topK);
            lat.put("rerank", ms(t2));
            trace.setRerankHits(toLayerHitsFromDocs(finalDocs));
        } else if (isRerankEnabled()) {
            long t2 = System.nanoTime();
            finalDocs = rerankService.rerank(query, afterRisk, topK);
            lat.put("rerank", ms(t2));
            trace.setRerankHits(toLayerHitsFromDocs(finalDocs));
        } else {
            finalDocs = limit(afterRisk, topK);
            lat.put("rerank", 0L);
        }

        trace.setLayerLatencyMs(lat);
        return new RagRetrievalResult(finalDocs, trace);
    }

    // ==================== 钩子：子类覆写开启哪一层 ====================

    /** 是否启用 PostgreSQL 供应商状态/资质前置过滤。 */
    protected boolean isEligibilityFilterEnabled() {
        return false;
    }

    /** 是否启用 Neo4j 候选供应商隐性风险分析。 */
    protected boolean isGraphEnabled() {
        return false;
    }

    /** 是否启用价格类查询的结构化排序。 */
    protected boolean isStructuredRankingEnabled() {
        return false;
    }

    /** 是否启用语义 rerank（价格类查询始终走结构化排序）。 */
    protected boolean isRerankEnabled() {
        return false;
    }

    // ==================== 阶段实现 ====================

    private RagSearchFilter buildSearchFilter(QueryIntent intent, RetrievalTrace trace) {
        if (!isEligibilityFilterEnabled() || !queryIntentClassifier.requiresEligibilityFilter(intent)) {
            return RagSearchFilter.none();
        }
        Set<Long> eligibleSupplierIds = supplierEligibilityService.findEligibleSupplierIds();
        trace.setEligibleSupplierCount(eligibleSupplierIds.size());
        // 报价/推荐场景只需要供应关系与供应商档案，不召回证书文档
        return new RagSearchFilter(eligibleSupplierIds, Set.of("supply", "supplier"));
    }

    private RiskFilterResult applyRiskAnalysis(List<VectorDocument> candidates) {
        Map<String, Long> docSupplierIds = new LinkedHashMap<>();
        Set<Long> supplierIds = new LinkedHashSet<>();
        for (VectorDocument doc : candidates) {
            Long supplierId = RagDocumentMetadata.supplierId(doc);
            if (supplierId != null) {
                docSupplierIds.put(doc.id(), supplierId);
                supplierIds.add(supplierId);
            }
        }
        if (supplierIds.isEmpty()) {
            return new RiskFilterResult(candidates, List.of(), List.of(), List.of(), Map.of());
        }

        Map<Long, Double> scores = supplierRiskService.scoreSuppliers(supplierIds);
        Set<Long> highRiskSupplierIds = new LinkedHashSet<>();
        for (Long supplierId : supplierIds) {
            if (supplierRiskService.isHighRisk(scores.get(supplierId))) {
                highRiskSupplierIds.add(supplierId);
            }
        }

        List<VectorDocument> safeDocs = new ArrayList<>();
        List<String> droppedDocIds = new ArrayList<>();
        for (VectorDocument doc : candidates) {
            Long supplierId = docSupplierIds.get(doc.id());
            if (supplierId != null && highRiskSupplierIds.contains(supplierId)) {
                droppedDocIds.add(doc.id());
            } else {
                safeDocs.add(doc);
            }
        }
        return new RiskFilterResult(safeDocs, new ArrayList<>(supplierIds),
                new ArrayList<>(highRiskSupplierIds), droppedDocIds, scores);
    }

    // ==================== 辅助 ====================

    private List<LayerHit> toLayerHits(List<VectorHit> hits) {
        List<LayerHit> list = new ArrayList<>(hits.size());
        for (int i = 0; i < hits.size(); i++) {
            list.add(new LayerHit(hits.get(i).docId(), hits.get(i).similarity(), i + 1));
        }
        return list;
    }

    private List<LayerHit> toLayerHitsFromDocs(List<VectorDocument> docs) {
        List<LayerHit> list = new ArrayList<>(docs.size());
        for (int i = 0; i < docs.size(); i++) {
            VectorDocument d = docs.get(i);
            list.add(new LayerHit(d.id(), d.similarity(), i + 1));
        }
        return list;
    }

    private List<VectorDocument> limit(List<VectorDocument> docs, int topK) {
        if (docs.size() <= topK) {
            return docs;
        }
        return new ArrayList<>(docs.subList(0, topK));
    }

    private long ms(long startNano) {
        return (System.nanoTime() - startNano) / 1_000_000;
    }

    private record RiskFilterResult(List<VectorDocument> documents,
                                    List<Long> checkedSupplierIds,
                                    List<Long> droppedSupplierIds,
                                    List<String> droppedDocIds,
                                    Map<Long, Double> riskScores) {
    }
}
