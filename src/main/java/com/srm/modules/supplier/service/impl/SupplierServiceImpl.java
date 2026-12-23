package com.srm.modules.supplier.service.impl;

import cn.hutool.json.JSONUtil;
import com.baomidou.mybatisplus.core.metadata.IPage;
import com.baomidou.mybatisplus.extension.plugins.pagination.Page;
import com.baomidou.mybatisplus.extension.service.impl.ServiceImpl;
import com.srm.common.CacheConstants;
import com.srm.common.exception.BusinessException;
import com.srm.modules.graph.service.Neo4jSyncRetryService;
import com.srm.modules.supplier.mq.SupplierGraphSyncPublisher;
import com.srm.modules.graph.service.Neo4jSyncService;
import com.srm.modules.rag.dto.RagDocumentDTO;
import com.srm.modules.rag.mq.RagDocumentSyncPublisher;
import com.srm.modules.rag.service.RagDocumentFactory;
import com.srm.modules.supplier.dto.SupplierPageDTO;
import com.srm.modules.supplier.entity.Supplier;
import com.srm.modules.supplier.mapper.SupplierMapper;
import com.srm.modules.supplier.service.SupplierService;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.redisson.api.RLock;
import org.redisson.api.RedissonClient;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;

import java.io.Serializable;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.Random;
import java.util.concurrent.TimeUnit;

/**
 * 供应商 Service — 缓存防护：穿透（空值缓存）、击穿（互斥锁）、雪崩（TTL随机化）
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class SupplierServiceImpl extends ServiceImpl<SupplierMapper, Supplier> implements SupplierService {

    private final StringRedisTemplate stringRedisTemplate;
    private final RedissonClient redissonClient;
    private final Neo4jSyncService neo4jSyncService;
    private final Neo4jSyncRetryService neo4jSyncRetryService;
    private final SupplierGraphSyncPublisher supplierGraphSyncPublisher;
    private final RagDocumentSyncPublisher ragDocumentSyncPublisher;
    private final RagDocumentFactory ragDocumentFactory;

    private static final Random TTL_RANDOM = new Random();

    // ==================== 读 ====================

    @Override
    public IPage<Supplier> pageList(SupplierPageDTO queryDTO) {
        long pageNum = 1L;
        long pageSize = 10L;
        if (queryDTO != null) {
            if (queryDTO.getPageNum() != null && queryDTO.getPageNum() > 0) {
                pageNum = queryDTO.getPageNum();
            }
            if (queryDTO.getPageSize() != null && queryDTO.getPageSize() > 0) {
                pageSize = queryDTO.getPageSize();
            }
        }
        Page<Supplier> page = new Page<>(pageNum, pageSize);
        return baseMapper.pageList(page, queryDTO);
    }

    @Override
    public Supplier getById(Serializable id) {
        String key = CacheConstants.SUPPLIER_INFO_KEY + id;

        // 1. 查 Redis
        String json = stringRedisTemplate.opsForValue().get(key);
        if (json != null) {
            if (json.isEmpty()) {
                return null; // 空值缓存命中，防穿透
            }
            return JSONUtil.toBean(json, Supplier.class);
        }

        // 2. 缓存 miss → 加互斥锁，防击穿
        String lockKey = CacheConstants.LOCK_SUPPLIER_INFO + id;
        RLock lock = redissonClient.getLock(lockKey);

        try {
            boolean locked = lock.tryLock(3, 5, TimeUnit.SECONDS);
            if (locked) {
                try {
                    // 双重检查
                    json = stringRedisTemplate.opsForValue().get(key);
                    if (json != null) {
                        if (json.isEmpty()) {
                            return null;
                        }
                        return JSONUtil.toBean(json, Supplier.class);
                    }

                    // 查 DB
                    return queryDbAndCache(id, key);
                } finally {
                    lock.unlock();
                }
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }

        // 获取锁失败 → 短暂等待后重试读缓存，仍未命中则回源 DB，避免并发下误返回 null
        try {
            Thread.sleep(100);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
        json = stringRedisTemplate.opsForValue().get(key);
        if (json != null && !json.isEmpty()) {
            return JSONUtil.toBean(json, Supplier.class);
        }
        return queryDbAndCache(id, key);
    }

    // ==================== 写：先更 DB，再删缓存 ====================

    @Override
    public boolean save(Supplier entity) {
        validateInitialStatus(entity);
        boolean ok = super.save(entity);
        if (ok) {
            List<Long> ids = entity.getId() == null ? List.of() : List.of(entity.getId());
            // 单条新增：PG 写入成功后只发送新增供应商 ID，由 MQ 消费者增量写 Neo4j
            afterCommit(() -> {
                cacheActiveSupplier(entity);
                if (!ids.isEmpty()) {
                    supplierGraphSyncPublisher.publishUpsert(ids);
                }
                publishSupplierRagUpsert(entity);
            });
        }
        return ok;
    }

    @Override
    @Transactional(rollbackFor = Exception.class)
    public int batchCreate(List<Supplier> suppliers) {
        if (suppliers == null || suppliers.isEmpty()) {
            return 0;
        }
        // 新增只允许进入「注册 / 待审核」，防止绕过审核直接写入活跃状态
        for (Supplier supplier : suppliers) {
            validateInitialStatus(supplier);
        }
        boolean ok = super.saveBatch(suppliers);
        if (!ok) {
            return 0;
        }
        List<Long> ids = new ArrayList<>();
        for (Supplier supplier : suppliers) {
            if (supplier != null && supplier.getId() != null) {
                ids.add(supplier.getId());
            }
        }
        // 批量新增：PG 一次事务批量写入完成后，只发送本次新增的 ID 列表
        // 消费者按 ID 增量 MERGE 到 Neo4j，不触发全量同步，也不把 PG 写入放到 MQ
        afterCommit(() -> {
            if (!ids.isEmpty()) {
                supplierGraphSyncPublisher.publishUpsert(ids);
                suppliers.forEach(this::publishSupplierRagUpsert);
            }
        });
        return ids.size();
    }

    @Override
    public boolean updateById(Supplier entity) {
        Supplier before = entity.getId() == null ? null : super.getById(entity.getId());
        boolean ok = super.updateById(entity);
        if (ok) {
            deleteCache(entity.getId());
            Supplier after = entity.getId() == null ? null : super.getById(entity.getId());
            // 只有图谱字段变化才同步 Neo4j：
            // 联系人/电话/邮箱/地址/备注等普通资料修改不触发图谱写入；
            // 状态、资质等级、地区、主营品类、名称变化走同步更新，保证合规过滤和评分及时生效。
            if (graphFieldsChanged(before, after)) {
                syncSupplierSafely(entity.getId());
            }
            if (ragFieldsChanged(before, after)) {
                afterCommit(() -> publishSupplierRagUpsert(after));
            }
        }
        return ok;
    }

    @Override
    public boolean removeById(Serializable id) {
        boolean ok = super.removeById(id);
        if (ok) {
            deleteCache(id);
            Long supplierId = asLong(id);
            deleteSupplierSafely(supplierId);
            afterCommit(() -> {
                if (supplierId != null) {
                    ragDocumentSyncPublisher.publishDelete("supplier-" + supplierId);
                }
            });
        }
        return ok;
    }

    // ==================== 辅助 ====================

    /** 回源 DB 查询并按需写缓存：有效则缓存实体，否则写空值防穿透 */
    private Supplier queryDbAndCache(Serializable id, String key) {
        Supplier supplier = super.getById(id);
        if (supplier != null && isActive(supplier.getStatus())) {
            cacheActiveSupplier(supplier);
        } else {
            // 空值缓存，防穿透
            stringRedisTemplate.opsForValue().set(
                    key, "", Duration.ofMinutes(CacheConstants.NULL_CACHE_TTL_MINUTES));
        }
        return supplier;
    }

    /** 新增供应商只允许注册/待审核，审核通过后由 update 流程变更状态并同步图谱。 */
    void validateInitialStatus(Supplier supplier) {
        if (supplier == null) {
            return;
        }
        Integer status = supplier.getStatus();
        if (status == null) {
            supplier.setStatus(0);
            return;
        }
        if (status != 0 && status != 1) {
            throw new BusinessException(400, "新增供应商只能为注册或待审核状态，审核通过后再变更状态");
        }
    }

    /** 判断是否修改了进入 RAG 文档正文的字段。 */
    boolean ragFieldsChanged(Supplier before, Supplier after) {
        if (before == null || after == null) {
            return before != after;
        }
        return !Objects.equals(before.getSupplierName(), after.getSupplierName())
                || !Objects.equals(before.getSupplierCode(), after.getSupplierCode())
                || !Objects.equals(before.getStatus(), after.getStatus())
                || !Objects.equals(before.getQualificationLevel(), after.getQualificationLevel())
                || !Objects.equals(before.getRegion(), after.getRegion())
                || !Objects.equals(before.getMainCategory(), after.getMainCategory())
                || !Objects.equals(before.getAddress(), after.getAddress())
                || !Objects.equals(before.getRemark(), after.getRemark());
    }

    private void publishSupplierRagUpsert(Supplier supplier) {
        if (supplier == null || supplier.getId() == null) {
            return;
        }
        RagDocumentDTO doc = ragDocumentFactory.supplierDoc(supplier);
        ragDocumentSyncPublisher.publishUpsert(doc);
    }
    /** 判断是否修改了实际写入 Neo4j 的字段。 */
    boolean graphFieldsChanged(Supplier before, Supplier after) {
        if (before == null || after == null) {
            return before != after;
        }
        return !Objects.equals(before.getSupplierName(), after.getSupplierName())
                || !Objects.equals(before.getStatus(), after.getStatus())
                || !Objects.equals(before.getQualificationLevel(), after.getQualificationLevel())
                || !Objects.equals(before.getRegion(), after.getRegion())
                || !Objects.equals(before.getMainCategory(), after.getMainCategory());
    }

    /** 有效供应商写入详情缓存；非有效状态不写详情缓存（走空值缓存由回源逻辑处理）。 */
    private void cacheActiveSupplier(Supplier supplier) {
        if (supplier == null || supplier.getId() == null || !isActive(supplier.getStatus())) {
            return;
        }
        String key = CacheConstants.SUPPLIER_INFO_KEY + supplier.getId();
        long ttl = CacheConstants.SUPPLIER_TTL_HOURS * 3600;
        ttl += TTL_RANDOM.nextInt(CacheConstants.TTL_JITTER_MAX_SECONDS);
        stringRedisTemplate.opsForValue().set(
                key, JSONUtil.toJsonStr(supplier), Duration.ofSeconds(ttl));
    }

    /** 状态: 2-已准入 3-合作中 */
    private boolean isActive(Integer status) {
        return status != null && (status == 2 || status == 3);
    }

    private void deleteCache(Serializable id) {
        stringRedisTemplate.delete(CacheConstants.SUPPLIER_INFO_KEY + id);
    }

    /** 增量同步失败不阻断 PG 主流程，可稍后调用 /api/graph/sync 做全量补偿。 */
    private void syncSupplierSafely(Long supplierId) {
        if (supplierId == null) {
            return;
        }
        try {
            neo4jSyncService.syncSupplier(supplierId);
        } catch (Exception e) {
            log.warn("同步供应商到 Neo4j 失败 supplierId={}，已写入重试队列: {}", supplierId, e.getMessage());
            neo4jSyncRetryService.enqueueSupplierUpsert(supplierId, e.getMessage());
        }
    }

    private void deleteSupplierSafely(Long supplierId) {
        if (supplierId == null) {
            return;
        }
        try {
            neo4jSyncService.deleteSupplier(supplierId);
        } catch (Exception e) {
            log.warn("从 Neo4j 删除供应商失败 supplierId={}，已写入重试队列: {}", supplierId, e.getMessage());
            neo4jSyncRetryService.enqueueSupplierDelete(supplierId, e.getMessage());
        }
    }

    /** 有事务时在提交后执行，避免消费者在 PG 事务提交前抢到消息读不到新数据。 */
    private void afterCommit(Runnable action) {
        if (TransactionSynchronizationManager.isSynchronizationActive()) {
            TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
                @Override
                public void afterCommit() {
                    action.run();
                }
            });
        } else {
            action.run();
        }
    }

    private Long asLong(Serializable id) {
        if (id == null) {
            return null;
        }
        if (id instanceof Number n) {
            return n.longValue();
        }
        try {
            return Long.valueOf(id.toString());
        } catch (NumberFormatException e) {
            return null;
        }
    }
}
