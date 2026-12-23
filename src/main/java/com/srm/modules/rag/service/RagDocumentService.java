package com.srm.modules.rag.service;

import cn.hutool.json.JSONUtil;
import com.srm.modules.rag.entity.RagDocument;
import com.srm.modules.rag.mapper.RagDocumentMapper;
import com.srm.modules.rag.pipeline.AbstractRetrievalPipeline;
import com.srm.modules.rag.vo.RagSearchFilter;
import com.srm.modules.rag.vo.VectorDocument;
import com.srm.modules.rag.vo.VectorHit;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.function.Function;
import java.util.stream.Collectors;

/**
 * RAG 文档编排服务：文档主数据（rag_document）+ 向量索引（pgvector）。
 */
@Service
@RequiredArgsConstructor
public class RagDocumentService {

    private final RagDocumentMapper ragDocumentMapper;
    private final PgVectorStoreService pgVectorStoreService;

    /** 写入/更新：先落主数据，再写向量索引。 */
    public void add(String id, String title, String content, String source, Map<String, Object> metadata) {
        RagDocument doc = new RagDocument();
        doc.setId(id);
        doc.setTitle(title);
        doc.setContent(content);
        doc.setSource(source);
        doc.setMetadata(metadata == null ? null : JSONUtil.toJsonStr(metadata));

        if (ragDocumentMapper.selectById(id) != null) {
            ragDocumentMapper.updateById(doc);
        } else {
            ragDocumentMapper.insert(doc);
        }
        pgVectorStoreService.saveVector(id, content);
    }

    /** 删除文档主数据和向量索引。 */
    public void delete(String id) {
        if (id == null || id.isBlank()) {
            return;
        }
        pgVectorStoreService.deleteVector(id);
        ragDocumentMapper.deleteById(id);
    }

    /**
     * 语义检索（带原始命中）：同时返回正文文档与 pgvector 原始命中（docId + 相似度），
     * 供 {@link AbstractRetrievalPipeline} 做分层 trace。
     */
    public SearchResult searchWithHits(String query, int topK, RagSearchFilter filter) {
        List<VectorHit> hits = pgVectorStoreService.search(query, topK, filter);
        if (hits.isEmpty()) {
            return new SearchResult(List.of(), List.of());
        }
        List<String> ids = hits.stream().map(VectorHit::docId).toList();
        Map<String, RagDocument> docMap = ragDocumentMapper.selectBatchIds(ids).stream()
                .collect(Collectors.toMap(RagDocument::getId, Function.identity()));

        List<VectorDocument> result = new ArrayList<>();
        for (VectorHit hit : hits) {
            RagDocument doc = docMap.get(hit.docId());
            if (doc == null) {
                continue; // 向量残留但主数据已删
            }
            result.add(new VectorDocument(doc.getId(), doc.getContent(), doc.getMetadata(), hit.similarity()));
        }
        return new SearchResult(result, hits);
    }

    /** 语义检索结果：正文文档 + 原始向量命中。 */
    public record SearchResult(List<VectorDocument> documents, List<VectorHit> hits) {
    }
}
