package com.srm.modules.rag.pipeline;

import com.srm.modules.graph.repository.GraphRepository;
import com.srm.modules.rag.service.RagDocumentService;
import com.srm.modules.rag.service.RerankService;
import com.srm.modules.rag.vo.LayerHit;
import com.srm.modules.rag.vo.RagRetrievalResult;
import com.srm.modules.rag.vo.RetrievalTrace;
import com.srm.modules.rag.vo.VectorDocument;
import com.srm.modules.rag.vo.VectorHit;
import org.neo4j.driver.Record;
import org.springframework.beans.factory.annotation.Value;

import java.util.ArrayList;
import java.util.Collection;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * 混合检索管道模板（Template Method）。
 *
 * <p>骨架固定为三层：向量召回 → Neo4j 合规过滤 → rerank 精排；
 * 其中向量召回是所有模式都执行的「不变步骤」，图过滤与精排是两个「钩子步骤」，
 * 由子类覆写 {@link #isGraphEnabled()} / {@link #isRerankEnabled()} 决定是否开启。</p>
 *
 * <p>真实实现（{@link #applyGraphFilter} / {@link #applyRerank}）放在基类共享，
 * 因为「图过滤」被 FULL 与 NO_RERANK 共用、「精排」被 FULL 与 NO_GRAPH 共用，
 * 下沉到子类会重复。分层 trace 的组装也统一收口在 {@link #execute}，子类不接触 trace。</p>
 */
public abstract class AbstractRetrievalPipeline {

    @Value("${srm.pgvector.top-k:50}")
    protected int vectorTopK;

    protected final RagDocumentService ragDocumentService;
    protected final GraphRepository graphRepository;
    protected final RerankService rerankService;

    protected AbstractRetrievalPipeline(RagDocumentService ragDocumentService,
                                        GraphRepository graphRepository,
                                        RerankService rerankService) {
        this.ragDocumentService = ragDocumentService;
        this.graphRepository = graphRepository;
        this.rerankService = rerankService;
    }

    /** 生产入口：只取最终 top-K 文档，不关心分层 trace。 */
    public final List<VectorDocument> retrieve(String query, int topK) {
        return execute(query, topK).documents();
    }

    /**
     * 评测入口（骨架）：按钩子开关跑完整链路，返回最终文档 + 分层 trace。
     * 各层耗时与中间输出都在此统一记录，用于评测归因（定位错在哪一层）。
     */
    public final RagRetrievalResult execute(String query, int topK) {
        RetrievalTrace trace = new RetrievalTrace();
        Map<String, Long> lat = new LinkedHashMap<>();

        // 1. 向量召回（不变步骤，所有模式都执行）
        long t0 = System.nanoTime();
        RagDocumentService.SearchResult searchResult = ragDocumentService.searchWithHits(query, vectorTopK);
        lat.put("vector", ms(t0));
        trace.setVectorRawHits(toLayerHits(searchResult.hits()));

        List<VectorDocument> candidates = searchResult.documents();
        if (candidates.isEmpty()) {
            trace.setLayerLatencyMs(lat);
            return new RagRetrievalResult(List.of(), trace);
        }

        // 2. Neo4j 合规过滤（钩子步骤）
        List<VectorDocument> compliant = candidates;
        if (isGraphEnabled()) {
            long t1 = System.nanoTime();
            GraphFilterResult g = applyGraphFilter(candidates);
            compliant = g.documents();
            lat.put("graph", ms(t1));
            trace.setFilterInvalidNames(g.invalidNames());
            trace.setFilterDroppedDocIds(g.droppedDocIds());
        } else {
            lat.put("graph", 0L);
        }

        // 3. rerank 精排（钩子步骤）
        List<VectorDocument> finalDocs;
        if (isRerankEnabled()) {
            long t2 = System.nanoTime();
            finalDocs = applyRerank(query, compliant, topK);
            lat.put("rerank", ms(t2));
            trace.setRerankHits(toLayerHitsFromDocs(finalDocs));
        } else {
            finalDocs = limit(compliant, topK);
            lat.put("rerank", 0L);
        }

        trace.setLayerLatencyMs(lat);
        return new RagRetrievalResult(finalDocs, trace);
    }

    // ==================== 钩子：子类覆写开启哪层 ====================

    /** 是否开启 Neo4j 合规过滤。默认关，由子类覆写。 */
    protected boolean isGraphEnabled() {
        return false;
    }

    /** 是否开启 rerank 精排。默认关，由子类覆写。 */
    protected boolean isRerankEnabled() {
        return false;
    }

    // ==================== 真实实现（共享） ====================

    /** Neo4j 合规过滤：剔除提到「不合规供应商」的文档；过滤后为空则回退全部。 */
    protected GraphFilterResult applyGraphFilter(List<VectorDocument> candidates) {
        Set<String> mentionedNames = extractMentionedSupplierNames(candidates);
        List<String> invalidNames = new ArrayList<>();
        List<VectorDocument> compliant = candidates;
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
        return new GraphFilterResult(compliant, droppedIds(candidates, compliant), invalidNames);
    }

    /** 交叉编码器精排。 */
    protected List<VectorDocument> applyRerank(String query, List<VectorDocument> candidates, int topK) {
        return rerankService.rerank(query, candidates, topK);
    }

    // ==================== 辅助 ====================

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

    /** 图过滤结果：过滤后文档 + 被剔除的文档 ID + 触发剔除的不合规供应商名。 */
    public record GraphFilterResult(List<VectorDocument> documents,
                                    List<String> droppedDocIds,
                                    List<String> invalidNames) {
    }
}
