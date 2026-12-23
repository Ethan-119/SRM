package com.srm.modules.rag.mq;

import com.srm.config.RabbitMqConfig;
import com.srm.modules.rag.dto.RagDocumentDTO;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.amqp.rabbit.core.RabbitTemplate;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;

/**
 * 知识库文档增量同步生产者：业务数据提交后异步写入 rag_document + vector_store。
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class RagDocumentSyncPublisher {

    private final RabbitTemplate rabbitTemplate;

    @Value(RabbitMqConfig.RAG_DOCUMENT_QUEUE_EXPRESSION)
    private String queueName = RabbitMqConfig.RAG_DOCUMENT_QUEUE;

    public void publishUpsert(RagDocumentDTO dto) {
        if (dto == null || dto.getId() == null) {
            return;
        }
        dto.setAction(RagDocumentDTO.ACTION_UPSERT);
        send(dto);
    }

    public void publishDelete(String docId) {
        if (docId == null || docId.isBlank()) {
            return;
        }
        RagDocumentDTO dto = new RagDocumentDTO();
        dto.setId(docId);
        dto.setAction(RagDocumentDTO.ACTION_DELETE);
        send(dto);
    }

    private void send(RagDocumentDTO dto) {
        try {
            rabbitTemplate.convertAndSend(queueName, dto);
            log.info("[RagDocumentSync] 已发送知识库同步消息 id={}, action={}", dto.getId(), dto.getAction());
        } catch (Exception e) {
            log.error("[RagDocumentSync] 发送知识库同步消息失败 id={}, action={}",
                    dto.getId(), dto.getAction(), e);
        }
    }
}
