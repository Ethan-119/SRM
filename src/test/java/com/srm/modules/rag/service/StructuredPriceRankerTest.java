package com.srm.modules.rag.service;

import com.srm.modules.rag.vo.VectorDocument;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

class StructuredPriceRankerTest {

    private final StructuredPriceRanker ranker = new StructuredPriceRanker();

    @Test
    void promotesCheapestSupplyDocumentAndKeepsSupplierProfile() {
        VectorDocument expensive = doc("supply-1-M1", "{\"docType\":\"supply\",\"supplierId\":1,\"materialId\":\"M1\",\"price\":20.0}", 0.95);
        VectorDocument supplier = doc("supplier-2", "{\"docType\":\"supplier\",\"supplierId\":2}", 0.90);
        VectorDocument cheapest = doc("supply-2-M1", "{\"docType\":\"supply\",\"supplierId\":2,\"materialId\":\"M1\",\"price\":10.0}", 0.85);
        VectorDocument otherMaterial = doc("supply-3-M2", "{\"docType\":\"supply\",\"supplierId\":3,\"materialId\":\"M2\",\"price\":5.0}", 0.80);

        List<VectorDocument> result = ranker.rank(List.of(expensive, supplier, cheapest, otherMaterial), 3);

        assertThat(result).extracting(VectorDocument::id)
                .containsExactly("supply-2-M1", "supplier-2", "supply-3-M2");
    }

    @Test
    void fallsBackToVectorOrderWhenPriceMetadataMissing() {
        VectorDocument first = new VectorDocument("a", "a", null, 0.9);
        VectorDocument second = new VectorDocument("b", "b", null, 0.8);

        assertThat(ranker.rank(List.of(first, second), 2)).containsExactly(first, second);
    }

    private VectorDocument doc(String id, String metadata, double similarity) {
        return new VectorDocument(id, id, metadata, similarity);
    }
}
