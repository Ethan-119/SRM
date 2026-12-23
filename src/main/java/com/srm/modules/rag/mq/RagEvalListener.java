package com.srm.modules.rag.mq;

import com.srm.config.RabbitMqConfig;
import com.srm.modules.rag.eval.RagEvalRunner;
import com.srm.modules.rag.eval.RetrieveMode;
import com.srm.modules.rag.eval.model.EvalReport;
import com.srm.modules.rag.service.RagEvalService;
import com.srm.modules.rag.service.RagEvalStoreService;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.amqp.rabbit.annotation.RabbitListener;
import org.springframework.stereotype.Component;

/**
 * RAG 评测消费者：从 RabbitMQ 消费评测任务，后台异步执行并回写结果。
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class RagEvalListener {

    private final RagEvalService ragEvalService;
    private final RagEvalRunner ragEvalRunner;
    private final RagEvalStoreService ragEvalStoreService;

    @RabbitListener(queues = RabbitMqConfig.RAG_EVAL_QUEUE_EXPRESSION)
    public void onEvalTask(EvalTaskMessage message) {
        RetrieveMode mode = RetrieveMode.from(message.ablate());
        log.info("收到评测任务 runId={}, topK={}, ablate={}", message.runId(), message.topK(), mode);
        try {
            ragEvalStoreService.markRunning(message.runId());
            EvalReport report = ragEvalRunner.run(message.runId(), ragEvalService.loadGoldenDataset(), message.topK(), mode);
            ragEvalStoreService.markCompleted(message.runId(), report);
            log.info("评测任务完成 runId={}, 用例数={}", message.runId(), report.getTotalCases());
        } catch (Exception e) {
            log.error("评测任务失败 runId={}, mode={}, topK={}", message.runId(), mode, message.topK(), e);
            try {
                ragEvalStoreService.markFailed(message.runId());
            } catch (Exception markFailedException) {
                log.error("评测任务状态回写 FAILED 也失败 runId={}", message.runId(), markFailedException);
            }
        }
    }
}
