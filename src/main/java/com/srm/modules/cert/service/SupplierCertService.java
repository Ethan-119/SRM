package com.srm.modules.cert.service;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.srm.common.util.UserContext;
import com.srm.modules.cert.entity.SupplierCert;
import com.srm.modules.cert.mapper.SupplierCertMapper;
import com.srm.modules.cert.mq.CertGraphSyncPublisher;
import com.srm.modules.cert.vo.CertExpiryAlert;
import com.srm.modules.rag.dto.RagDocumentDTO;
import com.srm.modules.rag.mq.RagDocumentSyncPublisher;
import com.srm.modules.rag.service.RagDocumentFactory;
import com.srm.modules.supplier.entity.Supplier;
import com.srm.modules.supplier.mapper.SupplierMapper;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;

import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 供应商资质证书服务（PG 权威数据源）。
 *
 * <p>资质审核通过后的写库遵循最小权限原则：审核结论只能更新 status / update_time；
 * PG 事务提交后再发布图谱增量同步消息，由观察者消费者更新 Neo4j。</p>
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class SupplierCertService {

    private static final String STATUS_VALID = "有效";

    private final SupplierCertMapper supplierCertMapper;
    private final CertGraphSyncPublisher certGraphSyncPublisher;
    private final RagDocumentSyncPublisher ragDocumentSyncPublisher;
    private final RagDocumentFactory ragDocumentFactory;
    private final SupplierMapper supplierMapper;

    /** 查询某供应商的全部证书，按过期日期倒序。 */
    public List<SupplierCert> listBySupplier(Long supplierId) {
        return supplierCertMapper.selectList(
                new LambdaQueryWrapper<SupplierCert>()
                        .eq(SupplierCert::getSupplierId, supplierId)
                        .orderByDesc(SupplierCert::getExpireDate));
    }

    /** 查询未来 N 天内到期且当前有效的证书（PostgreSQL 权威数据）。 */
    public List<CertExpiryAlert> findCertsExpiringInDays(int days) {
        LocalDate today = LocalDate.now();
        LocalDate threshold = today.plusDays(Math.max(0, days));
        List<SupplierCert> certs = supplierCertMapper.selectList(
                        new LambdaQueryWrapper<SupplierCert>()
                                .eq(SupplierCert::getStatus, STATUS_VALID)
                                .ge(SupplierCert::getExpireDate, today)
                                .le(SupplierCert::getExpireDate, threshold))
                .stream()
                .filter(cert -> STATUS_VALID.equals(cert.getStatus()))
                .filter(cert -> cert.getExpireDate() != null
                        && !cert.getExpireDate().isBefore(today)
                        && !cert.getExpireDate().isAfter(threshold))
                .toList();
        if (certs.isEmpty()) {
            return List.of();
        }
        List<Long> supplierIds = certs.stream()
                .map(SupplierCert::getSupplierId)
                .filter(id -> id != null)
                .distinct()
                .toList();
        Map<Long, String> supplierNames = new LinkedHashMap<>();
        if (!supplierIds.isEmpty()) {
            for (Supplier supplier : supplierMapper.selectBatchIds(supplierIds)) {
                supplierNames.put(supplier.getId(),
                        supplier.getSupplierName() == null ? "未知供应商" : supplier.getSupplierName());
            }
        }
        return certs.stream().map(cert -> {
            CertExpiryAlert alert = new CertExpiryAlert();
            alert.setSupplierId(cert.getSupplierId());
            alert.setSupplierName(supplierNames.getOrDefault(cert.getSupplierId(), "未知供应商"));
            alert.setCertType(cert.getCertType());
            alert.setCertNo(cert.getCertNo());
            alert.setExpireDate(cert.getExpireDate());
            return alert;
        }).toList();
    }

    /** 查询存在过期/失效证书的供应商 ID（PostgreSQL 权威数据）。 */
    public List<Long> findSuppliersWithExpiredCerts() {
        LocalDate today = LocalDate.now();
        List<SupplierCert> certs = supplierCertMapper.selectList(
                        new LambdaQueryWrapper<SupplierCert>()
                                .and(w -> w.eq(SupplierCert::getStatus, "过期")
                                        .or()
                                        .lt(SupplierCert::getExpireDate, today)))
                .stream()
                .filter(cert -> "过期".equals(cert.getStatus())
                        || (cert.getExpireDate() != null && cert.getExpireDate().isBefore(today)))
                .toList();
        return certs.stream()
                .map(SupplierCert::getSupplierId)
                .filter(id -> id != null)
                .distinct()
                .toList();
    }
    /**
     * AI 审核通过后落库：
     * <ol>
     *   <li>查不到证书时插入供应商提交的数据；已存在时只更新提交内容字段；</li>
     *   <li>审核结论通过专用 SQL 只更新 status 和 update_time，防止越权覆盖其他字段；</li>
     *   <li>打印审计日志；</li>
     *   <li>PG 事务提交后发布 certNo 增量同步消息，由监听器更新 Neo4j。</li>
     * </ol>
     */
    @Transactional
    public SupplierCert approveAfterReview(Long supplierId,
                                           String certType,
                                           String certNo,
                                           LocalDate expireDate) {
        if (supplierId == null || certType == null || certType.isBlank()
                || certNo == null || certNo.isBlank() || expireDate == null) {
            throw new IllegalArgumentException("资质审核落库参数不完整");
        }
        if (!expireDate.isAfter(LocalDate.now())) {
            throw new IllegalArgumentException("资质新有效期必须晚于今天");
        }

        LocalDateTime now = LocalDateTime.now();
        SupplierCert existing = supplierCertMapper.selectOne(
                new LambdaQueryWrapper<SupplierCert>()
                        .eq(SupplierCert::getSupplierId, supplierId)
                        .eq(SupplierCert::getCertType, certType));

        String previousCertNo = existing == null ? null : existing.getCertNo();
        SupplierCert cert;
        if (existing == null) {
            cert = new SupplierCert();
            cert.setSupplierId(supplierId);
            cert.setCertType(certType);
            cert.setCertNo(certNo);
            cert.setIssueDate(LocalDate.now());
            cert.setExpireDate(expireDate);
            supplierCertMapper.insert(cert);
        } else {
            int updated = supplierCertMapper.updateSubmittedContent(
                    existing.getId(), certNo, expireDate, now);
            if (updated != 1) {
                throw new IllegalStateException("资质提交内容更新失败 supplierId=" + supplierId + ", certType=" + certType);
            }
            cert = existing;
            cert.setCertNo(certNo);
            cert.setExpireDate(expireDate);
        }

        LocalDateTime approvedAt = LocalDateTime.now();
        int approved = supplierCertMapper.updateReviewStatus(cert.getId(), STATUS_VALID, approvedAt);
        if (approved != 1) {
            throw new IllegalStateException("资质审核状态更新失败 certNo=" + certNo);
        }
        cert.setStatus(STATUS_VALID);
        cert.setUpdateTime(approvedAt);

        // PG 事务提交成功后：先写审计日志，再通知图谱，避免消费者读到未提交数据或误记失败写入
        notifyGraphAfterCommit(previousCertNo, cert, supplierId, certType, approvedAt);
        return cert;
    }

    private void notifyGraphAfterCommit(String previousCertNo,
                                        SupplierCert cert,
                                        Long supplierId,
                                        String certType,
                                        LocalDateTime updateTime) {
        String certNo = cert.getCertNo();
        Long operatorId = UserContext.getUserId();
        Runnable action = () -> {
            log.info("[CertPGAudit] AI审核通过已提交PG operatorId={} supplierId={} certType={} certNo={} status={} updateTime={}",
                    operatorId, supplierId, certType, certNo, STATUS_VALID, updateTime);
            // 证书号发生变化时先删除旧 Cert 节点，再增量同步新节点
            if (previousCertNo != null && !previousCertNo.isBlank() && !previousCertNo.equals(certNo)) {
                certGraphSyncPublisher.publishDelete(previousCertNo);
                ragDocumentSyncPublisher.publishDelete("cert-" + previousCertNo);
            }
            certGraphSyncPublisher.publishUpsert(List.of(certNo));
            Supplier supplier = supplierMapper.selectById(supplierId);
            String supplierName = supplier == null ? "未知供应商" : supplier.getSupplierName();
            RagDocumentDTO ragDoc = ragDocumentFactory.certDoc(cert, supplierName);
            ragDocumentSyncPublisher.publishUpsert(ragDoc);
        };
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
}