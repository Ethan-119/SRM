package com.srm.modules.graph.service;

import cn.hutool.json.JSONObject;
import cn.hutool.json.JSONUtil;
import com.srm.common.CacheConstants;
import lombok.extern.slf4j.Slf4j;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;

import java.util.LinkedHashMap;
import java.util.Map;

/**
 * Neo4j 增量同步失败重试队列（Redis Hash + 定时重试 + 指数退避）。
 *
 * <p>业务写 PG 成功但写 Neo4j 失败时，不阻塞主流程，只把失败任务放入 Redis；
 * 定时任务按 nextRetryAt 重试，成功后移除任务，失败则退避重试（10s → 20s → ... → 5min）。</p>
 */
@Slf4j
@Service
public class Neo4jSyncRetryService {

    private static final String FULL_SYNC = "FULL_SYNC";
    private static final String SUPPLIER_UPSERT = "SUPPLIER_UPSERT";
    private static final String SUPPLIER_DELETE = "SUPPLIER_DELETE";
    private static final String ORDER_UPSERT = "ORDER_UPSERT";
    private static final String ORDER_DELETE = "ORDER_DELETE";
    private static final String CERT_UPSERT = "CERT_UPSERT";
    private static final String CERT_DELETE = "CERT_DELETE";

    private static final long BASE_DELAY_MS = 10_000L;
    private static final long MAX_DELAY_MS = 300_000L;

    private final Neo4jSyncService neo4jSyncService;
    private final StringRedisTemplate stringRedisTemplate;

    public Neo4jSyncRetryService(Neo4jSyncService neo4jSyncService,
                                 StringRedisTemplate stringRedisTemplate) {
        this.neo4jSyncService = neo4jSyncService;
        this.stringRedisTemplate = stringRedisTemplate;
    }

    // ==================== 入队 ====================

    public void enqueueSupplierUpsert(Long supplierId, String error) {
        if (supplierId != null) {
            enqueue(SUPPLIER_UPSERT, String.valueOf(supplierId), error);
        }
    }

    public void enqueueSupplierDelete(Long supplierId, String error) {
        if (supplierId != null) {
            enqueue(SUPPLIER_DELETE, String.valueOf(supplierId), error);
        }
    }

    public void enqueueOrderUpsert(Long orderId, String error) {
        if (orderId != null) {
            enqueue(ORDER_UPSERT, String.valueOf(orderId), error);
        }
    }

    public void enqueueOrderDelete(String orderNo, String error) {
        if (orderNo != null && !orderNo.isBlank()) {
            enqueue(ORDER_DELETE, orderNo, error);
        }
    }

    public void enqueueCertUpsert(String certNo, String error) {
        if (certNo != null && !certNo.isBlank()) {
            enqueue(CERT_UPSERT, certNo, error);
        }
    }

    public void enqueueCertDelete(String certNo, String error) {
        if (certNo != null && !certNo.isBlank()) {
            enqueue(CERT_DELETE, certNo, error);
        }
    }

    public void enqueueFullSync(String error) {
        enqueue(FULL_SYNC, "ALL", error);
    }

    /** 全量同步成功后清理 FULL_SYNC 重试任务，避免重复执行。 */
    public void clearFullSyncTask() {
        try {
            stringRedisTemplate.opsForHash().delete(
                    CacheConstants.NEO4J_SYNC_RETRY_KEY, FULL_SYNC + ":ALL");
        } catch (Exception e) {
            log.debug("[Neo4jRetry] 清理 FULL_SYNC 任务失败: {}", e.getMessage());
        }
    }

    // ==================== 定时重试 ====================

    @Scheduled(fixedDelayString = "${srm.neo4j.retry-interval-ms:30000}",
            initialDelayString = "${srm.neo4j.retry-initial-delay-ms:15000}")
    public void scheduledRetry() {
        retryPending();
    }

    /** 执行一轮到期的失败任务，返回本轮统计；也可通过接口手动触发。 */
    public Map<String, Object> retryPending() {
        Map<String, Object> summary = new LinkedHashMap<>();
        int attempted = 0;
        int success = 0;
        int failed = 0;
        int skipped = 0;

        Map<Object, Object> entries;
        try {
            entries = stringRedisTemplate.opsForHash().entries(CacheConstants.NEO4J_SYNC_RETRY_KEY);
        } catch (Exception e) {
            log.warn("[Neo4jRetry] 读取重试队列失败: {}", e.getMessage());
            summary.put("error", "读取重试队列失败: " + e.getMessage());
            return summary;
        }

        long now = System.currentTimeMillis();
        for (Map.Entry<Object, Object> entry : entries.entrySet()) {
            String field = String.valueOf(entry.getKey());
            JSONObject task;
            try {
                task = JSONUtil.parseObj(String.valueOf(entry.getValue()));
            } catch (Exception e) {
                deleteField(field);
                continue;
            }

            String type = str(task, "type");
            String key = str(task, "key");
            long nextRetryAt = longValue(task, "nextRetryAt", 0L);
            if (nextRetryAt > now) {
                skipped++;
                continue;
            }

            attempted++;
            try {
                execute(type, key);
                stringRedisTemplate.opsForHash().delete(CacheConstants.NEO4J_SYNC_RETRY_KEY, field);
                success++;
                log.info("[Neo4jRetry] 重试成功 type={} key={}", type, key);
            } catch (Exception e) {
                failed++;
                int attempts = intValue(task, "attempts", 1) + 1;
                long next = System.currentTimeMillis() + backoff(attempts);
                Map<String, Object> updated = new LinkedHashMap<>();
                updated.put("type", type);
                updated.put("key", key);
                updated.put("attempts", attempts);
                updated.put("nextRetryAt", next);
                updated.put("lastError", truncate(e.getMessage()));
                try {
                    stringRedisTemplate.opsForHash().put(
                            CacheConstants.NEO4J_SYNC_RETRY_KEY,
                            field,
                            JSONUtil.toJsonStr(updated));
                } catch (Exception ex) {
                    log.warn("[Neo4jRetry] 更新重试任务失败 field={}: {}", field, ex.getMessage());
                }
                log.warn("[Neo4jRetry] 重试失败 type={} key={} attempts={} nextRetryAt={}: {}",
                        type, key, attempts, next, e.getMessage());
            }
        }

        summary.put("attempted", attempted);
        summary.put("success", success);
        summary.put("failed", failed);
        summary.put("skipped", skipped);
        summary.put("pending", pendingCount());
        return summary;
    }

    public int pendingCount() {
        try {
            Long size = stringRedisTemplate.opsForHash().size(CacheConstants.NEO4J_SYNC_RETRY_KEY);
            return size == null ? 0 : size.intValue();
        } catch (Exception e) {
            log.warn("[Neo4jRetry] 查询重试队列数量失败: {}", e.getMessage());
            return -1;
        }
    }

    // ==================== 内部方法 ====================

    private void enqueue(String type, String key, String error) {
        String field = type + ":" + key;
        int attempts = 1;
        try {
            Object previous = stringRedisTemplate.opsForHash().get(CacheConstants.NEO4J_SYNC_RETRY_KEY, field);
            if (previous != null) {
                JSONObject prev = JSONUtil.parseObj(previous.toString());
                attempts = intValue(prev, "attempts", 0) + 1;
            }
        } catch (Exception e) {
            log.debug("[Neo4jRetry] 读取旧重试任务失败 field={}: {}", field, e.getMessage());
        }

        long nextRetryAt = System.currentTimeMillis() + backoff(attempts);
        Map<String, Object> task = new LinkedHashMap<>();
        task.put("type", type);
        task.put("key", key);
        task.put("attempts", attempts);
        task.put("nextRetryAt", nextRetryAt);
        task.put("lastError", truncate(error));

        try {
            stringRedisTemplate.opsForHash().put(
                    CacheConstants.NEO4J_SYNC_RETRY_KEY,
                    field,
                    JSONUtil.toJsonStr(task));
            log.info("[Neo4jRetry] 已入队 type={} key={} attempts={} nextRetryAt={}",
                    type, key, attempts, nextRetryAt);
        } catch (Exception e) {
            // Redis 也失败时只能依赖定时对账/全量同步兜底
            log.warn("[Neo4jRetry] 写入重试队列失败 type={} key={}: {}", type, key, e.getMessage());
        }
    }

    private void execute(String type, String key) {
        if (type == null || key == null) {
            throw new IllegalArgumentException("非法重试任务：type/key 为空");
        }
        switch (type) {
            case SUPPLIER_UPSERT -> neo4jSyncService.syncSupplier(Long.valueOf(key));
            case SUPPLIER_DELETE -> neo4jSyncService.deleteSupplier(Long.valueOf(key));
            case ORDER_UPSERT -> neo4jSyncService.syncOrder(Long.valueOf(key));
            case ORDER_DELETE -> neo4jSyncService.deleteOrderByOrderNo(key);
            case CERT_UPSERT -> neo4jSyncService.syncCertByCertNo(key);
            case CERT_DELETE -> neo4jSyncService.deleteCertByCertNo(key);
            case FULL_SYNC -> neo4jSyncService.syncAll();
            default -> throw new IllegalArgumentException("未知重试任务类型: " + type);
        }
    }

    private void deleteField(String field) {
        try {
            stringRedisTemplate.opsForHash().delete(CacheConstants.NEO4J_SYNC_RETRY_KEY, field);
        } catch (Exception ignored) {
            // 损坏任务的下次清理交给后续轮次
        }
    }

    private long backoff(int attempts) {
        int exponent = Math.max(0, Math.min(attempts - 1, 5));
        return Math.min(MAX_DELAY_MS, BASE_DELAY_MS * (1L << exponent));
    }

    private String str(JSONObject obj, String key) {
        Object v = obj.get(key);
        return v == null ? null : v.toString();
    }

    private int intValue(JSONObject obj, String key, int defaultValue) {
        Object v = obj.get(key);
        if (v == null) {
            return defaultValue;
        }
        try {
            return Integer.parseInt(v.toString());
        } catch (NumberFormatException e) {
            return defaultValue;
        }
    }

    private long longValue(JSONObject obj, String key, long defaultValue) {
        Object v = obj.get(key);
        if (v == null) {
            return defaultValue;
        }
        try {
            return Long.parseLong(v.toString());
        } catch (NumberFormatException e) {
            return defaultValue;
        }
    }

    private String truncate(String message) {
        if (message == null) {
            return "";
        }
        return message.length() <= 500 ? message : message.substring(0, 500);
    }
}
