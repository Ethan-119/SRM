package com.srm.modules.graph.service;

import com.srm.config.RabbitMqConfig;
import com.srm.modules.graph.dto.SupplierGraphSyncMessage;
import lombok.extern.slf4j.Slf4j;
import org.springframework.amqp.rabbit.core.RabbitTemplate;
import org.springframework.stereotype.Service;

import java.util.List;
import java.util.Objects;

/**
 * 供应商图谱增量同步消息生产者。
 *
 * <p>单条新增和批量新增在 PG 写入成功后，只发送新增的供应商 ID；消费者按 ID 增量 MERGE，
 * 不做全量同步。RabbitMQ 不可用时降级写入 Redis 重试队列，保证消息不丢。</p>
 */
@Slf4j
@Service
public class SupplierGraphSyncPublisher {

    private final RabbitTemplate rabbitTemplate;
    private final Neo4jSyncRetryService neo4jSyncRetryService;

    public SupplierGraphSyncPublisher(RabbitTemplate rabbitTemplate,
                                      Neo4jSyncRetryService neo4jSyncRetryService) {
        this.rabbitTemplate = rabbitTemplate;
        this.neo4jSyncRetryService = neo4jSyncRetryService;
    }

    /** 发送新增供应商增量同步消息。 */
    public void publishUpsert(List<Long> supplierIds) {
        if (supplierIds == null || supplierIds.isEmpty()) {
            return;
        }
        List<Long> ids = supplierIds.stream().filter(Objects::nonNull).distinct().toList();
        if (ids.isEmpty()) {
            return;
        }
        try {
            rabbitTemplate.convertAndSend(RabbitMqConfig.SUPPLIER_GRAPH_SYNC_QUEUE,
                    SupplierGraphSyncMessage.upsert(ids));
            log.info("[SupplierGraphSync] 已发送增量同步消息 upsert count={}", ids.size());
        } catch (Exception e) {
            log.warn("[SupplierGraphSync] MQ 发送失败，降级写入 Redis 重试队列 count={}: {}",
                    ids.size(), e.getMessage());
            for (Long id : ids) {
                neo4jSyncRetryService.enqueueSupplierUpsert(id, e.getMessage());
            }
        }
    }
}
