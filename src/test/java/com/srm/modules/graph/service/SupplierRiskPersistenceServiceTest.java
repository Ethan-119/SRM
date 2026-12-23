package com.srm.modules.graph.service;

import com.srm.modules.graph.vo.SupplierGraphScoreVO;
import com.srm.modules.supplier.entity.Supplier;
import com.srm.modules.supplier.mapper.SupplierMapper;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

import java.time.LocalDateTime;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class SupplierRiskPersistenceServiceTest {

    private final SupplierMapper supplierMapper = mock(SupplierMapper.class);
    private final SupplierRiskPersistenceService service =
            new SupplierRiskPersistenceService(supplierMapper);

    @Test
    void persistsRiskToPostgresOnly() {
        SupplierGraphScoreVO vo = score(9L, 0.82, LocalDateTime.now().plusHours(1));
        when(supplierMapper.updateById(any(Supplier.class))).thenReturn(1);

        assertThat(service.save(vo)).isTrue();

        ArgumentCaptor<Supplier> patchCaptor = ArgumentCaptor.forClass(Supplier.class);
        verify(supplierMapper).updateById(patchCaptor.capture());
        Supplier patch = patchCaptor.getValue();
        assertThat(patch.getRiskScore()).isEqualTo(0.82);
        assertThat(patch.getRiskHhiScore()).isEqualTo(0.71);
        assertThat(patch.getRiskPageRankScore()).isEqualTo(0.35);
        assertThat(patch.getRiskRelationScore()).isEqualTo(0.45);
        assertThat(patch.getRiskRelationWeight()).isEqualTo(0.2);
        assertThat(patch.getRiskLlmScore()).isEqualTo(0.6);
        assertThat(patch.getRiskLevel()).isEqualTo("高风险");
        assertThat(patch.getRiskComputedAt()).isNotNull();
        assertThat(patch.getRiskExpireAt()).isNotNull();
    }

    @Test
    void returnsFalseWhenPostgresWriteFails() {
        SupplierGraphScoreVO vo = score(9L, 0.82, LocalDateTime.now().plusHours(1));
        when(supplierMapper.updateById(any(Supplier.class))).thenReturn(0);

        assertThat(service.save(vo)).isFalse();
    }

    @Test
    void readsFreshRiskScoreFromPostgres() {
        Supplier supplier = new Supplier();
        supplier.setId(9L);
        supplier.setSupplierName("测试供应商");
        supplier.setRiskScore(0.82);
        supplier.setRiskSupplierScore(0.18);
        supplier.setRiskHhiScore(0.71);
        supplier.setRiskPageRankScore(0.35);
        supplier.setRiskRelationScore(0.45);
        supplier.setRiskLlmScore(0.6);
        supplier.setRiskHhiWeight(0.4);
        supplier.setRiskPageRankWeight(0.2);
        supplier.setRiskRelationWeight(0.2);
        supplier.setRiskLlmWeight(0.2);
        supplier.setRiskLevel("高风险");
        supplier.setRiskComputedAt(LocalDateTime.now());
        supplier.setRiskExpireAt(LocalDateTime.now().plusHours(1));
        when(supplierMapper.selectById(9L)).thenReturn(supplier);

        SupplierGraphScoreVO result = service.read(9L);

        assertThat(result).isNotNull();
        assertThat(result.getTotalScore()).isEqualTo(0.82);
        assertThat(result.getRelationRiskScore()).isEqualTo(0.45);
        assertThat(result.getRelationRiskWeight()).isEqualTo(0.2);
        assertThat(result.getRiskLevel()).isEqualTo("高风险");
        assertThat(result.getCacheSource()).isEqualTo("POSTGRES");
    }

    @Test
    void ignoresExpiredRiskScoreInPostgres() {
        Supplier supplier = new Supplier();
        supplier.setId(9L);
        supplier.setRiskScore(0.82);
        supplier.setRiskExpireAt(LocalDateTime.now().minusMinutes(1));
        when(supplierMapper.selectById(9L)).thenReturn(supplier);

        assertThat(service.read(9L)).isNull();
    }

    private SupplierGraphScoreVO score(Long supplierId, double total, LocalDateTime expireAt) {
        SupplierGraphScoreVO vo = new SupplierGraphScoreVO();
        vo.setSupplierId(supplierId);
        vo.setTotalScore(total);
        vo.setSupplierScore(1 - total);
        vo.setHhiScore(0.71);
        vo.setPageRankScore(0.35);
        vo.setRelationRiskScore(0.45);
        vo.setLlmScore(0.6);
        vo.setHhiWeight(0.4);
        vo.setPageRankWeight(0.2);
        vo.setRelationRiskWeight(0.2);
        vo.setLlmWeight(0.2);
        vo.setRiskLevel(total >= 0.70 ? "高风险" : "中风险");
        vo.setLlmReason("测试");
        vo.setLlmFallback(false);
        vo.setComputedAt(System.currentTimeMillis());
        vo.setExpireAt(expireAt.atZone(java.time.ZoneId.systemDefault()).toInstant().toEpochMilli());
        return vo;
    }
}