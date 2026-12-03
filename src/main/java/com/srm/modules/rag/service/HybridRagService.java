package com.srm.modules.rag.service;

import com.srm.modules.graph.repository.GraphRepository;
import com.srm.modules.rag.vo.LayerHit;
import com.srm.modules.rag.vo.RagRetrievalResult;
import com.srm.modules.rag.vo.RetrievalTrace;
import com.srm.modules.rag.vo.VectorDocument;
import com.srm.modules.rag.vo.VectorHit;
import lombok.RequiredArgsConstructor;
import org.neo4j.driver.Record;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;

import java.util.ArrayList;
import java.util.Collection;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * 混合检索 RAG：向量检索（pgvector）+ 结构化过滤（Neo4j）+ 交叉编码器重排序（qwen3.7-text-rerank）。
 *
 * 流程：
 * 1. 向量检索 Top-N（语义召回，放大候选池供 rerank 精排）
 * 2. 提取文档中提到的供应商名称
 * 3. Neo4j 结构化过滤：剔除提到「不合规供应商」的文档（仅保留已准入/合作中且无过期资质）
 * 4. rerank 模型对候选精排，返回 Top-K
 */
@Service
@RequiredArgsConstructor
public class HybridRagService {

    private final RagDocumentService ragDocumentService;
    private final GraphRepository graphRepository;
    private final RerankService rerankService;

    /** 向量召回候选数：放大到 50，供 rerank 精排选择 */
    @Value("${srm.pgvector.top-k:50}")
    private int vectorTopK;

    public List<VectorDocument> retrieve(String query, int topK) {
        return retrieveTraced(query, topK, RetrieveMode.FULL).documents();
    }

    /**
     * 带分层 trace 的混合检索；{@code mode} 控制消融，供评测归因。
     * <p>消融开关只影响三层中的后两层：Neo4j 合规过滤与 rerank 精排；
     * 向量召回始终执行，作为后续两层的候选池（见 {@link RetrieveMode} 各模式定义）。</p>
     * 返回最终 top-K 文档 + 各中间层原始输出与耗时。
     */
    public RagRetrievalResult retrieveTraced(String query, int topK, RetrieveMode mode) {
        RetrieveMode m = mode == null ? RetrieveMode.FULL : mode;
        RetrievalTrace trace = new RetrievalTrace();
        Map<String, Long> lat = new LinkedHashMap<>();

        // 1. 向量检索 Top-N
        long t0 = System.nanoTime();
        RagDocumentService.SearchResult searchResult = ragDocumentService.searchWithHits(query, vectorTopK);
        lat.put("vector", ms(t0));
        trace.setVectorRawHits(toLayerHits(searchResult.hits()));

        List<VectorDocument> candidates = searchResult.documents();
        if (candidates.isEmpty()) {
            trace.setLayerLatencyMs(lat);
            return new RagRetrievalResult(List.of(), trace);
        }

        // 2. Neo4j 结构化硬过滤（剔除提到不合规供应商的文档；过滤后为空则回退全部）
        List<VectorDocument> compliant = candidates;
        // 消融开关：NO_GRAPH / VECTOR_ONLY 跳过合规过滤，向量候选直接进入下一步
        boolean doGraph = m != RetrieveMode.NO_GRAPH && m != RetrieveMode.VECTOR_ONLY;
        if (doGraph) {
            long t1 = System.nanoTime();
            Set<String> mentionedNames = extractMentionedSupplierNames(candidates);
            List<String> invalidNames = new ArrayList<>();
            if (!mentionedNames.isEmpty()) {
                Set<String> validNames = filterValidActiveSuppliers(mentionedNames);
                Set<String> invalidSet = new HashSet<>(mentionedNames);
                invalidSet.removeAll(validNames);
                List<VectorDocument> filtered = candidates.stream()
                        .filter(d -> !containsAny(d.content(), invalidSet))
                        .toList();
                if (!filtered.isEmpty()) {
                    compliant = filtered;
                }
                invalidNames.addAll(invalidSet);
            }
            lat.put("graph", ms(t1));
            trace.setFilterInvalidNames(invalidNames);
            trace.setFilterDroppedDocIds(droppedIds(candidates, compliant));
        } else {
            lat.put("graph", 0L);
        }

        // 3. 交叉编码器重排序（可跳过）
        List<VectorDocument> finalDocs;
        // 消融开关：NO_RERANK / VECTOR_ONLY 跳过精排，直接按向量相似度序截断 Top-K
        boolean doRerank = m != RetrieveMode.NO_RERANK && m != RetrieveMode.VECTOR_ONLY;
        if (doRerank) {
            long t2 = System.nanoTime();
            finalDocs = rerankService.rerank(query, compliant, topK);
            lat.put("rerank", ms(t2));
            trace.setRerankHits(toLayerHitsFromDocs(finalDocs));
        } else {
            finalDocs = limit(compliant, topK);
            lat.put("rerank", 0L);
        }

        trace.setLayerLatencyMs(lat);
        return new RagRetrievalResult(finalDocs, trace);
    }

    private List<LayerHit> toLayerHits(List<VectorHit> hits) {
        List<LayerHit> list = new ArrayList<>(hits.size());
        for (int i = 0; i < hits.size(); i++) {
            list.add(new LayerHit(hits.get(i).docId(), hits.get(i).similarity(), i + 1));
        }
        return list;
    }

    private List<LayerHit> toLayerHitsFromDocs(List<VectorDocument> docs) {
        List<LayerHit> list = new ArrayList<>(docs.size());
        for (int i = 0; i < docs.size(); i++) {
            VectorDocument d = docs.get(i);
            list.add(new LayerHit(d.id(), d.similarity(), i + 1));
        }
        return list;
    }

    private List<String> droppedIds(List<VectorDocument> before, List<VectorDocument> after) {
        Set<String> afterIds = new HashSet<>();
        for (VectorDocument d : after) {
            afterIds.add(d.id());
        }
        List<String> dropped = new ArrayList<>();
        for (VectorDocument d : before) {
            if (!afterIds.contains(d.id())) {
                dropped.add(d.id());
            }
        }
        return dropped;
    }

    private List<VectorDocument> limit(List<VectorDocument> docs, int topK) {
        if (docs.size() <= topK) {
            return docs;
        }
        return new ArrayList<>(docs.subList(0, topK));
    }

    private long ms(long startNano) {
        return (System.nanoTime() - startNano) / 1_000_000;
    }

    /** 提取文档内容中出现的所有供应商名称。 */
    private Set<String> extractMentionedSupplierNames(List<VectorDocument> docs) {
        List<Record> records = graphRepository.query("MATCH (s:Supplier) RETURN s.name AS name");
        Set<String> mentioned = new HashSet<>();
        for (Record record : records) {
            String name = record.get("name").asString();
            for (VectorDocument doc : docs) {
                if (doc.content() != null && doc.content().contains(name)) {
                    mentioned.add(name);
                    break;
                }
            }
        }
        return mentioned;
    }

    /** 只保留「已准入 / 合作中」且无过期资质的供应商。 */
    private Set<String> filterValidActiveSuppliers(Set<String> names) {
        String cypher = """
                MATCH (s:Supplier)
                WHERE s.name IN $names AND s.status IN ['已准入', '合作中']
                OPTIONAL MATCH (s)-[:CERTIFIED_WITH]->(c:Cert)
                WITH s, collect(c.status) AS certStatuses
                WHERE none(st IN certStatuses WHERE st = '过期')
                RETURN s.name AS name
                """;
        List<Record> records = graphRepository.query(cypher, Map.of("names", new ArrayList<>(names)));
        Set<String> valid = new HashSet<>();
        for (Record record : records) {
            valid.add(record.get("name").asString());
        }
        return valid;
    }

    private boolean containsAny(String content, Collection<String> names) {
        if (content == null || names.isEmpty()) {
            return false;
        }
        for (String name : names) {
            if (content.contains(name)) {
                return true;
            }
        }
        return false;
    }
}
