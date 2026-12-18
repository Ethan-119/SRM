package com.srm.modules.rag.pipeline;

import com.srm.modules.graph.repository.GraphRepository;
import com.srm.modules.rag.service.RagDocumentService;
import com.srm.modules.rag.service.RerankService;
import org.springframework.stereotype.Component;

/**
 * 纯向量（消融）：向量召回 → 按向量相似度序截断（跳过 Neo4j 过滤与 rerank）。
 * 与 {@link FullRetrievalPipeline} 对比，衡量混合检索相对纯向量的整体增益。
 */
@Component
public class VectorOnlyRetrievalPipeline extends AbstractRetrievalPipeline {

    public VectorOnlyRetrievalPipeline(RagDocumentService ragDocumentService,
                                       GraphRepository graphRepository,
                                       RerankService rerankService) {
        super(ragDocumentService, graphRepository, rerankService);
    }
}
