package com.srm.modules.rag.vo;

import java.util.List;

/**
 * 混合检索结果：最终 top-K 文档 + 分层 trace。
 */
public record RagRetrievalResult(List<VectorDocument> documents, RetrievalTrace trace) {
}
