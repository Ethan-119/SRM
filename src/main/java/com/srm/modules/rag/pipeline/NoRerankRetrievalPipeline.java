package com.srm.modules.rag.pipeline;

import com.srm.modules.graph.repository.GraphRepository;
import com.srm.modules.rag.service.RagDocumentService;
import com.srm.modules.rag.service.RerankService;
import org.springframework.stereotype.Component;

/**
 * 无精排（消融）：向量召回 → Neo4j 合规过滤 → 按向量相似度序截断（跳过 rerank）。
 * 与 {@link FullRetrievalPipeline} 对比，衡量交叉编码器 rerank 对排序质量的贡献。
 */
@Component
public class NoRerankRetrievalPipeline extends AbstractRetrievalPipeline {

    public NoRerankRetrievalPipeline(RagDocumentService ragDocumentService,
                                     GraphRepository graphRepository,
                                     RerankService rerankService) {
        super(ragDocumentService, graphRepository, rerankService);
    }

    @Override
    protected boolean isGraphEnabled() {
        return true;
    }
}
