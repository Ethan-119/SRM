package com.srm.modules.order.service.impl;

import cn.hutool.json.JSONUtil;
import com.baomidou.mybatisplus.core.metadata.IPage;
import com.baomidou.mybatisplus.extension.plugins.pagination.Page;
import com.baomidou.mybatisplus.extension.service.impl.ServiceImpl;
import com.srm.common.CacheConstants;
import com.srm.common.exception.BusinessException;
import com.srm.common.util.UserContext;
import com.srm.modules.graph.service.Neo4jSyncRetryService;
import com.srm.modules.graph.service.Neo4jSyncService;
import com.srm.modules.order.dto.OrderPageDTO;
import com.srm.modules.order.entity.Order;
import com.srm.modules.order.mapper.OrderMapper;
import com.srm.modules.order.service.OrderService;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.redisson.api.RLock;
import org.redisson.api.RedissonClient;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.stereotype.Service;

import java.io.Serializable;
import java.time.Duration;
import java.util.Random;
import java.util.concurrent.TimeUnit;

/**
 * 采购订单 Service — 分布式锁防重 + 订单状态缓存。
 * 一人一单：Redisson 分布式锁（按 userId 串行），防止同一用户重复创建订单。
 * 状态缓存：订单状态变更时更新 Redis。
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class OrderServiceImpl extends ServiceImpl<OrderMapper, Order> implements OrderService {

    private final RedissonClient redissonClient;
    private final StringRedisTemplate stringRedisTemplate;
    private final Neo4jSyncService neo4jSyncService;
    private final Neo4jSyncRetryService neo4jSyncRetryService;

    private static final Random TTL_RANDOM = new Random();

    // ==================== 创建订单（分布式锁防重） ====================

    @Override
    public IPage<Order> pageList(OrderPageDTO queryDTO) {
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
        Page<Order> page = new Page<>(pageNum, pageSize);
        return baseMapper.pageList(page, queryDTO);
    }

    @Override
    public boolean save(Order entity) {
        Long userId = UserContext.getUserId();
        if (userId == null) {
            boolean ok = super.save(entity);
            if (ok) {
                cacheStatus(entity);
                syncOrderSafely(entity.getId());
            }
            return ok;
        }

        String lockKey = CacheConstants.LOCK_ORDER_CREATE + userId;
        RLock lock = redissonClient.getLock(lockKey);

        try {
            boolean locked = lock.tryLock(3, CacheConstants.LOCK_TTL_SECONDS, TimeUnit.SECONDS);
            if (!locked) {
                log.warn("用户 {} 订单创建锁获取失败，疑似重复提交", userId);
                throw new BusinessException(429, "操作过于频繁，请稍后重试");
            }

            boolean ok = super.save(entity);
            if (ok) {
                cacheStatus(entity);
                // PG 写入成功后增量同步订单节点与物料/供应商/采购员关系
                syncOrderSafely(entity.getId());
            }
            return ok;

        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new BusinessException("系统繁忙，请稍后重试");
        } finally {
            if (lock.isHeldByCurrentThread()) {
                lock.unlock();
            }
        }
    }

    // ==================== 更新订单（状态缓存同步） ====================

    @Override
    public boolean updateById(Order entity) {
        Order before = entity.getId() == null ? null : super.getById(entity.getId());
        boolean ok = super.updateById(entity);
        if (ok) {
            cacheStatus(entity);
            syncOrderAfterUpdateSafely(entity.getId(), before);
        }
        return ok;
    }

    @Override
    public boolean removeById(Serializable id) {
        Order before = super.getById(id);
        boolean ok = super.removeById(id);
        if (ok) {
            stringRedisTemplate.delete(CacheConstants.ORDER_STATUS_KEY + id);
            deleteOrderFromGraphSafely(before);
        }
        return ok;
    }

    // ==================== 辅助 ====================

    /** 增量同步失败不阻断 PG 主流程，可稍后调用 /api/graph/sync 做全量补偿。 */
    private void syncOrderSafely(Long orderId) {
        if (orderId == null) {
            return;
        }
        try {
            neo4jSyncService.syncOrder(orderId);
        } catch (Exception e) {
            log.warn("同步订单到 Neo4j 失败 orderId={}，已写入重试队列: {}", orderId, e.getMessage());
            neo4jSyncRetryService.enqueueOrderUpsert(orderId, e.getMessage());
        }
    }

    private void syncOrderAfterUpdateSafely(Long orderId, Order before) {
        if (orderId == null) {
            return;
        }

        Order after = null;
        try {
            after = super.getById(orderId);
        } catch (Exception e) {
            log.warn("重读更新后的订单失败 orderId={}: {}", orderId, e.getMessage());
        }

        if (before != null && after != null && before.getOrderNo() != null
                && !before.getOrderNo().equals(after.getOrderNo())) {
            // 订单号变更时删除旧图谱节点，避免留下孤立 PurchaseOrder
            try {
                neo4jSyncService.deleteOrderByOrderNo(before.getOrderNo());
            } catch (Exception e) {
                log.warn("删除旧订单图谱节点失败 orderNo={}，已写入重试队列: {}",
                        before.getOrderNo(), e.getMessage());
                neo4jSyncRetryService.enqueueOrderDelete(before.getOrderNo(), e.getMessage());
            }
        }

        try {
            neo4jSyncService.syncOrder(orderId);
        } catch (Exception e) {
            log.warn("更新订单图谱失败 orderId={}，已写入重试队列: {}", orderId, e.getMessage());
            neo4jSyncRetryService.enqueueOrderUpsert(orderId, e.getMessage());
        }
    }

    private void deleteOrderFromGraphSafely(Order order) {
        if (order == null || order.getOrderNo() == null || order.getOrderNo().isBlank()) {
            return;
        }
        try {
            neo4jSyncService.deleteOrderByOrderNo(order.getOrderNo());
        } catch (Exception e) {
            log.warn("从 Neo4j 删除订单失败 orderNo={}，已写入重试队列: {}",
                    order.getOrderNo(), e.getMessage());
            neo4jSyncRetryService.enqueueOrderDelete(order.getOrderNo(), e.getMessage());
        }
    }

    private void cacheStatus(Order order) {
        if (order.getId() == null) {
            return;
        }
        String key = CacheConstants.ORDER_STATUS_KEY + order.getId();
        StatusSnapshot snapshot = new StatusSnapshot(order.getId(), order.getStatus());
        long ttl = CacheConstants.ORDER_STATUS_TTL_MINUTES * 60;
        ttl += TTL_RANDOM.nextInt(CacheConstants.TTL_JITTER_MAX_SECONDS);
        stringRedisTemplate.opsForValue().set(key, JSONUtil.toJsonStr(snapshot),
                Duration.ofSeconds(ttl));
    }

    /** 订单状态快照 — 仅缓存 status，完整数据走 DB */
    @lombok.Data
    @lombok.AllArgsConstructor
    private static class StatusSnapshot implements java.io.Serializable {
        private final Long id;
        private final Integer status;
    }
}
