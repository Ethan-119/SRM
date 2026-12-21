package com.srm.modules.cert.service;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.srm.common.util.UserContext;
import com.srm.modules.cert.entity.SupplierCert;
import com.srm.modules.cert.mapper.SupplierCertMapper;
import com.srm.modules.cert.mq.CertGraphSyncPublisher;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;

import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.List;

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

    /** 查询某供应商的全部证书，按过期日期倒序。 */
    public List<SupplierCert> listBySupplier(Long supplierId) {
        return supplierCertMapper.selectList(
                new LambdaQueryWrapper<SupplierCert>()
                        .eq(SupplierCert::getSupplierId, supplierId)
                        .orderByDesc(SupplierCert::getExpireDate));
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
        notifyGraphAfterCommit(previousCertNo, certNo, supplierId, certType, approvedAt);
        return cert;
    }

    private void notifyGraphAfterCommit(String previousCertNo,
                                        String certNo,
                                        Long supplierId,
                                        String certType,
                                        LocalDateTime updateTime) {
        Long operatorId = UserContext.getUserId();
        Runnable action = () -> {
            log.info("[CertPGAudit] AI审核通过已提交PG operatorId={} supplierId={} certType={} certNo={} status={} updateTime={}",
                    operatorId, supplierId, certType, certNo, STATUS_VALID, updateTime);
            // 证书号发生变化时先删除旧 Cert 节点，再增量同步新节点
            if (previousCertNo != null && !previousCertNo.isBlank() && !previousCertNo.equals(certNo)) {
                certGraphSyncPublisher.publishDelete(previousCertNo);
            }
            certGraphSyncPublisher.publishUpsert(List.of(certNo));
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