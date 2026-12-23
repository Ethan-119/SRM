package com.srm.modules.rag.service;

import com.srm.modules.rag.entity.RagRetrievalTraceEntity;
import com.srm.modules.rag.mapper.RagRetrievalTraceMapper;
import com.srm.modules.rag.vo.LayerHit;
import com.srm.modules.rag.vo.RagRetrievalResult;
import com.srm.modules.rag.vo.RetrievalTrace;
import com.srm.modules.rag.vo.VectorDocument;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class RagRetrievalTraceServiceTest {

    @Test
    void persistsAllIntermediateTraceFields() {
        RagRetrievalTraceMapper mapper = mock(RagRetrievalTraceMapper.class);
        RagRetrievalTraceService service = new RagRetrievalTraceService(mapper);

        RetrievalTrace trace = new RetrievalTrace();
        trace.setQueryIntent("PRICE_RECOMMENDATION");
        trace.setVectorRawHits(List.of(new LayerHit("doc-1", 0.91, 1)));
        trace.setEligibleSupplierCount(12);
        trace.setFilterDroppedDocIds(List.of("doc-2"));
        trace.setRiskCheckedSupplierIds(List.of(93L));
        trace.setRiskDroppedSupplierIds(List.of(187L));
        trace.setSupplierRiskScores(Map.of(93L, 0.2));
        trace.setRerankHits(List.of(new LayerHit("doc-1", 29.84, 1)));
        trace.setLayerLatencyMs(Map.of("vector", 120L, "graph", 35L, "rerank", 2L));
        RagRetrievalResult result = new RagRetrievalResult(
                List.of(new VectorDocument("doc-1", "content", "{}", 0.91)), trace);

        service.record("RAG_API", 9L, "EVAL-003", "FULL", "STM32最便宜的是哪家？", 5, result);

        ArgumentCaptor<RagRetrievalTraceEntity> captor = ArgumentCaptor.forClass(RagRetrievalTraceEntity.class);
        verify(mapper).insert(captor.capture());
        RagRetrievalTraceEntity entity = captor.getValue();
        assertThat(entity.getTraceId()).isNotBlank();
        assertThat(entity.getScene()).isEqualTo("RAG_API");
        assertThat(entity.getRefId()).isEqualTo(9L);
        assertThat(entity.getCaseId()).isEqualTo("EVAL-003");
        assertThat(entity.getQueryIntent()).isEqualTo("PRICE_RECOMMENDATION");
        assertThat(entity.getResultCount()).isEqualTo(1);
        assertThat(entity.getEligibleSupplierCount()).isEqualTo(12);
        assertThat(entity.getVectorRawHits()).contains("doc-1");
        assertThat(entity.getRiskDroppedSupplierIds()).contains("187");
        assertThat(entity.getFinalDocIds()).contains("doc-1");
        assertThat(entity.getLayerLatencyMs()).contains("vector");
    }

    @Test
    void auditFailureDoesNotBreakRetrievalResponse() {
        RagRetrievalTraceMapper mapper = mock(RagRetrievalTraceMapper.class);
        when(mapper.insert(any(RagRetrievalTraceEntity.class))).thenThrow(new RuntimeException("db down"));
        RagRetrievalTraceService service = new RagRetrievalTraceService(mapper);
        RagRetrievalResult result = new RagRetrievalResult(List.of(), new RetrievalTrace());

        assertThatCode(() -> service.record("RAG_API", null, null, "FULL", "query", 5, result))
                .doesNotThrowAnyException();
    }
}
