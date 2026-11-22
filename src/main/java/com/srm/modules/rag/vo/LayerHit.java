package com.srm.modules.rag.vo;

import lombok.AllArgsConstructor;
import lombok.Data;
import lombok.NoArgsConstructor;

/**
 * 检索某一层（向量召回 / rerank）命中的单个文档。
 *
 * @param docId 文档 ID
 * @param score 该层分数（向量层为余弦相似度，rerank 层为相关性分数，均 0~1）
 * @param rank  该层内的排名（从 1 开始）
 */
@Data
@NoArgsConstructor
@AllArgsConstructor
public class LayerHit {
    private String docId;
    private double score;
    private int rank;
}
