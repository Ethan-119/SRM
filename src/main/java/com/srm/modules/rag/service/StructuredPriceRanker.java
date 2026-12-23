package com.srm.modules.rag.service;

import com.srm.modules.rag.vo.RagDocumentMetadata;
import com.srm.modules.rag.vo.VectorDocument;
import org.springframework.stereotype.Service;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;

/**
 * 价格类查询的结构化排序：在合规候选集中选出目标物料的最低价供应文档，
 * 避免通用 rerank 对同品类供应文档给出近似分数后把最低价文档挤出 Top-K。
 */
@Service
public class StructuredPriceRanker {

    public List<VectorDocument> rank(List<VectorDocument> candidates, int topK) {
        if (candidates == null || candidates.isEmpty() || topK <= 0) {
            return List.of();
        }
        List<VectorDocument> supplyDocs = candidates.stream()
                .filter(doc -> "supply".equals(RagDocumentMetadata.docType(doc)))
                .filter(doc -> RagDocumentMetadata.price(doc) != null)
                .toList();
        if (supplyDocs.isEmpty()) {
            return limit(candidates, topK);
        }

        String targetMaterialId = supplyDocs.stream()
                .map(RagDocumentMetadata::materialId)
                .filter(id -> id != null && !id.isBlank())
                .findFirst()
                .orElse(null);
        if (targetMaterialId == null) {
            return limit(candidates, topK);
        }

        VectorDocument cheapest = supplyDocs.stream()
                .filter(doc -> targetMaterialId.equals(RagDocumentMetadata.materialId(doc)))
                .min(Comparator
                        .comparing((VectorDocument doc) -> RagDocumentMetadata.price(doc))
                        .thenComparing(VectorDocument::similarity, Comparator.reverseOrder())
                        .thenComparing(VectorDocument::id))
                .orElse(null);
        if (cheapest == null) {
            return limit(candidates, topK);
        }

        List<VectorDocument> ranked = new ArrayList<>(candidates.size());
        ranked.add(cheapest);
        for (VectorDocument doc : candidates) {
            boolean targetMaterialSupply = "supply".equals(RagDocumentMetadata.docType(doc))
                    && targetMaterialId.equals(RagDocumentMetadata.materialId(doc));
            if (targetMaterialSupply) {
                continue; // 同物料只保留最低价供应文档，避免其余报价挤占上下文
            }
            ranked.add(doc);
        }
        return limit(ranked, topK);
    }

    private List<VectorDocument> limit(List<VectorDocument> docs, int topK) {
        if (docs.size() <= topK) {
            return docs;
        }
        return new ArrayList<>(docs.subList(0, topK));
    }
}
