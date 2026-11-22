package com.srm.modules.rag.service;

/**
 * 混合检索的消融模式（评测用，定位"哪一层导致漏召回"）。
 */
public enum RetrieveMode {

    /** 完整链路：向量召回 → Neo4j 合规过滤 → rerank 精排。 */
    FULL,

    /** 跳过 Neo4j 过滤：向量召回 → rerank。 */
    NO_GRAPH,

    /** 跳过 rerank：向量召回 → Neo4j 过滤 → 按向量序截断。 */
    NO_RERANK,

    /** 只向量：向量召回 → 按向量序截断，不做过滤与重排。 */
    VECTOR_ONLY;

    /** 从字符串解析；空值或未知值回退为 {@link #FULL}。 */
    public static RetrieveMode from(String s) {
        if (s == null || s.isBlank()) {
            return FULL;
        }
        try {
            return valueOf(s.trim().toUpperCase());
        } catch (IllegalArgumentException e) {
            return FULL;
        }
    }
}
