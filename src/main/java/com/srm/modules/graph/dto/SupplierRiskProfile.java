package com.srm.modules.graph.dto;

import java.util.List;

/**
 * 供应商图谱风险画像快照，用于 HHI / PageRank / LLM 评分。
 */
public record SupplierRiskProfile(
        Long supplierId,
        String supplierName,
        String status,
        String creditLevel,
        String category,
        String regionName,
        String regionRiskTag,
        List<String> materials,
        List<String> relatedSuppliers,
        List<String> certs
) {
}
