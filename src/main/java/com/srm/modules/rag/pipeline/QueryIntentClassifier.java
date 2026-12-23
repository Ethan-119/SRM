package com.srm.modules.rag.pipeline;

import org.springframework.stereotype.Component;

import java.util.List;

/**
 * 轻量、确定性的查询意图分类器。
 *
 * <p>不调用 LLM，避免路由阶段增加 token 成本和不确定性。规则无法识别时回退为
 * {@link QueryIntent#GENERAL}。</p>
 */
@Component
public class QueryIntentClassifier {

    private static final List<String> PRICE_KEYWORDS = List.of(
            "最低", "最便宜", "便宜", "报价", "价格", "多少钱", "单价", "性价比", "推荐供应商");

    private static final List<String> CERT_KEYWORDS = List.of(
            "证书", "资质证书", "过期", "有效期");

    private static final List<String> PROFILE_KEYWORDS = List.of(
            "档案", "状态", "主营", "品类", "资质等级", "等级", "地址");

    public QueryIntent classify(String query) {
        if (query == null || query.isBlank()) {
            return QueryIntent.GENERAL;
        }
        if (containsAny(query, PRICE_KEYWORDS)) {
            return QueryIntent.PRICE_RECOMMENDATION;
        }
        if (containsAny(query, CERT_KEYWORDS)) {
            return QueryIntent.CERTIFICATE_AUDIT;
        }
        if (containsAny(query, PROFILE_KEYWORDS)) {
            return QueryIntent.SUPPLIER_PROFILE;
        }
        return QueryIntent.GENERAL;
    }

    /** 只有报价/推荐查询需要在 pgvector 召回前执行供应商状态与资质过滤。 */
    public boolean requiresEligibilityFilter(QueryIntent intent) {
        return intent == QueryIntent.PRICE_RECOMMENDATION;
    }

    /** 价格比较类问题使用结构化价格排序，不交给通用 rerank 决定最低价。 */
    public boolean requiresPriceRanking(QueryIntent intent) {
        return intent == QueryIntent.PRICE_RECOMMENDATION;
    }

    /** 证书/档案查询属于直接查询场景，不走 Agent 风险过滤；其余 RAG 查询在候选存在供应商时做风险分析。 */
    public boolean requiresRiskAnalysis(QueryIntent intent) {
        return intent == QueryIntent.PRICE_RECOMMENDATION || intent == QueryIntent.GENERAL;
    }

    private boolean containsAny(String query, List<String> keywords) {
        for (String keyword : keywords) {
            if (query.contains(keyword)) {
                return true;
            }
        }
        return false;
    }
}
