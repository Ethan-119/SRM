package com.srm.modules.graph.service;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.srm.modules.cert.entity.SupplierCert;
import com.srm.modules.cert.mapper.SupplierCertMapper;
import com.srm.modules.graph.repository.GraphRepository;
import com.srm.modules.order.entity.Order;
import com.srm.modules.order.mapper.OrderMapper;
import com.srm.modules.supplier.entity.Supplier;
import com.srm.modules.supplier.mapper.SupplierMapper;
import com.srm.modules.system.entity.DictItem;
import com.srm.modules.system.mapper.DictItemMapper;
import com.srm.modules.user.entity.User;
import com.srm.modules.user.mapper.UserMapper;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;

import java.util.Collection;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.stream.Collectors;

/**
 * 业务库（PostgreSQL）→ Neo4j 图谱同步服务。
 *
 * <p>把供应商 / 用户 / 采购订单从业务库以幂等方式（MERGE）同步进图谱，
 * 解决图谱数据与业务数据割裂的问题。供应商 id 与业务库 srm_supplier.id 对齐。</p>
 *
 * <p>注意：物料供应关系（SUPPLIES 的 moq/leadTime）在业务库中无直接字段，
 * 仍由 seed.cypher 演示数据提供；本服务同步供应商 / 用户 / 订单及其基础关系。</p>
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class Neo4jSyncService {

    private static final Map<Integer, String> STATUS_MAP = Map.of(
            0, "注册", 1, "待审核", 2, "已准入", 3, "合作中", 4, "冻结", 5, "黑名单");
    private static final Map<Integer, String> CREDIT_MAP = Map.of(
            3, "AAA", 2, "AA", 1, "A");

    private final GraphRepository graphRepository;
    private final SupplierMapper supplierMapper;
    private final OrderMapper orderMapper;
    private final DictItemMapper dictItemMapper;
    private final UserMapper userMapper;
    private final SupplierCertMapper supplierCertMapper;

    /** 全量同步，返回各实体同步条数。 */
    public Map<String, Integer> syncAll() {
        int users = syncUsers();
        int suppliers = syncSuppliers();
        int certs = syncCert();
        int orders = syncOrders();
        log.info("[Neo4jSync] 同步完成 users={} suppliers={} certs={} orders={}", users, suppliers, certs, orders);
        return Map.of("users", users, "suppliers", suppliers, "certs", certs, "orders", orders);
    }

    // ==================== 用户 ====================

    public int syncUsers() {
        List<User> users = userMapper.selectList(null);
        for (User u : users) {
            syncUserNode(u);
        }
        log.info("[Neo4jSync] 同步用户 {} 个", users.size());
        return users.size();
    }

    /** 按用户 ID 精准增量同步，供对账修复使用。 */
    public void syncUsersByIds(Collection<Long> userIds) {
        if (userIds == null || userIds.isEmpty()) {
            return;
        }
        List<Long> ids = userIds.stream().filter(Objects::nonNull).distinct().toList();
        if (ids.isEmpty()) {
            return;
        }
        for (User user : userMapper.selectBatchIds(ids)) {
            syncUserNode(user);
        }
    }

    private void syncUserNode(User u) {
        graphRepository.write("""
                MERGE (n:User {id: $id})
                SET n.name = $name, n.dept = $dept
                """, Map.of(
                "id", u.getId(),
                "name", u.getRealName() == null ? "" : u.getRealName(),
                "dept", u.getDepartment() == null ? "" : u.getDepartment()));
    }

    // ==================== 供应商 ====================

    public int syncSuppliers() {
        List<Supplier> suppliers = supplierMapper.selectList(null);
        Map<String, String> regionCodeMap = loadRegionCodeMap();
        for (Supplier s : suppliers) {
            syncSupplierNode(s, regionCodeMap);
        }
        log.info("[Neo4jSync] 同步供应商 {} 家", suppliers.size());
        return suppliers.size();
    }

    /**
     * 增量同步单个供应商：PG 新增/更新供应商后立即调用。
     * 重读 PG 全量字段，避免 Controller 只传变更字段时图谱写入不完整。
     */
    public void syncSupplier(Long supplierId) {
        if (supplierId == null) {
            return;
        }
        Supplier supplier = supplierMapper.selectById(supplierId);
        if (supplier == null) {
            deleteSupplier(supplierId);
            return;
        }
        Map<String, String> regionCodeMap = (supplier.getRegion() == null || supplier.getRegion().isBlank())
                ? Map.of() : loadRegionCodeMap();
        syncSupplierNode(supplier, regionCodeMap);
    }

    /**
     * 批量增量同步供应商：PG 用一次 selectBatchIds 查询、地区字典只查一次，
     * 再逐个 MERGE Supplier 节点；适合批量新增 MQ 消息。
     */
    public void syncSuppliers(List<Long> supplierIds) {
        if (supplierIds == null || supplierIds.isEmpty()) {
            return;
        }
        List<Long> ids = supplierIds.stream().filter(Objects::nonNull).distinct().toList();
        if (ids.isEmpty()) {
            return;
        }
        List<Supplier> suppliers = supplierMapper.selectBatchIds(ids);
        boolean hasRegion = suppliers.stream()
                .anyMatch(s -> s.getRegion() != null && !s.getRegion().isBlank());
        Map<String, String> regionCodeMap = hasRegion ? loadRegionCodeMap() : Map.of();
        Set<Long> found = new HashSet<>();
        for (Supplier supplier : suppliers) {
            found.add(supplier.getId());
            syncSupplierNode(supplier, regionCodeMap);
        }
        // 消息里有、PG 已不存在的供应商，按删除处理，避免重复入队
        for (Long id : ids) {
            if (!found.contains(id)) {
                deleteSupplier(id);
            }
        }
    }

    /** 增量删除供应商节点及其所有图谱关系（Region/Material/Cert 等共享节点不删除）。 */
    public void deleteSupplier(Long supplierId) {
        if (supplierId == null) {
            return;
        }
        graphRepository.write("""
                MATCH (s:Supplier {id: $id})
                DETACH DELETE s
                """, Map.of("id", supplierId));
    }

    private void syncSupplierNode(Supplier s, Map<String, String> regionCodeMap) {
        Map<String, Object> params = new LinkedHashMap<>();
        params.put("id", s.getId());
        params.put("name", s.getSupplierName());
        params.put("status", STATUS_MAP.getOrDefault(s.getStatus(), "注册"));
        params.put("statusCode", s.getStatus() == null ? 0 : s.getStatus());
        params.put("creditLevel", CREDIT_MAP.getOrDefault(s.getQualificationLevel(), "A"));
        params.put("category", s.getMainCategory() == null ? "" : s.getMainCategory());

        graphRepository.write("""
                MERGE (n:Supplier {id: $id})
                SET n.name = $name, n.status = $status, n.statusCode = $statusCode,
                    n.creditLevel = $creditLevel, n.mainCategory = $category
                """, params);

        // 先清理旧地域关系，避免供应商变更地区后图谱中残留多条 LOCATED_IN
        graphRepository.write("""
                MATCH (n:Supplier {id: $id})-[r:LOCATED_IN]->()
                DELETE r
                """, Map.of("id", s.getId()));

        // 地域归属（优先按字典 code 对齐 seed 的 Region，保证不产生重复节点）
        if (s.getRegion() == null || s.getRegion().isBlank()) {
            return;
        }
        String code = regionCodeMap.get(s.getRegion());
        if (code != null) {
            graphRepository.write("""
                    MATCH (n:Supplier {id: $id})
                    MERGE (r:Region {code: $code}) SET r.name = $name
                    MERGE (n)-[:LOCATED_IN]->(r)
                    """, Map.of("id", s.getId(), "code", code, "name", s.getRegion()));
        } else {
            graphRepository.write("""
                    MATCH (n:Supplier {id: $id})
                    MERGE (r:Region {name: $name})
                    MERGE (n)-[:LOCATED_IN]->(r)
                    """, Map.of("id", s.getId(), "name", s.getRegion()));
        }
    }


    private Map<String, String> loadRegionCodeMap() {
        return dictItemMapper.selectList(
                        new LambdaQueryWrapper<DictItem>().eq(DictItem::getDictType, "region"))
                .stream()
                .filter(d -> d.getLabel() != null && d.getValue() != null)
                .collect(Collectors.toMap(DictItem::getLabel, DictItem::getValue, (a, b) -> a));
    }

    // ==================== 资质证书 ====================

    /** 全量同步资质证书到 Neo4j：PG 为权威源，先清空旧 Cert 节点与关系再重建。 */
    public int syncCert() {
        List<SupplierCert> certs = supplierCertMapper.selectList(null);
        graphRepository.write("MATCH (:Supplier)-[r:CERTIFIED_WITH]->(:Cert) DELETE r", Map.of());
        graphRepository.write("MATCH (c:Cert) DELETE c", Map.of());
        for (SupplierCert cert : certs) {
            syncCert(cert);
        }
        log.info("[Neo4jSync] 同步资质证书 {} 张", certs.size());
        return certs.size();
    }

    /** 按证书号精准增量同步，供对账修复使用。 */
    public void syncCertsByCertNos(Collection<String> certNos) {
        if (certNos == null || certNos.isEmpty()) {
            return;
        }
        List<String> nos = certNos.stream()
                .filter(Objects::nonNull).filter(s -> !s.isBlank()).distinct().toList();
        if (nos.isEmpty()) {
            return;
        }
        List<SupplierCert> certs = supplierCertMapper.selectList(
                new LambdaQueryWrapper<SupplierCert>().in(SupplierCert::getCertNo, nos));
        for (SupplierCert cert : certs) {
            syncCert(cert);
        }
    }

    /** 按单个证书号精准增量同步。 */
    public void syncCertByCertNo(String certNo) {
        if (certNo == null || certNo.isBlank()) {
            return;
        }
        syncCertsByCertNos(List.of(certNo));
    }

    /** 按证书号精准删除 Cert 节点及其关系。 */
    public void deleteCertByCertNo(String certNo) {
        if (certNo == null || certNo.isBlank()) {
            return;
        }
        graphRepository.write("""
                MATCH (c:Cert {certNo: $certNo})
                DETACH DELETE c
                """, Map.of("certNo", certNo));
    }

    /** 供应商恢复后，补齐其名下证书与供应商的图谱关系。 */
    public void syncCertsBySupplierIds(Collection<Long> supplierIds) {
        if (supplierIds == null || supplierIds.isEmpty()) {
            return;
        }
        List<Long> ids = supplierIds.stream().filter(Objects::nonNull).distinct().toList();
        if (ids.isEmpty()) {
            return;
        }
        List<SupplierCert> certs = supplierCertMapper.selectList(
                new LambdaQueryWrapper<SupplierCert>().in(SupplierCert::getSupplierId, ids));
        for (SupplierCert cert : certs) {
            syncCert(cert);
        }
    }

    private void syncCert(SupplierCert cert) {
        // 证书归属以 PG 为准；若供应商已删除只保留证书节点，绝不 MERGE 复活 stale Supplier
        graphRepository.write("""
                MERGE (c:Cert {certNo: $certNo})
                SET c.type = $certType, c.issueDate = $issueDate,
                    c.expireDate = $expireDate, c.status = $status
                WITH DISTINCT c
                OPTIONAL MATCH (:Supplier)-[old:CERTIFIED_WITH]->(c)
                FOREACH (rel IN CASE WHEN old IS NULL THEN [] ELSE [old] END |
                    DELETE rel
                )
                WITH DISTINCT c
                OPTIONAL MATCH (s:Supplier {id: $supplierId})
                FOREACH (x IN CASE WHEN s IS NULL THEN [] ELSE [s] END |
                    MERGE (x)-[r:CERTIFIED_WITH]->(c)
                    SET r.status = $status
                )
                """, Map.of(
                "supplierId", cert.getSupplierId() == null ? -1L : cert.getSupplierId(),
                "certNo", cert.getCertNo(),
                "certType", cert.getCertType() == null ? "" : cert.getCertType(),
                "issueDate", cert.getIssueDate() == null ? "" : cert.getIssueDate().toString(),
                "expireDate", cert.getExpireDate() == null ? "" : cert.getExpireDate().toString(),
                "status", cert.getStatus() == null ? "有效" : cert.getStatus()));
    }

    // ==================== 采购订单 ====================

    public int syncOrders() {
        List<Order> orders = orderMapper.selectList(null);
        for (Order o : orders) {
            syncOrderNode(o);
        }
        log.info("[Neo4jSync] 同步采购订单 {} 条", orders.size());
        return orders.size();
    }

    /** 增量同步单个订单：PG 新增/更新订单后立即调用。 */
    public void syncOrder(Long orderId) {
        if (orderId == null) {
            return;
        }
        Order order = orderMapper.selectById(orderId);
        if (order != null) {
            syncOrderNode(order);
        }
    }

    /** 增量删除订单节点及其关系（物料/供应商等共享节点不删除）。 */
    public void deleteOrderByOrderNo(String orderNo) {
        if (orderNo == null || orderNo.isBlank()) {
            return;
        }
        graphRepository.write("""
                MATCH (po:PurchaseOrder {orderNo: $orderNo})
                DETACH DELETE po
                """, Map.of("orderNo", orderNo));
    }

    /** 按订单号精准增量同步，供对账修复使用。 */
    public void syncOrdersByOrderNos(Collection<String> orderNos) {
        if (orderNos == null || orderNos.isEmpty()) {
            return;
        }
        List<String> nos = orderNos.stream()
                .filter(Objects::nonNull).filter(s -> !s.isBlank()).distinct().toList();
        if (nos.isEmpty()) {
            return;
        }
        List<Order> orders = orderMapper.selectList(
                new LambdaQueryWrapper<Order>().in(Order::getOrderNo, nos));
        for (Order order : orders) {
            syncOrderNode(order);
        }
    }

    /** 用户 / 供应商恢复后，重算其关联订单关系；只匹配依赖节点，不复活已删除的 stale 节点。 */
    public void syncOrdersAffectedBy(Collection<Long> userIds, Collection<Long> supplierIds) {
        Map<String, Order> affected = new LinkedHashMap<>();
        if (supplierIds != null && !supplierIds.isEmpty()) {
            List<Long> ids = supplierIds.stream().filter(Objects::nonNull).distinct().toList();
            if (!ids.isEmpty()) {
                for (Order order : orderMapper.selectList(
                        new LambdaQueryWrapper<Order>().in(Order::getSupplierId, ids))) {
                    affected.put(order.getOrderNo(), order);
                }
            }
        }
        if (userIds != null && !userIds.isEmpty()) {
            List<Long> ids = userIds.stream().filter(Objects::nonNull).distinct().toList();
            if (!ids.isEmpty()) {
                for (Order order : orderMapper.selectList(
                        new LambdaQueryWrapper<Order>().in(Order::getCreateBy, ids))) {
                    affected.put(order.getOrderNo(), order);
                }
            }
        }
        for (Order order : affected.values()) {
            syncOrderNode(order);
        }
    }

    private void syncOrderNode(Order o) {
        Map<String, Object> params = new LinkedHashMap<>();
        params.put("orderNo", o.getOrderNo());
        params.put("amount", o.getTotalAmount() == null ? 0.0 : o.getTotalAmount().doubleValue());
        params.put("materialName", o.getMaterialName() == null ? "" : o.getMaterialName());
        params.put("unitPrice", o.getUnitPrice() == null ? 0.0 : o.getUnitPrice().doubleValue());
        params.put("qty", o.getQuantity() == null ? 0 : o.getQuantity());
        params.put("supplierId", o.getSupplierId() == null ? -1L : o.getSupplierId());
        params.put("userId", o.getCreateBy() == null ? -1L : o.getCreateBy());

        // 单条 Cypher 原子完成“清理旧关系 + 重建新关系”，消除逐订单删建造成的读不一致窗口
        graphRepository.write("""
                MERGE (po:PurchaseOrder {orderNo: $orderNo})
                SET po.amount = $amount
                WITH po
                OPTIONAL MATCH (po)-[r]-()
                FOREACH (rel IN CASE WHEN r IS NULL THEN [] ELSE [r] END |
                    DELETE rel
                )
                WITH DISTINCT po
                MERGE (m:Material {name: $materialName})
                MERGE (po)-[:CONTAINS {unitPrice: $unitPrice, qty: $qty}]->(m)
                WITH po
                OPTIONAL MATCH (s:Supplier {id: $supplierId})
                FOREACH (x IN CASE WHEN s IS NULL THEN [] ELSE [s] END |
                    MERGE (po)-[:PLACED_TO]->(x)
                )
                WITH po
                OPTIONAL MATCH (u:User {id: $userId})
                FOREACH (x IN CASE WHEN u IS NULL THEN [] ELSE [u] END |
                    MERGE (x)-[:CREATED]->(po)
                )
                """, params);
    }
}
