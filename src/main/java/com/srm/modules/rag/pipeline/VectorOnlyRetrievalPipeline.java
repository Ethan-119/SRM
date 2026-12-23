package com.srm.modules.rag.pipeline;

import com.srm.modules.rag.service.RagDocumentService;
import com.srm.modules.rag.service.RerankService;
import com.srm.modules.rag.service.StructuredPriceRanker;
import com.srm.modules.rag.service.SupplierEligibilityService;
import com.srm.modules.rag.service.SupplierRiskService;
import org.springframework.stereotype.Component;

/**
 * 纯向量（消融）：跳过前置合规过滤、Neo4j 风险分析和语义 rerank。
 */
@Component
public class VectorOnlyRetrievalPipeline extends AbstractRetrievalPipeline {

    public VectorOnlyRetrievalPipeline(RagDocumentService ragDocumentService,
                                       RerankService rerankService,
                                       QueryIntentClassifier queryIntentClassifier,
                                       SupplierEligibilityService supplierEligibilityService,
                                       SupplierRiskService supplierRiskService,
                                       StructuredPriceRanker structuredPriceRanker) {
        super(ragDocumentService, rerankService, queryIntentClassifier,
                supplierEligibilityService, supplierRiskService, structuredPriceRanker);
    }
}
