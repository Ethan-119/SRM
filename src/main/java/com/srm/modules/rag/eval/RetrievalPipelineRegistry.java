package com.srm.modules.rag.eval;

import com.srm.modules.rag.pipeline.AbstractRetrievalPipeline;
import com.srm.modules.rag.pipeline.FullRetrievalPipeline;
import com.srm.modules.rag.pipeline.NoGraphRetrievalPipeline;
import com.srm.modules.rag.pipeline.NoRerankRetrievalPipeline;
import com.srm.modules.rag.pipeline.VectorOnlyRetrievalPipeline;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Component;

/**
 * 消融模式 → 检索管道路由。把 {@link RetrieveMode} 映射到对应的管道子类。
 * 新增一个消融模式只需：加枚举值 + 加一个管道子类 + 在这里补一个 case。
 */
@Component
@RequiredArgsConstructor
public class RetrievalPipelineRegistry {

    private final FullRetrievalPipeline fullRetrievalPipeline;
    private final NoGraphRetrievalPipeline noGraphRetrievalPipeline;
    private final NoRerankRetrievalPipeline noRerankRetrievalPipeline;
    private final VectorOnlyRetrievalPipeline vectorOnlyRetrievalPipeline;

    public AbstractRetrievalPipeline get(RetrieveMode mode) {
        RetrieveMode m = mode == null ? RetrieveMode.FULL : mode;
        return switch (m) {
            case FULL -> fullRetrievalPipeline;
            case NO_GRAPH -> noGraphRetrievalPipeline;
            case NO_RERANK -> noRerankRetrievalPipeline;
            case VECTOR_ONLY -> vectorOnlyRetrievalPipeline;
        };
    }
}
