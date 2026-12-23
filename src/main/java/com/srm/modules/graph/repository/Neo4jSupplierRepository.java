package com.srm.modules.graph.repository;

import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Repository;

import java.util.List;
import java.util.Map;

/**
 * 供应商图谱风险查询仓储：只负责必须依赖多跳关系的风险分析。
 * 资质到期、状态等确定性规则以 PostgreSQL 为权威源。
 */
@Repository
@RequiredArgsConstructor
public class Neo4jSupplierRepository {

    private final GraphRepository graphRepository;

    /** 查询供应商的关联企业名称（股权/股东/高管多层穿透）。 */
    public List<String> getRelatedRisks(Long supplierId) {
        String cypher = """
                MATCH (s:Supplier {id: $supplierId})
                  -[:SUBSIDIARY_OF|HAS_SHAREHOLDER|SHARES_EXECUTIVE_WITH*1..3]-(rel:Supplier)
                WHERE rel <> s
                RETURN DISTINCT rel.name AS name
                """;
        return graphRepository.query(cypher, Map.of("supplierId", supplierId)).stream()
                .map(r -> r.get("name").asString())
                .toList();
    }
}
