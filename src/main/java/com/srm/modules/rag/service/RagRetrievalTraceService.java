package com.srm.modules.rag.service;

import cn.hutool.core.util.IdUtil;
import cn.hutool.json.JSONUtil;
import com.srm.modules.rag.entity.RagRetrievalTraceEntity;
import com.srm.modules.rag.mapper.RagRetrievalTraceMapper;
import com.srm.modules.rag.vo.RagRetrievalResult;
import com.srm.modules.rag.vo.RetrievalTrace;
import com.srm.modules.rag.vo.VectorDocument;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;

import java.util.List;

/**
 * 写入 RAG 检索中间态审计记录。
 *
 * <p>审计失败只记录告警，不影响主检索响应。</p>
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class RagRetrievalTraceService {

    public static final String SCENE_RAG_API = "RAG_API";
    public static final String SCENE_AGENT_TOOL = "AGENT_TOOL";
    public static final String SCENE_RAG_EVAL = "RAG_EVAL";

    private final RagRetrievalTraceMapper traceMapper;

    public void record(String scene,
                       Long refId,
                       String caseId,
                       String retrieveMode,
                       String query,
                       int topK,
                       RagRetrievalResult result) {
        if (result == null) {
            return;
        }
        String traceId = IdUtil.fastSimpleUUID();
        try {
            RetrievalTrace trace = result.trace();
            List<String> finalDocIds = result.documents() == null ? List.of()
                    : result.documents().stream().map(VectorDocument::id).toList();

            RagRetrievalTraceEntity entity = new RagRetrievalTraceEntity();
            entity.setTraceId(traceId);
            entity.setScene(scene);
            entity.setRefId(refId);
            entity.setCaseId(caseId);
            entity.setQueryText(query);
            entity.setRetrieveMode(retrieveMode);
            entity.setTopK(topK);
            entity.setResultCount(finalDocIds.size());
            entity.setFinalDocIds(json(finalDocIds));
            if (trace != null) {
                entity.setQueryIntent(trace.getQueryIntent());
                entity.setVectorRawHits(json(trace.getVectorRawHits()));
                entity.setEligibleSupplierCount(trace.getEligibleSupplierCount());
                entity.setFilterDroppedDocIds(json(trace.getFilterDroppedDocIds()));
                entity.setRiskCheckedSupplierIds(json(trace.getRiskCheckedSupplierIds()));
                entity.setRiskDroppedSupplierIds(json(trace.getRiskDroppedSupplierIds()));
                entity.setSupplierRiskScores(json(trace.getSupplierRiskScores()));
                entity.setRerankHits(json(trace.getRerankHits()));
                entity.setLayerLatencyMs(json(trace.getLayerLatencyMs()));
            }
            traceMapper.insert(entity);
        } catch (Exception e) {
            log.warn("[RagTrace] 写入检索中间态审计失败 traceId={}, scene={}: {}",
                    traceId, scene, e.getMessage());
        }
    }

    private String json(Object value) {
        return value == null ? null : JSONUtil.toJsonStr(value);
    }
}
