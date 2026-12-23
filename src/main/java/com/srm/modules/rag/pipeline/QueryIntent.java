package com.srm.modules.rag.pipeline;

/**
 * RAG 检索查询意图。
 *
 * <p>用于决定是否执行合规前置过滤、是否调用 Neo4j 风险分析，以及最终采用
 * 结构化价格排序还是语义 rerank。</p>
 */
public enum QueryIntent {

    /** 报价、最低价、供应商推荐类查询 */
    PRICE_RECOMMENDATION,

    /** 供应商档案、状态、资质等级类查询 */
    SUPPLIER_PROFILE,

    /** 证书状态、有效期、过期审计类查询 */
    CERTIFICATE_AUDIT,

    /** 未识别出明确业务意图的通用语义查询 */
    GENERAL
}
