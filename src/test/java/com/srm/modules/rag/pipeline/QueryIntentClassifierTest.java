package com.srm.modules.rag.pipeline;

import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

class QueryIntentClassifierTest {

    private final QueryIntentClassifier classifier = new QueryIntentClassifier();

    @Test
    void classifiesPriceRecommendationQueries() {
        QueryIntent intent = classifier.classify("STM32单片机最便宜的是哪家供应商？");
        assertThat(intent).isEqualTo(QueryIntent.PRICE_RECOMMENDATION);
        assertThat(classifier.requiresEligibilityFilter(intent)).isTrue();
        assertThat(classifier.requiresPriceRanking(intent)).isTrue();
        assertThat(classifier.requiresRiskAnalysis(intent)).isTrue();
    }

    @Test
    void classifiesCertificateAuditQueries() {
        QueryIntent intent = classifier.classify("重庆通威纺织有限公司的CE证书是否过期？");
        assertThat(intent).isEqualTo(QueryIntent.CERTIFICATE_AUDIT);
        assertThat(classifier.requiresEligibilityFilter(intent)).isFalse();
        assertThat(classifier.requiresRiskAnalysis(intent)).isFalse();
    }

    @Test
    void classifiesSupplierProfileQueries() {
        QueryIntent intent = classifier.classify("厦门先声汽车零部件有限公司主营什么品类？");
        assertThat(intent).isEqualTo(QueryIntent.SUPPLIER_PROFILE);
        assertThat(classifier.requiresEligibilityFilter(intent)).isFalse();
    }

    @Test
    void fallsBackToGeneral() {
        assertThat(classifier.classify("请介绍一下这个系统")).isEqualTo(QueryIntent.GENERAL);
    }
}
