package com.srm.modules.rag.vo;

import lombok.Data;

import java.util.List;
import java.util.Map;

/**
 * 一次混合检索的分层 trace：记录各中间层的原始输出，用于评测归因（定位"错在哪一层"）。
 */
@Data
public class RetrievalTrace {

    /** pgvector 原始 top-N 命中（docId + 余弦相似度 + 排名，未做任何过滤/重排）。 */
    private List<LayerHit> vectorRawHits;

    /** Neo4j 合规过滤剔除的文档 ID。 */
    private List<String> filterDroppedDocIds;

    /** 触发剔除的"不合规供应商名"。 */
    private List<String> filterInvalidNames;

    /** rerank 精排后的命中（docId + 分数 + 排名）；跳过 rerank 的消融模式下为空。 */
    private List<LayerHit> rerankHits;

    /** 各层耗时（毫秒）：vector / graph / rerank。 */
    private Map<String, Long> layerLatencyMs;
}
