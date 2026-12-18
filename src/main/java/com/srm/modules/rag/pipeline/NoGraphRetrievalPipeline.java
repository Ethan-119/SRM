package com.srm.modules.rag.pipeline;

import com.srm.modules.graph.repository.GraphRepository;
import com.srm.modules.rag.service.RagDocumentService;
import com.srm.modules.rag.service.RerankService;
import org.springframework.stereotype.Component;

/**
 * 无图过滤（消融）：向量召回 → rerank 精排（跳过 Neo4j 合规过滤）。
 * 与 {@link FullRetrievalPipeline} 对比，衡量合规过滤的净收益 / 误杀。
 */
@Component
public class NoGraphRetrievalPipeline extends AbstractRetrievalPipeline {

    public NoGraphRetrievalPipeline(RagDocumentService ragDocumentService,
                                    GraphRepository graphRepository,
                                    RerankService rerankService) {
        super(ragDocumentService, graphRepository, rerankService);
    }

    @Override
    protected boolean isRerankEnabled() {
        return true;
    }
}
