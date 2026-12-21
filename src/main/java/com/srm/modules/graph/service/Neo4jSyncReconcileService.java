package com.srm.modules.graph.service;

import com.srm.modules.cert.entity.SupplierCert;
import com.srm.modules.cert.mapper.SupplierCertMapper;
import com.srm.modules.graph.repository.GraphRepository;
import com.srm.modules.order.entity.Order;
import com.srm.modules.order.mapper.OrderMapper;
import com.srm.modules.supplier.entity.Supplier;
import com.srm.modules.supplier.mapper.SupplierMapper;
import com.srm.modules.user.entity.User;
import com.srm.modules.user.mapper.UserMapper;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.neo4j.driver.Record;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;

import java.util.ArrayList;
import java.util.Collection;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.TreeSet;
import java.util.stream.Collectors;

/**
 * PG 与 Neo4j 定时对账服务。
 *
 * <p>每天对比用户 / 供应商 / 订单 / 资质 ID 集合：</p>
 * <ul>
 *   <li>小范围差异按 missing/stale 精准增量修复，避免一次差异就空跑全量同步；</li>
 *   <li>仅当缺失节点同时达到绝对数量和比例阈值时，才执行 fullSync 兜底；</li>
 *   <li>修复后回查 Neo4j 验证是否收敛，并输出具体差异 ID 便于排查。</li>
 * </ul>
 *
 * <p>默认会清理 Neo4j 中 PG 已不存在的孤立业务节点，避免删除同步失败留下脏数据。</p>
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class Neo4jSyncReconcileService {

    private static final int LOG_ID_LIMIT = 50;

    private final GraphRepository graphRepository;
    private final Neo4jSyncService neo4jSyncService;
    private final SupplierMapper supplierMapper;
    private final OrderMapper orderMapper;
    private final UserMapper userMapper;
    private final SupplierCertMapper supplierCertMapper;

    @Value("${srm.neo4j.reconcile-delete-stale:true}")
    private boolean deleteStale;

    @Value("${srm.neo4j.reconcile-full-sync-min-diff:50}")
    private int fullSyncMinDiff;

    @Value("${srm.neo4j.reconcile-full-sync-ratio:0.3}")
    private double fullSyncRatio;

    @Scheduled(fixedDelayString = "${srm.neo4j.reconcile-interval-ms:86400000}",
            initialDelayString = "${srm.neo4j.reconcile-initial-delay-ms:60000}")
    public void scheduledReconcile() {
        try {
            Map<String, Object> summary = reconcile();
            if (Boolean.TRUE.equals(summary.get("triggered"))) {
                log.info("[Neo4jReconcile] 对账处置完成: mode={} converged={} summary={}",
                        summary.get("mode"), summary.get("converged"), summary);
            }
        } catch (Exception e) {
            log.warn("[Neo4jReconcile] 定时对账失败（下一轮重试）: {}", e.getMessage());
        }
    }

    /**
     * 对比 PG 与 Neo4j：小差异精准增量修复，大面积缺失才兜底 fullSync，并在修复后校验收敛。
     */
    public Map<String, Object> reconcile() {
        Set<Long> pgSupplierIds = supplierMapper.selectList(null).stream()
                .map(Supplier::getId).filter(Objects::nonNull).collect(Collectors.toSet());
        Set<String> pgOrderNos = orderMapper.selectList(null).stream()
                .map(Order::getOrderNo).filter(Objects::nonNull).collect(Collectors.toSet());
        Set<Long> pgUserIds = userMapper.selectList(null).stream()
                .map(User::getId).filter(Objects::nonNull).collect(Collectors.toSet());
        Set<String> pgCertNos = supplierCertMapper.selectList(null).stream()
                .map(SupplierCert::getCertNo).filter(Objects::nonNull).collect(Collectors.toSet());

        Neo4jIds neoIds = loadNeo4jIds();
        DiffSnapshot diff = diff(pgSupplierIds, pgOrderNos, pgUserIds, pgCertNos, neoIds);
        Map<String, Object> summary = baseSummary(diff);
        if (!diff.hasDiff()) {
            return summary;
        }

        summary.put("triggered", true);
        log.info("[Neo4jReconcile] 检测到图谱差异: {}", describeDiff(diff));

        int pgTotal = pgSupplierIds.size() + pgOrderNos.size() + pgUserIds.size() + pgCertNos.size();
        int neoTotal = neoIds.total();
        int diffTotal = diff.total();
        double diffRatio = (pgTotal + neoTotal) == 0 ? 0.0 : (double) diffTotal / (pgTotal + neoTotal);
        boolean fullSync = shouldFullSync(diff, pgTotal);
        summary.put("diffCount", diffTotal);
        summary.put("diffRatio", round4(diffRatio));
        summary.put("mode", fullSync ? "FULL" : (diff.missingCount() > 0 || deleteStale ? "INCREMENTAL" : "STALE_ONLY"));

        if (deleteStale) {
            // 先删孤立订单，再删孤立资质 / 供应商 / 用户，避免删除顺序造成多余扫描
            deleteStaleOrders(diff.staleOrders());
            deleteStaleCerts(diff.staleCerts());
            deleteStaleSuppliers(diff.staleSuppliers());
            deleteStaleUsers(diff.staleUsers());
            summary.put("deletedStaleOrders", diff.staleOrders().size());
            summary.put("deletedStaleCerts", diff.staleCerts().size());
            summary.put("deletedStaleSuppliers", diff.staleSuppliers().size());
            summary.put("deletedStaleUsers", diff.staleUsers().size());
        } else if (diff.staleCount() > 0) {
            log.warn("[Neo4jReconcile] reconcile-delete-stale=false，本轮保留孤立节点: "
                            + "staleUsers={} staleSuppliers={} staleOrders={} staleCerts={}",
                    diff.staleUsers().size(), diff.staleSuppliers().size(),
                    diff.staleOrders().size(), diff.staleCerts().size());
        }

        if (fullSync) {
            log.info("[Neo4jReconcile] 缺失节点达到兜底阈值，执行 fullSync: missing={} minDiff={} ratio={}",
                    diff.missingCount(), Math.max(1, fullSyncMinDiff), round4(fullSyncRatio));
            neo4jSyncService.syncAll();
            summary.put("fullSync", true);
        } else {
            if (diff.missingCount() > 0) {
                incrementalRepair(diff);
            }
            summary.put("incremental", diff.missingCount() > 0 || (deleteStale && diff.staleCount() > 0));
        }

        Neo4jIds after = loadNeo4jIds();
        DiffSnapshot remaining = diff(pgSupplierIds, pgOrderNos, pgUserIds, pgCertNos, after);
        summary.put("converged", !remaining.hasDiff());
        summary.put("remainingDiffCount", remaining.total());
        summary.put("remainingMissingSuppliers", remaining.missingSuppliers().size());
        summary.put("remainingStaleSuppliers", remaining.staleSuppliers().size());
        summary.put("remainingMissingOrders", remaining.missingOrders().size());
        summary.put("remainingStaleOrders", remaining.staleOrders().size());
        summary.put("remainingMissingUsers", remaining.missingUsers().size());
        summary.put("remainingStaleUsers", remaining.staleUsers().size());
        summary.put("remainingMissingCerts", remaining.missingCerts().size());
        summary.put("remainingStaleCerts", remaining.staleCerts().size());

        if (remaining.hasDiff()) {
            log.warn("[Neo4jReconcile] 对账未收敛 mode={} 剩余差异: {}",
                    summary.get("mode"), describeDiff(remaining));
        } else {
            log.info("[Neo4jReconcile] 对账已收敛 mode={}", summary.get("mode"));
        }
        return summary;
    }

    /** 仅修复本轮发现的缺失节点，避免单个 staleUser 触发全量重建。 */
    private void incrementalRepair(DiffSnapshot diff) {
        if (!diff.missingUsers().isEmpty()) {
            neo4jSyncService.syncUsersByIds(diff.missingUsers());
        }
        if (!diff.missingSuppliers().isEmpty()) {
            neo4jSyncService.syncSuppliers(new ArrayList<>(diff.missingSuppliers()));
        }
        // 供应商恢复后，补齐其证书关系和关联订单关系
        if (!diff.missingSuppliers().isEmpty()) {
            neo4jSyncService.syncCertsBySupplierIds(diff.missingSuppliers());
        }
        if (!diff.missingCerts().isEmpty()) {
            neo4jSyncService.syncCertsByCertNos(diff.missingCerts());
        }
        // 用户 / 供应商恢复后，重算受影响订单关系；订单同步只 MATCH 依赖节点，不复活 stale 节点
        if (!diff.missingUsers().isEmpty() || !diff.missingSuppliers().isEmpty()) {
            neo4jSyncService.syncOrdersAffectedBy(diff.missingUsers(), diff.missingSuppliers());
        }
        if (!diff.missingOrders().isEmpty()) {
            neo4jSyncService.syncOrdersByOrderNos(diff.missingOrders());
        }
    }

    /** 只有缺失节点数量与占比同时达到阈值时才触发全量同步；stale 删除始终精准处理。 */
    private boolean shouldFullSync(DiffSnapshot diff, int pgTotal) {
        int missing = diff.missingCount();
        if (missing == 0 || pgTotal <= 0) {
            return false;
        }
        int minDiff = Math.max(1, fullSyncMinDiff);
        double ratioThreshold = Math.max(0.0, Math.min(1.0, fullSyncRatio));
        double missingRatio = (double) missing / pgTotal;
        return missing >= minDiff && missingRatio >= ratioThreshold;
    }

    private Map<String, Object> baseSummary(DiffSnapshot diff) {
        Map<String, Object> summary = new LinkedHashMap<>();
        summary.put("triggered", false);
        summary.put("mode", "NONE");
        summary.put("fullSync", false);
        summary.put("incremental", false);
        summary.put("converged", !diff.hasDiff());
        summary.put("diffCount", diff.total());
        summary.put("diffRatio", 0.0);
        summary.put("missingSuppliers", diff.missingSuppliers().size());
        summary.put("staleSuppliers", diff.staleSuppliers().size());
        summary.put("missingOrders", diff.missingOrders().size());
        summary.put("staleOrders", diff.staleOrders().size());
        summary.put("missingUsers", diff.missingUsers().size());
        summary.put("staleUsers", diff.staleUsers().size());
        summary.put("missingCerts", diff.missingCerts().size());
        summary.put("staleCerts", diff.staleCerts().size());
        summary.put("deletedStaleSuppliers", 0);
        summary.put("deletedStaleOrders", 0);
        summary.put("deletedStaleUsers", 0);
        summary.put("deletedStaleCerts", 0);
        return summary;
    }

    private Neo4jIds loadNeo4jIds() {
        return new Neo4jIds(
                queryLongIds("MATCH (s:Supplier) WHERE s.id IS NOT NULL RETURN s.id AS key", "key"),
                queryStringIds("MATCH (o:PurchaseOrder) WHERE o.orderNo IS NOT NULL RETURN o.orderNo AS key", "key"),
                queryLongIds("MATCH (u:User) WHERE u.id IS NOT NULL RETURN u.id AS key", "key"),
                queryStringIds("MATCH (c:Cert) WHERE c.certNo IS NOT NULL RETURN c.certNo AS key", "key")
        );
    }

    private DiffSnapshot diff(Set<Long> pgSupplierIds, Set<String> pgOrderNos,
                              Set<Long> pgUserIds, Set<String> pgCertNos, Neo4jIds neoIds) {
        return new DiffSnapshot(
                minus(pgSupplierIds, neoIds.supplierIds()),
                minus(neoIds.supplierIds(), pgSupplierIds),
                minus(pgOrderNos, neoIds.orderNos()),
                minus(neoIds.orderNos(), pgOrderNos),
                minus(pgUserIds, neoIds.userIds()),
                minus(neoIds.userIds(), pgUserIds),
                minus(pgCertNos, neoIds.certNos()),
                minus(neoIds.certNos(), pgCertNos)
        );
    }

    private String describeDiff(DiffSnapshot diff) {
        return "missingUsers=" + formatIds(diff.missingUsers())
                + " missingSuppliers=" + formatIds(diff.missingSuppliers())
                + " missingOrders=" + formatIds(diff.missingOrders())
                + " missingCerts=" + formatIds(diff.missingCerts())
                + " staleUsers=" + formatIds(diff.staleUsers())
                + " staleSuppliers=" + formatIds(diff.staleSuppliers())
                + " staleOrders=" + formatIds(diff.staleOrders())
                + " staleCerts=" + formatIds(diff.staleCerts());
    }

    private String formatIds(Collection<?> ids) {
        if (ids == null || ids.isEmpty()) {
            return "[]";
        }
        List<String> values = ids.stream().map(String::valueOf).sorted().limit(LOG_ID_LIMIT).toList();
        String suffix = ids.size() > LOG_ID_LIMIT ? ", ... (+" + (ids.size() - LOG_ID_LIMIT) + ")" : "";
        return "[" + String.join(", ", values) + suffix + "]";
    }

    private Set<Long> queryLongIds(String cypher, String key) {
        Set<Long> result = new HashSet<>();
        for (Record r : graphRepository.query(cypher)) {
            org.neo4j.driver.Value v = r.get(key);
            if (v != null && !v.isNull()) {
                result.add(v.asLong());
            }
        }
        return result;
    }

    private Set<String> queryStringIds(String cypher, String key) {
        Set<String> result = new HashSet<>();
        for (Record r : graphRepository.query(cypher)) {
            org.neo4j.driver.Value v = r.get(key);
            if (v != null && !v.isNull()) {
                result.add(v.asString());
            }
        }
        return result;
    }

    private void deleteStaleSuppliers(Set<Long> ids) {
        if (ids.isEmpty()) {
            return;
        }
        graphRepository.write("""
                UNWIND $ids AS id
                MATCH (s:Supplier {id: id})
                DETACH DELETE s
                """, Map.of("ids", new ArrayList<>(ids)));
    }

    private void deleteStaleOrders(Set<String> orderNos) {
        if (orderNos.isEmpty()) {
            return;
        }
        graphRepository.write("""
                UNWIND $orderNos AS orderNo
                MATCH (po:PurchaseOrder {orderNo: orderNo})
                DETACH DELETE po
                """, Map.of("orderNos", new ArrayList<>(orderNos)));
    }

    private void deleteStaleUsers(Set<Long> ids) {
        if (ids.isEmpty()) {
            return;
        }
        graphRepository.write("""
                UNWIND $ids AS id
                MATCH (u:User {id: id})
                DETACH DELETE u
                """, Map.of("ids", new ArrayList<>(ids)));
    }

    private void deleteStaleCerts(Set<String> certNos) {
        if (certNos.isEmpty()) {
            return;
        }
        graphRepository.write("""
                UNWIND $certNos AS certNo
                MATCH (c:Cert {certNo: certNo})
                DETACH DELETE c
                """, Map.of("certNos", new ArrayList<>(certNos)));
    }

    private <T extends Comparable<T>> Set<T> minus(Set<T> left, Set<T> right) {
        Set<T> result = new TreeSet<>(left);
        result.removeAll(right);
        return result;
    }

    private static double round4(double v) {
        return Math.round(v * 10000.0) / 10000.0;
    }

    private record Neo4jIds(Set<Long> supplierIds,
                            Set<String> orderNos,
                            Set<Long> userIds,
                            Set<String> certNos) {
        int total() {
            return supplierIds.size() + orderNos.size() + userIds.size() + certNos.size();
        }
    }

    private record DiffSnapshot(Set<Long> missingSuppliers,
                                Set<Long> staleSuppliers,
                                Set<String> missingOrders,
                                Set<String> staleOrders,
                                Set<Long> missingUsers,
                                Set<Long> staleUsers,
                                Set<String> missingCerts,
                                Set<String> staleCerts) {
        int missingCount() {
            return missingSuppliers.size() + missingOrders.size() + missingUsers.size() + missingCerts.size();
        }

        int staleCount() {
            return staleSuppliers.size() + staleOrders.size() + staleUsers.size() + staleCerts.size();
        }

        int total() {
            return missingCount() + staleCount();
        }

        boolean hasDiff() {
            return total() > 0;
        }
    }
}