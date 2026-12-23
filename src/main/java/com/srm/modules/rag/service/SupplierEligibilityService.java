package com.srm.modules.rag.service;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.srm.modules.cert.entity.SupplierCert;
import com.srm.modules.cert.mapper.SupplierCertMapper;
import com.srm.modules.supplier.entity.Supplier;
import com.srm.modules.supplier.mapper.SupplierMapper;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;

import java.time.LocalDate;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

/**
 * 报价/推荐链路的前置合规过滤：以 PostgreSQL 为权威数据源，计算当前可推荐供应商集合。
 *
 * <p>规则：状态为已准入/合作中，且不存在过期或失效证书。该过滤发生在 pgvector 召回之前，
 * 避免先召回不合规文档再事后截断导致有效候选不足。</p>
 */
@Service
@RequiredArgsConstructor
public class SupplierEligibilityService {

    private static final int STATUS_ADMITTED = 2;
    private static final int STATUS_COOPERATING = 3;
    private static final String CERT_STATUS_VALID = "有效";

    private final SupplierMapper supplierMapper;
    private final SupplierCertMapper supplierCertMapper;

    public Set<Long> findEligibleSupplierIds() {
        List<Supplier> activeSuppliers = supplierMapper.selectList(
                new LambdaQueryWrapper<Supplier>()
                        .in(Supplier::getStatus, STATUS_ADMITTED, STATUS_COOPERATING));
        Set<Long> eligible = new HashSet<>();
        for (Supplier supplier : activeSuppliers) {
            if (supplier.getId() != null
                    && (supplier.getStatus() != null
                    && (supplier.getStatus() == STATUS_ADMITTED || supplier.getStatus() == STATUS_COOPERATING))) {
                eligible.add(supplier.getId());
            }
        }
        if (eligible.isEmpty()) {
            return Set.of();
        }

        List<SupplierCert> certs = supplierCertMapper.selectList(
                new LambdaQueryWrapper<SupplierCert>()
                        .in(SupplierCert::getSupplierId, eligible));
        LocalDate today = LocalDate.now();
        Set<Long> invalidSuppliers = new HashSet<>();
        for (SupplierCert cert : certs) {
            if (cert.getSupplierId() == null) {
                continue;
            }
            boolean invalidStatus = cert.getStatus() != null && !CERT_STATUS_VALID.equals(cert.getStatus());
            boolean expired = cert.getExpireDate() != null && cert.getExpireDate().isBefore(today);
            if (invalidStatus || expired) {
                invalidSuppliers.add(cert.getSupplierId());
            }
        }
        eligible.removeAll(invalidSuppliers);
        return eligible;
    }
}
