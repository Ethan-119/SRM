package com.srm.modules.rag.pipeline;

import com.srm.modules.rag.service.RagDocumentService;
import com.srm.modules.rag.service.RerankService;
import com.srm.modules.rag.service.StructuredPriceRanker;
import com.srm.modules.rag.service.SupplierEligibilityService;
import com.srm.modules.rag.service.SupplierRiskService;
import com.srm.modules.rag.vo.RagRetrievalResult;
import com.srm.modules.rag.vo.RagSearchFilter;
import com.srm.modules.rag.vo.VectorDocument;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.test.util.ReflectionTestUtils;

import java.util.List;
import java.util.Map;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

class FullRetrievalPipelineTest {

    private RagDocumentService ragDocumentService;
    private RerankService rerankService;
    private SupplierEligibilityService eligibilityService;
    private SupplierRiskService riskService;
    private FullRetrievalPipeline pipeline;

    @BeforeEach
    void setUp() {
        ragDocumentService = mock(RagDocumentService.class);
        rerankService = mock(RerankService.class);
        eligibilityService = mock(SupplierEligibilityService.class);
        riskService = mock(SupplierRiskService.class);
        pipeline = new FullRetrievalPipeline(
                ragDocumentService,
                rerankService,
                new QueryIntentClassifier(),
                eligibilityService,
                riskService,
                new StructuredPriceRanker());
        ReflectionTestUtils.setField(pipeline, "vectorTopK", 50);
    }

    @Test
    void priceQueryUsesEligibilityFilterAndStructuredRankingInsteadOfRerank() {
        String query = "STM32单片机最便宜的是哪家供应商？";
        VectorDocument expensive = doc("supply-54-MAT-ELEC-MCU",
                "{\"docType\":\"supply\",\"supplierId\":54,\"materialId\":\"MAT-ELEC-MCU\",\"price\":31.33}", 0.95);
        VectorDocument cheapest = doc("supply-93-MAT-ELEC-MCU",
                "{\"docType\":\"supply\",\"supplierId\":93,\"materialId\":\"MAT-ELEC-MCU\",\"price\":29.84}", 0.85);
        VectorDocument supplier = doc("supplier-93",
                "{\"docType\":\"supplier\",\"supplierId\":93}", 0.80);

        when(eligibilityService.findEligibleSupplierIds()).thenReturn(Set.of(93L));
        when(ragDocumentService.searchWithHits(eq(query), eq(50), any(RagSearchFilter.class)))
                .thenReturn(new RagDocumentService.SearchResult(List.of(expensive, supplier, cheapest), List.of()));
        when(riskService.scoreSuppliers(any())).thenReturn(Map.of(93L, 0.2));
        when(riskService.isHighRisk(0.2)).thenReturn(false);

        RagRetrievalResult result = pipeline.execute(query, 5);

        ArgumentCaptor<RagSearchFilter> filterCaptor = ArgumentCaptor.forClass(RagSearchFilter.class);
        verify(ragDocumentService).searchWithHits(eq(query), eq(50), filterCaptor.capture());
        assertThat(filterCaptor.getValue().allowedSupplierIds()).containsExactly(93L);
        assertThat(filterCaptor.getValue().allowedDocTypes()).containsExactlyInAnyOrder("supply", "supplier");
        assertThat(result.documents()).extracting(VectorDocument::id)
                .containsExactly("supply-93-MAT-ELEC-MCU", "supplier-93");
        verify(rerankService, never()).rerank(anyString(), anyList(), anyInt());
    }

    @Test
    void highRiskSupplierIsDroppedBeforeFinalRanking() {
        String query = "STM32单片机最便宜的是哪家供应商？";
        VectorDocument cheapest = doc("supply-93-MAT-ELEC-MCU",
                "{\"docType\":\"supply\",\"supplierId\":93,\"materialId\":\"MAT-ELEC-MCU\",\"price\":29.84}", 0.85);

        when(eligibilityService.findEligibleSupplierIds()).thenReturn(Set.of(93L));
        when(ragDocumentService.searchWithHits(eq(query), eq(50), any(RagSearchFilter.class)))
                .thenReturn(new RagDocumentService.SearchResult(List.of(cheapest), List.of()));
        when(riskService.scoreSuppliers(any())).thenReturn(Map.of(93L, 0.9));
        when(riskService.isHighRisk(0.9)).thenReturn(true);

        RagRetrievalResult result = pipeline.execute(query, 5);

        assertThat(result.documents()).isEmpty();
        assertThat(result.trace().getRiskDroppedSupplierIds()).containsExactly(93L);
    }

    @Test
    void certificateAuditSkipsEligibilityAndRiskButCanUseRerank() {
        String query = "重庆通威纺织有限公司的CE证书是否过期？";
        VectorDocument cert = doc("cert-CE-7129",
                "{\"docType\":\"cert\",\"supplierId\":194,\"certStatus\":\"过期\"}", 0.91);
        when(ragDocumentService.searchWithHits(eq(query), eq(50), any(RagSearchFilter.class)))
                .thenReturn(new RagDocumentService.SearchResult(List.of(cert), List.of()));
        when(rerankService.rerank(eq(query), anyList(), eq(5))).thenReturn(List.of(cert));

        RagRetrievalResult result = pipeline.execute(query, 5);

        assertThat(result.documents()).containsExactly(cert);
        verifyNoInteractions(eligibilityService, riskService);
        verify(rerankService).rerank(eq(query), anyList(), eq(5));
    }

    private VectorDocument doc(String id, String metadata, double similarity) {
        return new VectorDocument(id, id, metadata, similarity);
    }
}
