package com.srm.modules.rag.eval.model;

/**
 * 评测任务消息（发送到 RabbitMQ 队列）。
 *
 * @param runId  评测批次 ID
 * @param topK   评测 K 值
 * @param ablate 消融模式（对照实验）：FULL=完整链路基线 / NO_GRAPH=跳过 Neo4j 合规过滤 /
 *               NO_RERANK=跳过 rerank 精排 / VECTOR_ONLY=纯向量；空值或非法值按 FULL 处理。
 *               解析逻辑见 {@link com.srm.modules.rag.service.RetrieveMode}。
 */
public record EvalTaskMessage(Long runId, int topK, String ablate) {
}
