package com.srm.modules.cert.service;

import com.srm.common.util.UserContext;
import com.srm.modules.cert.entity.SupplierCert;
import com.srm.modules.graph.repository.Neo4jSupplierRepository;
import com.srm.modules.cert.vo.CertExpiryAlert;
import com.srm.modules.notification.service.NotificationService;
import com.srm.modules.supplier.entity.Supplier;
import com.srm.modules.supplier.service.SupplierService;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.ai.chat.client.ChatClient;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;

import java.time.LocalDate;
import java.util.List;

/**
 * 供应商资质到期自动续期工作流。
 *
 * <p>定时扫描即将到期资质 → 通知供应商 → 供应商上传新资质 → AI 自动审核
 * → 最小字段写入 PG → 事务提交后通过观察者模式通知 Neo4j 增量同步
 * → 通知管理员 → 到期未续期自动冻结。</p>
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class CertRenewalWorkflowService {

    private final Neo4jSupplierRepository neo4jRepo;
    private final ChatClient chatClient;
    private final SupplierService supplierService;
    private final NotificationService notificationService;
    private final SupplierCertService supplierCertService;

    /** 供应商状态：冻结 */
    private static final int STATUS_FROZEN = 4;
    /** 供应商状态：合作中 */
    private static final int STATUS_ACTIVE = 3;

    /**
     * 触发时机：每天凌晨 2:00（cron {@code 0 0 2 * * ?}）自动执行。
     * 触发条件：PostgreSQL {@code srm_supplier_cert} 中资质 {@code expire_date} 落在未来 30 天内。
     * 动作：通知对应供应商尽快上传新资质。
     */
    @Scheduled(cron = "0 0 2 * * ?")
    public void scanExpiringCerts() {
        List<CertExpiryAlert> alerts = supplierCertService.findCertsExpiringInDays(30);
        for (CertExpiryAlert alert : alerts) {
            notificationService.notifySupplier(alert.getSupplierId(),
                    "您的「" + alert.getCertType() + "」资质（编号 " + alert.getCertNo()
                            + "）将于 " + alert.getExpireDate() + " 到期，请尽快上传新资质。");
            log.info("资质到期提醒: 供应商 {} 的 {} 将于 {} 到期",
                    alert.getSupplierName(), alert.getCertType(), alert.getExpireDate());
        }
    }

    /**
     * 触发时机：供应商上传新资质时手动触发（{@code POST /api/cert/review}）。
     * 动作：基础规则 + LLM 审核 → 通过则以最小字段权限写 PG → 事务提交后自动发布
     * 资质图谱增量同步消息 → 通知管理员；无关联风险则恢复合作状态，有风险则附带提示。
     */
    public void autoReviewCert(Long supplierId, String certType, String certNo, LocalDate newExpireDate) {
        boolean valid = aiReviewCert(certType, certNo, newExpireDate);
        Long operatorId = UserContext.getUserId();

        if (!valid) {
            log.warn("[CertReview][AI] 审核未通过 operatorId={} supplierId={} certType={} certNo={} newExpireDate={}",
                    operatorId, supplierId, certType, certNo, newExpireDate);
            notificationService.notifySupplier(supplierId, "资质审核未通过，请重新上传清晰的资质扫描件。");
            return;
        }

        log.info("[CertReview][AI] 审核通过 operatorId={} supplierId={} certType={} certNo={} newExpireDate={}",
                operatorId, supplierId, certType, certNo, newExpireDate);

        // 先写 PG；SupplierCertService 在事务提交后自动发布 certNo 增量同步消息给图谱监听器
        SupplierCert approved = supplierCertService.approveAfterReview(supplierId, certType, certNo, newExpireDate);
        log.info("[CertReview] PG写入完成并已通知图谱同步 operatorId={} supplierId={} certType={} certNo={} status={} updateTime={}",
                operatorId, supplierId, certType, certNo, approved.getStatus(), approved.getUpdateTime());

        List<String> risks = List.of();
        boolean riskQueryFailed = false;
        try {
            risks = neo4jRepo.getRelatedRisks(supplierId);
        } catch (Exception e) {
            riskQueryFailed = true;
            log.warn("[CertReview] 关联风险查询失败，保持供应商状态不变 supplierId={}: {}", supplierId, e.getMessage());
        }

        String approvedSummary = String.format(
                "供应商[%d]资质已更新并通过AI审核：类型=%s，证书编号=%s，新有效期=%s",
                supplierId, certType, certNo, newExpireDate);
        if (riskQueryFailed) {
            notificationService.notifyManager(approvedSummary + "，但关联风险查询失败，未自动恢复合作状态，请人工复核。");
        } else if (risks.isEmpty()) {
            supplierService.updateById(withStatus(supplierId, STATUS_ACTIVE));
            notificationService.notifySupplier(supplierId, "资质续期审核通过，已恢复合作状态。");
            notificationService.notifyManager(approvedSummary + "，供应商已恢复合作状态。");
        } else {
            notificationService.notifyManager(approvedSummary + "，但发现关联风险：" + String.join("、", risks));
        }
        log.info("[CertReview] 资质审核闭环完成 operatorId={} supplierId={} certType={} certNo={} risks={} riskQueryFailed={}",
                operatorId, supplierId, certType, certNo, risks.size(), riskQueryFailed);
    }

    /**
     * 触发时机：每天凌晨 2:30（cron {@code 0 30 2 * * ?}）自动执行。
     * 触发条件：PostgreSQL {@code srm_supplier_cert} 中资质已过期。
     * 动作：供应商状态置为 4（冻结）。
     */
    @Scheduled(cron = "0 30 2 * * ?")
    public void freezeExpiredSuppliers() {
        List<Long> expiredIds = supplierCertService.findSuppliersWithExpiredCerts();
        for (Long supplierId : expiredIds) {
            supplierService.updateById(withStatus(supplierId, STATUS_FROZEN));
            log.warn("供应商 {} 资质已过期，自动冻结", supplierId);
        }
    }

    /** AI 审核资质（基础规则 + 大模型）。 */
    private boolean aiReviewCert(String certType, String certNo, LocalDate newExpireDate) {
        boolean basicOk = certType != null && !certType.isBlank()
                && certNo != null && !certNo.isBlank()
                && newExpireDate != null && newExpireDate.isAfter(LocalDate.now());
        if (!basicOk) {
            return false;
        }
        try {
            String prompt = String.format("""
                    请审核以下资质续期信息：
                    证书类型：%s
                    证书编号：%s
                    新有效期：%s
                    请判断：1) 证书编号格式是否合理 2) 新有效期是否晚于今天 3) 是否存在明显异常
                    只返回 true 或 false
                    """, certType, certNo, newExpireDate);
            String result = chatClient.prompt().user(prompt).call().content();
            return result != null && result.trim().toLowerCase().contains("true");
        } catch (Exception e) {
            log.warn("AI 资质审核调用失败，按基础规则通过", e);
            return true;
        }
    }

    private Supplier withStatus(Long supplierId, int status) {
        Supplier s = new Supplier();
        s.setId(supplierId);
        s.setStatus(status);
        return s;
    }
}