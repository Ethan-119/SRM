package com.srm.modules.rag.controller;

import com.srm.common.Result;
import com.srm.config.RabbitMqConfig;
import com.srm.modules.rag.entity.RagEvalRun;
import com.srm.modules.rag.mq.EvalTaskMessage;
import com.srm.modules.rag.service.RagEvalStoreService;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import org.springframework.amqp.rabbit.core.RabbitTemplate;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.web.bind.annotation.*;

import java.util.List;

/**
 * RAG 评测接口：提交异步评测任务并查询结果。
 */
@Tag(name = "RAG评测")
@RestController
@RequestMapping("/api/rag/eval")
public class RagEvalController {

    private final RagEvalStoreService ragEvalStoreService;
    private final RabbitTemplate rabbitTemplate;
    private final String ragEvalQueueName;

    public RagEvalController(RagEvalStoreService ragEvalStoreService,
                             RabbitTemplate rabbitTemplate,
                             @Value(RabbitMqConfig.RAG_EVAL_QUEUE_EXPRESSION) String ragEvalQueueName) {
        this.ragEvalStoreService = ragEvalStoreService;
        this.rabbitTemplate = rabbitTemplate;
        this.ragEvalQueueName = ragEvalQueueName;
    }

    @Operation(
            summary = "提交评测任务（异步），ablate 可选：FULL/NO_GRAPH/NO_RERANK/VECTOR_ONLY",
            description = "消融模式（对照实验）：FULL=完整链路(向量召回+Neo4j合规过滤+rerank精排)；"
                    + "NO_GRAPH=跳过合规过滤；NO_RERANK=跳过rerank精排；VECTOR_ONLY=纯向量。"
                    + "不传或非法值回退为 FULL。"
    )
    @PostMapping("/run")
    public Result<Long> run(@RequestParam(defaultValue = "5") int k,
                            @RequestParam(defaultValue = "") String ablate) {
        Long runId = ragEvalStoreService.createPendingRun("golden-dataset.yml", k, ablate);
        rabbitTemplate.convertAndSend(ragEvalQueueName, new EvalTaskMessage(runId, k, ablate));
        return Result.ok(runId);
    }

    @Operation(summary = "查询评测批次列表")
    @GetMapping("/runs")
    public Result<List<RagEvalRun>> runs() {
        return Result.ok(ragEvalStoreService.listRuns());
    }
}
