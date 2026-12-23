package com.srm.modules.rag.pipeline;

import com.srm.modules.rag.service.RagDocumentService;
import com.srm.modules.rag.service.RerankService;
import com.srm.modules.rag.service.StructuredPriceRanker;
import com.srm.modules.rag.service.SupplierEligibilityService;
import com.srm.modules.rag.service.SupplierRiskService;
import org.springframework.stereotype.Component;

/**
 * 无精排（消融）：前置合规过滤 → pgvector → Neo4j 风险分析，跳过语义 rerank。
 */
@Component
public class NoRerankRetrievalPipeline extends AbstractRetrievalPipeline {

    public NoRerankRetrievalPipeline(RagDocumentService ragDocumentService,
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
    protected boolean isGraphEnabled() {
        return true;
    }

    @Override
    protected boolean isStructuredRankingEnabled() {
        return true;
    }
}
