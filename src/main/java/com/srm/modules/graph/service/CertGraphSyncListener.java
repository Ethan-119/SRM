package com.srm.modules.graph.service;

import com.srm.config.RabbitMqConfig;
import com.srm.modules.cert.mq.CertGraphSyncMessage;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.amqp.rabbit.annotation.RabbitListener;
import org.springframework.stereotype.Component;

import java.util.List;
import java.util.Objects;

/**
 * 资质证书图谱增量同步消费者：按 certNo 精准更新 / 删除 Neo4j 中的 Cert 节点。
 *
 * <p>消费失败写入 Redis 重试队列；每天一次的对账服务作为最终兜底。</p>
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class CertGraphSyncListener {

    private final Neo4jSyncService neo4jSyncService;
    private final Neo4jSyncRetryService neo4jSyncRetryService;

    @RabbitListener(queues = RabbitMqConfig.CERT_GRAPH_SYNC_QUEUE_EXPRESSION)
    public void onCertSync(CertGraphSyncMessage message) {
        if (message == null || message.certNos() == null || message.certNos().isEmpty()) {
            log.warn("[CertGraphSync] 收到空消息，忽略");
            return;
        }
        String action = message.action();
        boolean delete = CertGraphSyncMessage.ACTION_DELETE.equals(action);
        if (!delete && !CertGraphSyncMessage.ACTION_UPSERT.equals(action)) {
            log.warn("[CertGraphSync] 未知消息动作 action={}，忽略", action);
            return;
        }

        List<String> certNos = message.certNos().stream()
                .filter(Objects::nonNull)
                .filter(s -> !s.isBlank())
                .distinct()
                .toList();
        if (certNos.isEmpty()) {
            return;
        }

        if (delete) {
            for (String certNo : certNos) {
                try {
                    neo4jSyncService.deleteCertByCertNo(certNo);
                    log.info("[CertGraphSync] 增量删除完成 certNo={}", certNo);
                } catch (Exception e) {
                    log.warn("[CertGraphSync] 增量删除失败 certNo={}，写入重试队列: {}",
                            certNo, e.getMessage());
                    neo4jSyncRetryService.enqueueCertDelete(certNo, e.getMessage());
                }
            }
            return;
        }

        try {
            neo4jSyncService.syncCertsByCertNos(certNos);
            log.info("[CertGraphSync] 增量同步完成 count={}", certNos.size());
        } catch (Exception e) {
            log.warn("[CertGraphSync] 批量增量同步失败 count={}，逐条写入重试队列: {}",
                    certNos.size(), e.getMessage());
            for (String certNo : certNos) {
                neo4jSyncRetryService.enqueueCertUpsert(certNo, e.getMessage());
            }
        }
    }
}