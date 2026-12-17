package com.srm.modules.graph.service;

import lombok.extern.slf4j.Slf4j;
import org.neo4j.driver.Driver;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;

import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Neo4j 连接健康检查：检测到连接从断开恢复后，自动触发一次全量同步补偿。
 */
@Slf4j
@Service
public class Neo4jHealthMonitor {

    private final Driver neo4jDriver;
    private final Neo4jSyncService neo4jSyncService;
    private final Neo4jSyncRetryService neo4jSyncRetryService;

    /** 初始按健康处理；只有运行中检测到断开后再恢复，才触发补偿全量同步。 */
    private final AtomicBoolean connected = new AtomicBoolean(true);

    public Neo4jHealthMonitor(Driver neo4jDriver,
                              Neo4jSyncService neo4jSyncService,
                              Neo4jSyncRetryService neo4jSyncRetryService) {
        this.neo4jDriver = neo4jDriver;
        this.neo4jSyncService = neo4jSyncService;
        this.neo4jSyncRetryService = neo4jSyncRetryService;
    }

    @Scheduled(fixedDelayString = "${srm.neo4j.health-check-interval-ms:30000}",
            initialDelayString = "${srm.neo4j.health-check-initial-delay-ms:15000}")
    public void checkAndRecover() {
        try {
            neo4jDriver.verifyConnectivity();
        } catch (Exception e) {
            if (connected.getAndSet(false)) {
                log.warn("[Neo4jHealth] Neo4j 连接断开（后续恢复时将自动全量同步）: {}", e.getMessage());
            }
            return;
        }

        boolean recovered = !connected.getAndSet(true);
        if (!recovered) {
            return;
        }

        log.info("[Neo4jHealth] Neo4j 连接已恢复，触发全量同步补偿");
        try {
            var result = neo4jSyncService.syncAll();
            neo4jSyncRetryService.clearFullSyncTask();
            log.info("[Neo4jHealth] 恢复后全量同步完成: {}", result);
        } catch (Exception e) {
            log.error("[Neo4jHealth] 恢复后全量同步失败，写入重试队列: {}", e.getMessage());
            neo4jSyncRetryService.enqueueFullSync(e.getMessage());
        }
    }
}
