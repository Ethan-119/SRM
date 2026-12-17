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
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.stream.Collectors;

/**
 * PG 与 Neo4j 定时对账服务。
 *
 * <p>每 10 分钟对比用户 / 供应商 / 订单 / 资质的 ID 集合：
 * 发现 PG 有、Neo4j 没有，或 Neo4j 有、PG 已不存在时，触发一次全量同步；
 * 默认会先清理 Neo4j 中 PG 已不存在的孤立业务节点，避免删除同步失败留下脏数据。</p>
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class Neo4jSyncReconcileService {

    private final GraphRepository graphRepository;
    private final Neo4jSyncService neo4jSyncService;
    private final SupplierMapper supplierMapper;
    private final OrderMapper orderMapper;
    private final UserMapper userMapper;
    private final SupplierCertMapper supplierCertMapper;

    @Value("${srm.neo4j.reconcile-delete-stale:true}")
    private boolean deleteStale;

    @Scheduled(fixedDelayString = "${srm.neo4j.reconcile-interval-ms:600000}",
            initialDelayString = "${srm.neo4j.reconcile-initial-delay-ms:60000}")
    public void scheduledReconcile() {
        try {
            Map<String, Object> summary = reconcile();
            if (Boolean.TRUE.equals(summary.get("triggered"))) {
                log.info("[Neo4jReconcile] 发现差异并触发全量同步: {}", summary);
            }
        } catch (Exception e) {
            log.warn("[Neo4jReconcile] 定时对账失败（下一轮重试）: {}", e.getMessage());
        }
    }

    /** 对比 PG 与 Neo4j，有差异则清理孤儿节点并触发全量同步，返回差异汇总。 */
    public Map<String, Object> reconcile() {
        Set<Long> pgSupplierIds = supplierMapper.selectList(null).stream()
                .map(Supplier::getId).filter(Objects::nonNull).collect(Collectors.toSet());
        Set<String> pgOrderNos = orderMapper.selectList(null).stream()
                .map(Order::getOrderNo).filter(Objects::nonNull).collect(Collectors.toSet());
        Set<Long> pgUserIds = userMapper.selectList(null).stream()
                .map(User::getId).filter(Objects::nonNull).collect(Collectors.toSet());
        Set<String> pgCertNos = supplierCertMapper.selectList(null).stream()
                .map(SupplierCert::getCertNo).filter(Objects::nonNull).collect(Collectors.toSet());

        Set<Long> neoSupplierIds = queryLongIds("MATCH (s:Supplier) WHERE s.id IS NOT NULL RETURN s.id AS key", "key");
        Set<String> neoOrderNos = queryStringIds(
                "MATCH (o:PurchaseOrder) WHERE o.orderNo IS NOT NULL RETURN o.orderNo AS key", "key");
        Set<Long> neoUserIds = queryLongIds("MATCH (u:User) WHERE u.id IS NOT NULL RETURN u.id AS key", "key");
        Set<String> neoCertNos = queryStringIds(
                "MATCH (c:Cert) WHERE c.certNo IS NOT NULL RETURN c.certNo AS key", "key");

        Set<Long> missingSuppliers = minus(pgSupplierIds, neoSupplierIds);
        Set<Long> staleSuppliers = minus(neoSupplierIds, pgSupplierIds);
        Set<String> missingOrders = minus(pgOrderNos, neoOrderNos);
        Set<String> staleOrders = minus(neoOrderNos, pgOrderNos);
        Set<Long> missingUsers = minus(pgUserIds, neoUserIds);
        Set<Long> staleUsers = minus(neoUserIds, pgUserIds);
        Set<String> missingCerts = minus(pgCertNos, neoCertNos);
        Set<String> staleCerts = minus(neoCertNos, pgCertNos);

        boolean hasDiff = !missingSuppliers.isEmpty() || !staleSuppliers.isEmpty()
                || !missingOrders.isEmpty() || !staleOrders.isEmpty()
                || !missingUsers.isEmpty() || !staleUsers.isEmpty()
                || !missingCerts.isEmpty() || !staleCerts.isEmpty();

        Map<String, Object> summary = new LinkedHashMap<>();
        summary.put("triggered", false);
        summary.put("missingSuppliers", missingSuppliers.size());
        summary.put("staleSuppliers", staleSuppliers.size());
        summary.put("missingOrders", missingOrders.size());
        summary.put("staleOrders", staleOrders.size());
        summary.put("missingUsers", missingUsers.size());
        summary.put("staleUsers", staleUsers.size());
        summary.put("missingCerts", missingCerts.size());
        summary.put("staleCerts", staleCerts.size());
        summary.put("deletedStaleSuppliers", 0);
        summary.put("deletedStaleOrders", 0);
        summary.put("deletedStaleUsers", 0);

        if (!hasDiff) {
            return summary;
        }

        summary.put("triggered", true);
        if (deleteStale) {
            // 先删孤立订单，再删供应商/用户，避免先删供应商导致订单关系提前消失
            deleteStaleOrders(staleOrders);
            deleteStaleSuppliers(staleSuppliers);
            deleteStaleUsers(staleUsers);
            summary.put("deletedStaleOrders", staleOrders.size());
            summary.put("deletedStaleSuppliers", staleSuppliers.size());
            summary.put("deletedStaleUsers", staleUsers.size());
        } else if (!staleSuppliers.isEmpty() || !staleOrders.isEmpty() || !staleUsers.isEmpty()) {
            log.warn("[Neo4jReconcile] 存在孤立 Neo4j 节点，但 reconcile-delete-stale=false，"
                    + "本轮只补齐缺失数据，不删除多余节点: suppliers={} orders={} users={}",
                    staleSuppliers.size(), staleOrders.size(), staleUsers.size());
        }

        // 全量写入 PG 当前数据；syncCert() 内部会清空 Cert 并重建，因此资质无需额外删除
        neo4jSyncService.syncAll();
        summary.put("fullSync", true);
        return summary;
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

    private <T> Set<T> minus(Set<T> left, Set<T> right) {
        Set<T> result = new HashSet<>(left);
        result.removeAll(right);
        return result;
    }
}
