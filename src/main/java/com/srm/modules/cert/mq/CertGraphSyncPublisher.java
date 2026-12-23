package com.srm.modules.cert.mq;

import com.srm.config.RabbitMqConfig;
import com.srm.modules.graph.service.Neo4jSyncRetryService;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.amqp.rabbit.core.RabbitTemplate;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;

import java.util.Collection;
import java.util.List;
import java.util.Objects;

/**
 * 资质证书图谱增量同步消息生产者。
 *
 * <p>PG 事务提交后只发送发生变更的 certNo；RabbitMQ 不可用时降级写入 Redis 重试队列，
 * 避免因图谱短暂不可用阻塞资质审核主流程。</p>
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class CertGraphSyncPublisher {

    private final RabbitTemplate rabbitTemplate;
    private final Neo4jSyncRetryService neo4jSyncRetryService;

    @Value(RabbitMqConfig.CERT_GRAPH_SYNC_QUEUE_EXPRESSION)
    private String queueName = RabbitMqConfig.CERT_GRAPH_SYNC_QUEUE;

    /** 发送证书新增 / 更新增量同步消息。 */
    public void publishUpsert(Collection<String> certNos) {
        List<String> normalized = normalize(certNos);
        if (normalized.isEmpty()) {
            return;
        }
        publish(CertGraphSyncMessage.ACTION_UPSERT, normalized);
    }

    /** 发送证书删除增量同步消息。 */
    public void publishDelete(String certNo) {
        if (certNo == null || certNo.isBlank()) {
            return;
        }
        publish(CertGraphSyncMessage.ACTION_DELETE, List.of(certNo));
    }

    private void publish(String action, List<String> certNos) {
        try {
            rabbitTemplate.convertAndSend(queueName,
                    new CertGraphSyncMessage(action, certNos));
            log.info("[CertGraphSync] 已发送增量同步消息 action={} certNos={}", action, certNos);
        } catch (Exception e) {
            log.warn("[CertGraphSync] MQ 发送失败，降级写入 Redis 重试队列 action={} count={}: {}",
                    action, certNos.size(), e.getMessage());
            for (String certNo : certNos) {
                if (CertGraphSyncMessage.ACTION_DELETE.equals(action)) {
                    neo4jSyncRetryService.enqueueCertDelete(certNo, e.getMessage());
                } else {
                    neo4jSyncRetryService.enqueueCertUpsert(certNo, e.getMessage());
                }
            }
        }
    }

    private List<String> normalize(Collection<String> certNos) {
        if (certNos == null || certNos.isEmpty()) {
            return List.of();
        }
        return certNos.stream()
                .filter(Objects::nonNull)
                .filter(s -> !s.isBlank())
                .distinct()
                .toList();
    }
}