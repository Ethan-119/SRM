package com.srm.modules.rag.pipeline;

import com.srm.modules.graph.repository.GraphRepository;
import com.srm.modules.rag.service.RagDocumentService;
import com.srm.modules.rag.service.RerankService;
import org.springframework.stereotype.Component;

/**
 * 完整链路（基线）：向量召回 → Neo4j 合规过滤 → rerank 精排。
 * 生产检索即走此管道，其余模式都是相对它做「减法」对照。
 */
@Component
public class FullRetrievalPipeline extends AbstractRetrievalPipeline {

    public FullRetrievalPipeline(RagDocumentService ragDocumentService,
                                 GraphRepository graphRepository,
                                 RerankService rerankService) {
        super(ragDocumentService, graphRepository, rerankService);
    }

    @Override
    protected boolean isGraphEnabled() {
        return true;
    }

    @Override
    protected boolean isRerankEnabled() {
        return true;
    }
}
