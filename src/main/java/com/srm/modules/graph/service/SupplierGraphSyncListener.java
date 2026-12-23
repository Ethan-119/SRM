package com.srm.modules.graph.service;

import com.srm.config.RabbitMqConfig;
import com.srm.modules.supplier.mq.SupplierGraphSyncMessage;
import lombok.extern.slf4j.Slf4j;
import org.springframework.amqp.rabbit.annotation.RabbitListener;
import org.springframework.stereotype.Component;

import java.util.List;
import java.util.Objects;

/**
 * 供应商图谱增量同步消费者：按消息中的供应商 ID 增量写入 Neo4j。
 *
 * <p>消费失败的任务写入 Redis 重试队列，不让 RabbitMQ 无限 requeue；
 * 定时对账和全量补偿接口作为最终兜底。</p>
 */
@Slf4j
@Component
public class SupplierGraphSyncListener {

    private final Neo4jSyncService neo4jSyncService;
    private final Neo4jSyncRetryService neo4jSyncRetryService;

    public SupplierGraphSyncListener(Neo4jSyncService neo4jSyncService,
                                     Neo4jSyncRetryService neo4jSyncRetryService) {
        this.neo4jSyncService = neo4jSyncService;
        this.neo4jSyncRetryService = neo4jSyncRetryService;
    }

    @RabbitListener(queues = RabbitMqConfig.SUPPLIER_GRAPH_SYNC_QUEUE_EXPRESSION)
    public void onSupplierSync(SupplierGraphSyncMessage message) {
        if (message == null || message.supplierIds() == null || message.supplierIds().isEmpty()) {
            log.warn("[SupplierGraphSync] 收到空消息，忽略");
            return;
        }
        String action = message.action();
        boolean delete = SupplierGraphSyncMessage.ACTION_DELETE.equals(action);
        if (!delete && !SupplierGraphSyncMessage.ACTION_UPSERT.equals(action)) {
            log.warn("[SupplierGraphSync] 未知消息动作 action={}，忽略", action);
            return;
        }

        if (delete) {
            for (Long supplierId : message.supplierIds()) {
                if (supplierId == null) {
                    continue;
                }
                try {
                    neo4jSyncService.deleteSupplier(supplierId);
                    log.info("[SupplierGraphSync] 增量删除完成 supplierId={}", supplierId);
                } catch (Exception e) {
                    log.warn("[SupplierGraphSync] 增量删除失败 supplierId={}，写入重试队列: {}",
                            supplierId, e.getMessage());
                    neo4jSyncRetryService.enqueueSupplierDelete(supplierId, e.getMessage());
                }
            }
            return;
        }

        // 新增 / 批量新增：一次查询 PG + 字典，再按 ID 逐个 MERGE，属于增量同步
        List<Long> ids = message.supplierIds().stream().filter(Objects::nonNull).distinct().toList();
        if (ids.isEmpty()) {
            return;
        }
        try {
            neo4jSyncService.syncSuppliers(ids);
            log.info("[SupplierGraphSync] 增量同步完成 action={} count={}", action, ids.size());
        } catch (Exception e) {
            log.warn("[SupplierGraphSync] 批量增量同步失败 count={}，逐条写入重试队列: {}",
                    ids.size(), e.getMessage());
            for (Long supplierId : ids) {
                neo4jSyncRetryService.enqueueSupplierUpsert(supplierId, e.getMessage());
            }
        }
    }
}
