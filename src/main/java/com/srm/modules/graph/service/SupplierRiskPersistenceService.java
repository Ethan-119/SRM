package com.srm.modules.graph.service;

import com.srm.modules.graph.vo.SupplierGraphScoreVO;
import com.srm.modules.supplier.entity.Supplier;
import com.srm.modules.supplier.mapper.SupplierMapper;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;

import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneId;

/**
 * 供应商风险评分的权威存储边界。
 *
 * <p>Neo4j 只作为多跳关系计算引擎；风险计算结果只写入 PostgreSQL
 * {@code srm_supplier.risk_*}（权威数据），并配合 Redis 短期缓存。
 * 风险结果字段不再同步到 Neo4j，避免图数据库保存大体积的派生结果。</p>
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class SupplierRiskPersistenceService {

    private final SupplierMapper supplierMapper;

    /** 将风险评分写入 PostgreSQL 权威表，不触发 Neo4j 同步。 */
    public boolean save(SupplierGraphScoreVO vo) {
        if (vo == null || vo.getSupplierId() == null || vo.getTotalScore() == null) {
            return false;
        }
        Supplier patch = new Supplier();
        patch.setId(vo.getSupplierId());
        patch.setRiskScore(vo.getTotalScore());
        patch.setRiskSupplierScore(vo.getSupplierScore());
        patch.setRiskHhiScore(vo.getHhiScore());
        patch.setRiskPageRankScore(vo.getPageRankScore());
        patch.setRiskRelationScore(vo.getRelationRiskScore());
        patch.setRiskLlmScore(vo.getLlmScore());
        patch.setRiskHhiWeight(vo.getHhiWeight());
        patch.setRiskPageRankWeight(vo.getPageRankWeight());
        patch.setRiskRelationWeight(vo.getRelationRiskWeight());
        patch.setRiskLlmWeight(vo.getLlmWeight());
        patch.setRiskLevel(vo.getRiskLevel());
        patch.setRiskLlmReason(vo.getLlmReason() == null ? "" : vo.getLlmReason());
        patch.setRiskLlmFallback(Boolean.TRUE.equals(vo.getLlmFallback()));
        patch.setRiskComputedAt(toDateTime(vo.getComputedAt()));
        patch.setRiskExpireAt(toDateTime(vo.getExpireAt()));

        int updated = supplierMapper.updateById(patch);
        if (updated != 1) {
            log.warn("[SupplierRisk] 风险评分写入 PostgreSQL 失败 supplierId={}, updated={}",
                    vo.getSupplierId(), updated);
            return false;
        }
        return true;
    }

    /** 从 PostgreSQL 读取未过期的权威风险评分。 */
    public SupplierGraphScoreVO read(Long supplierId) {
        if (supplierId == null) {
            return null;
        }
        Supplier supplier = supplierMapper.selectById(supplierId);
        if (supplier == null || supplier.getRiskScore() == null) {
            return null;
        }
        if (supplier.getRiskExpireAt() != null
                && supplier.getRiskExpireAt().isBefore(LocalDateTime.now())) {
            return null;
        }
        SupplierGraphScoreVO vo = new SupplierGraphScoreVO();
        vo.setSupplierId(supplier.getId());
        vo.setSupplierName(supplier.getSupplierName());
        vo.setTotalScore(supplier.getRiskScore());
        vo.setSupplierScore(supplier.getRiskSupplierScore());
        vo.setHhiScore(supplier.getRiskHhiScore());
        vo.setPageRankScore(supplier.getRiskPageRankScore());
        vo.setRelationRiskScore(supplier.getRiskRelationScore());
        vo.setLlmScore(supplier.getRiskLlmScore());
        vo.setHhiWeight(supplier.getRiskHhiWeight());
        vo.setPageRankWeight(supplier.getRiskPageRankWeight());
        vo.setRelationRiskWeight(supplier.getRiskRelationWeight());
        vo.setLlmWeight(supplier.getRiskLlmWeight());
        vo.setRiskLevel(supplier.getRiskLevel());
        vo.setLlmReason(supplier.getRiskLlmReason());
        vo.setLlmFallback(supplier.getRiskLlmFallback());
        vo.setComputedAt(toEpochMillis(supplier.getRiskComputedAt()));
        vo.setExpireAt(toEpochMillis(supplier.getRiskExpireAt()));
        vo.setCacheSource("POSTGRES");
        return vo;
    }

    private LocalDateTime toDateTime(Long epochMillis) {
        if (epochMillis == null) {
            return null;
        }
        return LocalDateTime.ofInstant(Instant.ofEpochMilli(epochMillis), ZoneId.systemDefault());
    }

    private Long toEpochMillis(LocalDateTime time) {
        if (time == null) {
            return null;
        }
        return time.atZone(ZoneId.systemDefault()).toInstant().toEpochMilli();
    }
}