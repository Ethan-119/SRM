package com.srm.modules.rag.pipeline;

import com.srm.modules.rag.service.RagDocumentService;
import com.srm.modules.rag.service.RerankService;
import com.srm.modules.rag.service.StructuredPriceRanker;
import com.srm.modules.rag.service.SupplierEligibilityService;
import com.srm.modules.rag.service.SupplierRiskService;
import org.springframework.stereotype.Component;

/**
 * 无图风险分析（消融）：前置合规过滤 → pgvector → 结构化排序/rerank，跳过 Neo4j 风险阶段。
 */
@Component
public class NoGraphRetrievalPipeline extends AbstractRetrievalPipeline {

    public NoGraphRetrievalPipeline(RagDocumentService ragDocumentService,
                                    RerankService rerankService,
                                    QueryIntentClassifier queryIntentClassifier,
                                    SupplierEligibilityService supplierEligibilityService,
                                    SupplierRiskService supplierRiskService,
                                    StructuredPriceRanker structuredPriceRanker) {
        super(ragDocumentService, rerankService, queryIntentClassifier,
                supplierEligibilityService, supplierRiskService, structuredPriceRanker);
    }

    @Override
    protected boolean isEligibilityFilterEnabled() {
        return true;
    }

    @Override
    protected boolean isStructuredRankingEnabled() {
        return true;
    }

    @Override
    protected boolean isRerankEnabled() {
        return true;
    }
}
