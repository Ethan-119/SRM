package com.srm.modules.rag.service;

import com.srm.modules.graph.service.SupplierGraphScoreService;
import com.srm.modules.graph.vo.SupplierGraphScoreVO;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;

import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;

/**
 * Neo4j 隐性风险分析：只对 pgvector 命中的候选供应商查图谱风险，不再重复做状态/资质过滤。
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class SupplierRiskService {

    private final SupplierGraphScoreService supplierGraphScoreService;

    @Value("${srm.rag.risk-high-threshold:0.70}")
    private double highRiskThreshold;

    /**
     * 批量获取候选供应商图谱风险分。查询失败时返回部分结果，调用方按 fail-open 处理，
     * 避免 Neo4j 临时故障导致整个检索不可用。
     */
    public Map<Long, Double> scoreSuppliers(Collection<Long> supplierIds) {
        if (supplierIds == null || supplierIds.isEmpty()) {
            return Map.of();
        }
        List<Long> ids = supplierIds.stream().filter(Objects::nonNull).distinct().toList();
        Map<Long, Double> scores = new LinkedHashMap<>();
        for (Long id : ids) {
            try {
                SupplierGraphScoreVO score = supplierGraphScoreService.getScore(id);
                if (score != null && score.getTotalScore() != null) {
                    scores.put(id, score.getTotalScore());
                }
            } catch (Exception e) {
                log.warn("[rerank-risk] 获取供应商图谱风险失败 supplierId={}: {}", id, e.getMessage());
            }
        }
        return scores;
    }

    public boolean isHighRisk(Double score) {
        return score != null && score >= highRiskThreshold;
    }
}
