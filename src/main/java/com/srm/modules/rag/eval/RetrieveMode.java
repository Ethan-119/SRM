package com.srm.modules.rag.eval;

import com.srm.modules.rag.pipeline.AbstractRetrievalPipeline;

/**
 * 混合检索的消融模式（Ablation Study，评测专用）。
 *
 * <p>什么是消融实验：在保持其它条件不变的前提下，逐层"关掉" RAG 链路中的某一环，
 * 通过指标对比把漏召回/指标下降归因到具体某一层（是向量召回没命中？合规过滤误杀？
 * 还是 rerank 排错序？），而不是笼统地说"效果不好"。</p>
 *
 * <p>主链路（见 {@link AbstractRetrievalPipeline#execute}）由三层组成：</p>
 * <pre>
 *   向量召回(pgvector Top-N)  →  Neo4j 合规过滤  →  rerank 交叉编码器精排  →  Top-K
 * </pre>
 *
 * <p>四种模式即对这三层的开/关组合，对照关系如下：</p>
 * <ul>
 *   <li>{@link #FULL}         —— 三层全开，完整链路，作为评测基线；</li>
 *   <li>{@link #NO_GRAPH}     —— 关掉 Neo4j 合规过滤，衡量该层的净收益/误杀；</li>
 *   <li>{@link #NO_RERANK}    —— 关掉 rerank 精排，衡量该层的排序增益；</li>
 *   <li>{@link #VECTOR_ONLY}  —— 只留向量召回，衡量混合检索相对纯向量的整体增益。</li>
 * </ul>
 */
public enum RetrieveMode {

    /**
     * 完整链路（基线）：向量召回 → Neo4j 合规过滤 → rerank 精排 → Top-K。
     * 三层全开，代表系统对外正式使用的检索策略，其余模式都是相对它做"减法"对照。
     */
    FULL,

    /**
     * 无图过滤：向量召回 → rerank 精排 → Top-K（跳过 Neo4j 合规过滤）。
     * 与 {@link #FULL} 对比：指标明显下降说明合规过滤有效；指标不变甚至提升
     * 说明过滤在误杀本应召回的相关文档。
     */
    NO_GRAPH,

    /**
     * 无重排：向量召回 → Neo4j 合规过滤 → 按向量相似度序截断 Top-K（跳过 rerank）。
     * 与 {@link #FULL} 对比：衡量交叉编码器 rerank 对排序质量（MRR/NDCG@K）的贡献；
     * 若两者接近，说明向量序本身已足够，rerank 可有可无。
     */
    NO_RERANK,

    /**
     * 纯向量：向量召回 → 按向量相似度序截断 Top-K（跳过 Neo4j 过滤与 rerank）。
     * 与 {@link #FULL} 对比：衡量"向量 + 图过滤 + 重排"这套混合检索相对纯向量的整体增益。
     */
    VECTOR_ONLY;

    /**
     * 从字符串解析消融模式。
     * 空串/null 或无法识别的取值统一回退为 {@link #FULL}（完整链路），
     * 保证接口不传 ablate 时按基线链路评测。
     */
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
