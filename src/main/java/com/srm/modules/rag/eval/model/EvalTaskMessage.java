package com.srm.modules.rag.eval.model;

/**
 * 评测任务消息（发送到 RabbitMQ 队列）。
 *
 * @param runId  评测批次 ID
 * @param topK   评测 K 值
 * @param ablate 消融模式（FULL / NO_GRAPH / NO_RERANK / VECTOR_ONLY，空即 FULL）
 */
public record EvalTaskMessage(Long runId, int topK, String ablate) {
}
