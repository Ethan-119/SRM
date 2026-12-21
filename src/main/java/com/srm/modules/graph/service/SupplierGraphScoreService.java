package com.srm.modules.graph.service;

import cn.hutool.json.JSONObject;
import cn.hutool.json.JSONUtil;
import com.srm.common.CacheConstants;
import com.srm.modules.graph.config.SupplierGraphScoreProperties;
import com.srm.modules.graph.dto.SupplierRiskProfile;
import com.srm.modules.graph.repository.GraphRepository;
import com.srm.modules.graph.vo.SupplierGraphScoreVO;
import lombok.extern.slf4j.Slf4j;
import org.neo4j.driver.Record;
import org.neo4j.driver.Value;
import org.redisson.api.RLock;
import org.redisson.api.RedissonClient;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;

import java.time.Duration;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.TimeUnit;

/**
 * 供应商图谱风险评分服务。
 *
 * <p>评分公式：HHI 0.5 + graphPageRank 0.3 + LLM 0.2。
 * 分数方向统一为 0~1，越高风险越高；同时给出 {@code supplierScore = 1 - totalScore}，
 * 方便按“越高越好”做供应商排序。</p>
 *
 * <p>性能设计：</p>
 * <ul>
 *   <li>PageRank 是全局图算法，定时刷新全图并物化到 Supplier 节点，同时缓存 Redis；</li>
 *   <li>LLM 评分异步计算并缓存，查询热路径只读缓存，缓存不存在时先用规则兜底分，不阻塞请求；</li>
 *   <li>最终综合分写回 Supplier 节点，并设置 3 分钟（可配置）过期时间，同时写入 Redis 3 分钟 TTL；</li>
 *   <li>读取顺序：Redis → 未过期的 Neo4j 节点物化值 → 现算并重新物化。</li>
 * </ul>
 */
@Slf4j
@Service
public class SupplierGraphScoreService {

    private final GraphRepository graphRepository;
    private final StringRedisTemplate stringRedisTemplate;
    private final RedissonClient redissonClient;
    private final SupplierGraphScoreProperties properties;
    private final SupplierGraphLlmScoreService llmScoreService;

    public SupplierGraphScoreService(GraphRepository graphRepository,
                                     StringRedisTemplate stringRedisTemplate,
                                     RedissonClient redissonClient,
                                     SupplierGraphScoreProperties properties,
                                     SupplierGraphLlmScoreService llmScoreService) {
        this.graphRepository = graphRepository;
        this.stringRedisTemplate = stringRedisTemplate;
        this.redissonClient = redissonClient;
        this.properties = properties;
        this.llmScoreService = llmScoreService;
    }

    // ==================== 对外查询 ====================

    /**
     * 获取供应商图谱风险评分：Redis → 节点物化值 → 现算并物化。
     */
    public SupplierGraphScoreVO getScore(Long supplierId) {
        if (supplierId == null) {
            return null;
        }

        SupplierGraphScoreVO cached = readScoreCache(supplierId);
        if (cached != null) {
            cached.setCacheSource("REDIS");
            return cached;
        }

        RLock lock = null;
        boolean locked = false;
        try {
            lock = redissonClient.getLock(CacheConstants.LOCK_SUPPLIER_GRAPH_SCORE + supplierId);
            locked = lock.tryLock(3, 10, TimeUnit.SECONDS);
            if (locked) {
                cached = readScoreCache(supplierId);
                if (cached != null) {
                    cached.setCacheSource("REDIS");
                    return cached;
                }
                SupplierGraphScoreVO nodeScore = readMaterializedScore(supplierId);
                if (nodeScore != null) {
                    writeScoreCache(nodeScore, remainingTtlSeconds(nodeScore));
                    nodeScore.setCacheSource("NEO4J_NODE");
                    return nodeScore;
                }
                return computeAndMaterialize(supplierId, "COMPUTED");
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        } catch (Exception e) {
            log.warn("[GraphScore] 获取评分互斥锁失败，降级直接读取/计算 supplierId={}: {}", supplierId, e.getMessage());
        } finally {
            unlock(lock, locked);
        }

        // 未抢到锁或 Redis/Redisson 异常时，再快速检查一次缓存和节点物化值
        cached = readScoreCache(supplierId);
        if (cached != null) {
            cached.setCacheSource("REDIS");
            return cached;
        }
        SupplierGraphScoreVO nodeScore = readMaterializedScore(supplierId);
        if (nodeScore != null) {
            writeScoreCache(nodeScore, remainingTtlSeconds(nodeScore));
            nodeScore.setCacheSource("NEO4J_NODE");
            return nodeScore;
        }
        return computeAndMaterialize(supplierId, "COMPUTED");
    }

    /** 强制重算并覆盖物化结果（主要用于手动刷新/调试）。 */
    public SupplierGraphScoreVO forceRefresh(Long supplierId) {
        if (supplierId == null) {
            return null;
        }
        return computeAndMaterialize(supplierId, "FORCED");
    }

    /** 手动刷新全图 PageRank，返回节点数、边数和迭代次数。 */
    public Map<String, Object> refreshPageRank() {
        PageRankResult result = refreshPageRankSerialized();
        Map<String, Object> summary = new LinkedHashMap<>();
        summary.put("supplierCount", result.supplierCount());
        summary.put("edgeCount", result.edgeCount());
        summary.put("iterations", properties.getPageRankIterations());
        summary.put("cacheSeconds", properties.getPageRankCacheSeconds());
        return summary;
    }

    /** 定时刷新全图 PageRank，避免把全局图算法放到单次查询热路径。 */
    @Scheduled(fixedDelayString = "${srm.graph-score.page-rank-refresh-ms:180000}",
            initialDelayString = "${srm.graph-score.page-rank-initial-delay-ms:5000}")
    public void scheduledRefreshPageRank() {
        long startNs = System.nanoTime();
        try {
            PageRankResult result = refreshPageRankSerialized();
            long elapsedMs = (System.nanoTime() - startNs) / 1_000_000;
            log.debug("[GraphScore] PageRank 定时刷新完成 nodes={} edges={} elapsedMs={}",
                    result.supplierCount(), result.edgeCount(), elapsedMs);
        } catch (Exception e) {
            log.warn("[GraphScore] PageRank 定时刷新失败（不影响查询，后续会重试）: {}", e.getMessage());
        }
    }

    // ==================== 评分主流程 ====================

    private SupplierGraphScoreVO computeAndMaterialize(Long supplierId, String source) {
        SupplierRiskProfile profile = loadRiskProfile(supplierId);
        if (profile == null) {
            return null;
        }

        double hhiScore = round4(clamp(computeHhiRisk(supplierId), 0, 1));
        double pageRankScore = round4(clamp(getPageRankRisk(supplierId), 0, 1));
        SupplierGraphLlmScoreService.LlmScoreResult llmResult = getLlmScore(profile, hhiScore, pageRankScore);
        double llmScore = round4(clamp(llmResult.score(), 0, 1));
        double totalScore = weightedScore(hhiScore, pageRankScore, llmScore);

        long now = System.currentTimeMillis();
        long ttlSeconds = Math.max(1, properties.getTtlSeconds());
        long expireAt = now + ttlSeconds * 1000L;

        SupplierGraphScoreVO vo = new SupplierGraphScoreVO();
        vo.setSupplierId(profile.supplierId());
        vo.setSupplierName(profile.supplierName());
        vo.setTotalScore(totalScore);
        vo.setSupplierScore(round4(1 - totalScore));
        vo.setHhiScore(hhiScore);
        vo.setPageRankScore(pageRankScore);
        vo.setLlmScore(llmScore);
        vo.setHhiWeight(properties.getHhiWeight());
        vo.setPageRankWeight(properties.getPageRankWeight());
        vo.setLlmWeight(properties.getLlmWeight());
        vo.setRiskLevel(riskLevel(totalScore));
        vo.setLlmReason(llmResult.reason());
        vo.setLlmFallback(llmResult.fallback());
        vo.setComputedAt(now);
        vo.setExpireAt(expireAt);
        vo.setCacheSource(source);

        writeScoreCache(vo, ttlSeconds);
        materializeScore(vo);
        return vo;
    }

    private SupplierGraphLlmScoreService.LlmScoreResult getLlmScore(SupplierRiskProfile profile,
                                                                    double hhiScore,
                                                                    double pageRankScore) {
        SupplierGraphLlmScoreService.LlmScoreResult cached =
                llmScoreService.getCached(profile.supplierId()).orElse(null);
        if (cached != null) {
            return cached;
        }

        String reason = properties.isLlmEnabled()
                ? "LLM 评分异步预热中，暂用规则兜底"
                : "LLM 评分已关闭，使用规则兜底";
        SupplierGraphLlmScoreService.LlmScoreResult fallback = llmScoreService.fallback(profile, reason);

        // 查询热路径不等待 LLM，只触发异步刷新；LLM 结果写入缓存后，下一个评分 TTL 周期生效
        if (properties.isLlmEnabled()) {
            try {
                llmScoreService.refreshAsync(profile, hhiScore, pageRankScore);
            } catch (Exception e) {
                log.warn("[GraphScore] 提交 LLM 异步评分任务失败 supplierId={}，继续使用规则兜底分: {}",
                        profile.supplierId(), e.getMessage());
            }
        }
        return fallback;
    }

    private double weightedScore(double hhiScore, double pageRankScore, double llmScore) {
        double w1 = Math.max(0, properties.getHhiWeight());
        double w2 = Math.max(0, properties.getPageRankWeight());
        double w3 = Math.max(0, properties.getLlmWeight());
        double sum = w1 + w2 + w3;
        if (sum <= 0) {
            return 0.5;
        }
        return round4(clamp((w1 * hhiScore + w2 * pageRankScore + w3 * llmScore) / sum, 0, 1));
    }

    private String riskLevel(double score) {
        if (score >= 0.70) {
            return "高风险";
        }
        if (score >= 0.45) {
            return "中风险";
        }
        return "低风险";
    }

    // ==================== HHI 供应集中度风险 ====================

    /**
     * 计算供应商在不同物料上的 HHI 风险，并按该供应商的供应金额加权平均。
     *
     * <p>物料 HHI = Σ(供应商份额²)，份额 = price × moq / 该物料总供应额。
     * HHI 越高表示该物料供应越集中，供应商所处的供应环境风险越高。</p>
     */
    private double computeHhiRisk(Long supplierId) {
        String cypher = """
                MATCH (s:Supplier {id: $supplierId})-[sup:SUPPLIES]->(m:Material)
                WITH m, sum(coalesce(toFloat(sup.price) * toFloat(sup.moq), 0.0)) AS myValue
                WHERE myValue > 0
                MATCH (m)<-[sup2:SUPPLIES]-(:Supplier)
                WITH m, myValue, collect(coalesce(toFloat(sup2.price) * toFloat(sup2.moq), 0.0)) AS values
                WITH m, myValue, values, reduce(total = 0.0, v IN values | total + v) AS totalValue
                WHERE totalValue > 0
                WITH m, myValue,
                     reduce(hhi = 0.0, v IN values |
                       hhi + CASE WHEN v <= 0 THEN 0.0
                                  ELSE (v / totalValue) * (v / totalValue) END
                     ) AS materialHhi
                RETURN CASE WHEN sum(myValue) > 0
                            THEN sum(materialHhi * myValue) / sum(myValue)
                            ELSE 0.0 END AS hhiRisk
                """;
        List<Record> rows = graphRepository.query(cypher, Map.of("supplierId", supplierId));
        if (rows.isEmpty()) {
            return 0.0;
        }
        return clamp(doubleOrDefault(rows.get(0), "hhiRisk", 0.0), 0, 1);
    }

    // ==================== graphPageRank ====================

    private double getPageRankRisk(Long supplierId) {
        Map<Long, Double> ranks = getPageRankMap();
        return clamp(ranks.getOrDefault(supplierId, 0.0), 0, 1);
    }

    private Map<Long, Double> getPageRankMap() {
        Map<Long, Double> cached = readPageRankCache();
        if (cached != null && !cached.isEmpty()) {
            return cached;
        }
        return refreshPageRankSerialized().scores();
    }

    /** 串行化全图 PageRank 刷新，避免定时任务与查询回源并发写同一批节点。 */
    private PageRankResult refreshPageRankSerialized() {
        RLock lock = null;
        boolean locked = false;
        try {
            lock = redissonClient.getLock(CacheConstants.LOCK_GRAPH_PAGERANK);
            // 使用 watchdog 自动续期，避免 PageRank 耗时超过固定租期时锁提前失效
            locked = lock.tryLock(3, TimeUnit.SECONDS);
            if (locked) {
                return refreshPageRankInternal();
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        } catch (Exception e) {
            log.warn("[GraphScore] PageRank 缓存锁不可用，降级直接计算: {}", e.getMessage());
        } finally {
            unlock(lock, locked);
        }

        // 没抢到锁时优先读别人刚刷新好的缓存；缓存也没有才自行计算
        Map<Long, Double> cached = readPageRankCache();
        if (cached != null && !cached.isEmpty()) {
            return new PageRankResult(cached, cached.size(), -1);
        }
        return refreshPageRankInternal();
    }

    private PageRankResult refreshPageRankInternal() {
        List<Record> rows = graphRepository.query("""
                MATCH (s:Supplier)
                RETURN s.id AS id,
                       [(s)-[:SUBSIDIARY_OF|HAS_SHAREHOLDER|SHARES_EXECUTIVE_WITH|COMPETES_WITH]-(t:Supplier) | t.id] AS neighbors
                """);

        Map<Long, Set<Long>> raw = new LinkedHashMap<>();
        for (Record row : rows) {
            Value idValue = row.get("id");
            if (idValue == null || idValue.isNull()) {
                continue;
            }
            long id = idValue.asLong();
            Set<Long> neighbors = raw.computeIfAbsent(id, k -> new LinkedHashSet<>());
            for (Value v : row.get("neighbors").asList(v -> v)) {
                if (v != null && !v.isNull()) {
                    neighbors.add(v.asLong());
                }
            }
        }

        Set<Long> allIds = raw.keySet();
        Map<Long, List<Long>> adjacency = new LinkedHashMap<>();
        int degreeSum = 0;
        for (Map.Entry<Long, Set<Long>> entry : raw.entrySet()) {
            List<Long> neighbors = entry.getValue().stream()
                    .filter(nb -> !Objects.equals(nb, entry.getKey()) && allIds.contains(nb))
                    .toList();
            adjacency.put(entry.getKey(), neighbors);
            degreeSum += neighbors.size();
        }

        Map<Long, Double> scores = calculatePageRank(adjacency);
        writePageRankCache(scores);
        writePageRankToNodes(scores);
        return new PageRankResult(scores, adjacency.size(), degreeSum / 2);
    }

    /**
     * 不依赖 Neo4j GDS 的轻量 PageRank 实现。
     * 对 Supplier 之间的股权/股东/高管/竞争关系做无向 PageRank，并按 min-max 归一化到 0~1。
     */
    private Map<Long, Double> calculatePageRank(Map<Long, List<Long>> adjacency) {
        int nodeCount = adjacency.size();
        if (nodeCount == 0) {
            return Map.of();
        }
        int degreeSum = adjacency.values().stream().mapToInt(List::size).sum();
        if (degreeSum == 0) {
            Map<Long, Double> zeros = new LinkedHashMap<>();
            adjacency.keySet().forEach(id -> zeros.put(id, 0.0));
            return zeros;
        }

        double damping = clamp(properties.getPageRankDamping(), 0.0, 0.99);
        int iterations = Math.max(1, properties.getPageRankIterations());
        double init = 1.0 / nodeCount;
        Map<Long, Double> rank = new LinkedHashMap<>();
        for (Long id : adjacency.keySet()) {
            rank.put(id, init);
        }

        for (int i = 0; i < iterations; i++) {
            Map<Long, Double> next = new LinkedHashMap<>();
            double base = (1.0 - damping) / nodeCount;
            adjacency.keySet().forEach(id -> next.put(id, base));

            double danglingSum = 0.0;
            for (Map.Entry<Long, List<Long>> entry : adjacency.entrySet()) {
                Long id = entry.getKey();
                List<Long> neighbors = entry.getValue();
                double current = rank.getOrDefault(id, 0.0);
                if (neighbors.isEmpty()) {
                    danglingSum += current;
                } else {
                    double share = damping * current / neighbors.size();
                    for (Long neighbor : neighbors) {
                        next.merge(neighbor, share, Double::sum);
                    }
                }
            }

            if (danglingSum > 0) {
                double danglingShare = damping * danglingSum / nodeCount;
                adjacency.keySet().forEach(id -> next.merge(id, danglingShare, Double::sum));
            }
            rank = next;
        }

        double max = rank.values().stream().mapToDouble(Double::doubleValue).max().orElse(0.0);
        double min = rank.values().stream().mapToDouble(Double::doubleValue).min().orElse(0.0);
        Map<Long, Double> normalized = new LinkedHashMap<>();
        for (Map.Entry<Long, Double> entry : rank.entrySet()) {
            double value = (max > min) ? (entry.getValue() - min) / (max - min) : 0.0;
            normalized.put(entry.getKey(), round4(clamp(value, 0, 1)));
        }
        return normalized;
    }

    private void writePageRankToNodes(Map<Long, Double> scores) {
        if (scores.isEmpty()) {
            return;
        }
        List<Map<String, Object>> rows = new ArrayList<>();
        scores.forEach((id, score) -> rows.add(Map.of("id", id, "score", score)));
        try {
            graphRepository.write("""
                    UNWIND $rows AS row
                    MATCH (s:Supplier {id: row.id})
                    SET s.graphPageRankRisk = row.score,
                        s.graphPageRankUpdatedAt = $now
                    """, Map.of("rows", rows, "now", System.currentTimeMillis()));
        } catch (Exception e) {
            log.warn("[GraphScore] PageRank 物化到 Supplier 节点失败: {}", e.getMessage());
        }
    }

    // ==================== 供应商画像 ====================

    private SupplierRiskProfile loadRiskProfile(Long supplierId) {
        String cypher = """
                MATCH (s:Supplier {id: $supplierId})
                OPTIONAL MATCH (s)-[:LOCATED_IN]->(r:Region)
                WITH s, head(collect(DISTINCT r)) AS r
                CALL {
                  WITH s
                  OPTIONAL MATCH (s)-[:SUPPLIES]->(m:Material)
                  RETURN collect(DISTINCT m.name) AS materials
                }
                CALL {
                  WITH s
                  OPTIONAL MATCH (s)-[:SUBSIDIARY_OF|HAS_SHAREHOLDER|SHARES_EXECUTIVE_WITH|COMPETES_WITH]-(other:Supplier)
                  WHERE other <> s
                  RETURN collect(DISTINCT other.name) AS relatedSuppliers
                }
                CALL {
                  WITH s
                  OPTIONAL MATCH (s)-[:CERTIFIED_WITH]->(c:Cert)
                  RETURN collect(DISTINCT CASE WHEN c IS NULL THEN null
                                               ELSE c.type + ':' + c.status END) AS certs
                }
                RETURN s.id AS supplierId, s.name AS supplierName, s.status AS status,
                       s.creditLevel AS creditLevel, s.category AS category,
                       r.name AS regionName, r.riskTag AS regionRiskTag,
                       materials, relatedSuppliers, certs
                """;
        List<Record> rows = graphRepository.query(cypher, Map.of("supplierId", supplierId));
        if (rows.isEmpty()) {
            return null;
        }
        Record r = rows.get(0);
        Value idValue = r.get("supplierId");
        if (idValue == null || idValue.isNull()) {
            return null;
        }
        return new SupplierRiskProfile(
                idValue.asLong(),
                str(r, "supplierName"),
                str(r, "status"),
                str(r, "creditLevel"),
                str(r, "category"),
                str(r, "regionName"),
                str(r, "regionRiskTag"),
                stringList(r, "materials"),
                stringList(r, "relatedSuppliers"),
                stringList(r, "certs"));
    }

    // ==================== 物化读写 ====================

    private SupplierGraphScoreVO readMaterializedScore(Long supplierId) {
        long now = System.currentTimeMillis();
        String cypher = """
                MATCH (s:Supplier {id: $supplierId})
                WHERE s.graphRiskScore IS NOT NULL
                  AND s.graphRiskExpireAt IS NOT NULL
                  AND s.graphRiskExpireAt >= $now
                RETURN s.id AS supplierId, s.name AS supplierName,
                       s.graphRiskScore AS totalScore,
                       s.graphRiskSupplierScore AS supplierScore,
                       s.graphRiskHhiScore AS hhiScore,
                       s.graphRiskPageRankScore AS pageRankScore,
                       s.graphRiskLlmScore AS llmScore,
                       s.graphRiskHhiWeight AS hhiWeight,
                       s.graphRiskPageRankWeight AS pageRankWeight,
                       s.graphRiskLlmWeight AS llmWeight,
                       s.graphRiskLevel AS riskLevel,
                       s.graphRiskLlmReason AS llmReason,
                       s.graphRiskLlmFallback AS llmFallback,
                       s.graphRiskComputedAt AS computedAt,
                       s.graphRiskExpireAt AS expireAt
                """;
        List<Record> rows = graphRepository.query(cypher,
                Map.of("supplierId", supplierId, "now", now));
        if (rows.isEmpty()) {
            return null;
        }
        Record r = rows.get(0);
        SupplierGraphScoreVO vo = new SupplierGraphScoreVO();
        vo.setSupplierId(r.get("supplierId").asLong());
        vo.setSupplierName(str(r, "supplierName"));
        vo.setTotalScore(doubleOrNull(r, "totalScore"));
        vo.setSupplierScore(doubleOrNull(r, "supplierScore"));
        vo.setHhiScore(doubleOrNull(r, "hhiScore"));
        vo.setPageRankScore(doubleOrNull(r, "pageRankScore"));
        vo.setLlmScore(doubleOrNull(r, "llmScore"));
        vo.setHhiWeight(doubleOrNull(r, "hhiWeight"));
        vo.setPageRankWeight(doubleOrNull(r, "pageRankWeight"));
        vo.setLlmWeight(doubleOrNull(r, "llmWeight"));
        vo.setRiskLevel(str(r, "riskLevel"));
        vo.setLlmReason(str(r, "llmReason"));
        vo.setLlmFallback(boolOrNull(r, "llmFallback"));
        vo.setComputedAt(longOrNull(r, "computedAt"));
        vo.setExpireAt(longOrNull(r, "expireAt"));
        vo.setCacheSource("NEO4J_NODE");
        return vo;
    }

    private void materializeScore(SupplierGraphScoreVO vo) {
        Map<String, Object> params = Map.ofEntries(
                Map.entry("supplierId", vo.getSupplierId()),
                Map.entry("totalScore", vo.getTotalScore()),
                Map.entry("supplierScore", vo.getSupplierScore()),
                Map.entry("hhiScore", vo.getHhiScore()),
                Map.entry("pageRankScore", vo.getPageRankScore()),
                Map.entry("llmScore", vo.getLlmScore()),
                Map.entry("hhiWeight", vo.getHhiWeight()),
                Map.entry("pageRankWeight", vo.getPageRankWeight()),
                Map.entry("llmWeight", vo.getLlmWeight()),
                Map.entry("riskLevel", vo.getRiskLevel()),
                Map.entry("llmReason", vo.getLlmReason() == null ? "" : vo.getLlmReason()),
                Map.entry("llmFallback", Boolean.TRUE.equals(vo.getLlmFallback())),
                Map.entry("computedAt", vo.getComputedAt()),
                Map.entry("expireAt", vo.getExpireAt())
        );
        try {
            graphRepository.write("""
                    MATCH (s:Supplier {id: $supplierId})
                    SET s.graphRiskScore = $totalScore,
                        s.graphRiskSupplierScore = $supplierScore,
                        s.graphRiskHhiScore = $hhiScore,
                        s.graphRiskPageRankScore = $pageRankScore,
                        s.graphRiskLlmScore = $llmScore,
                        s.graphRiskHhiWeight = $hhiWeight,
                        s.graphRiskPageRankWeight = $pageRankWeight,
                        s.graphRiskLlmWeight = $llmWeight,
                        s.graphRiskLevel = $riskLevel,
                        s.graphRiskLlmReason = $llmReason,
                        s.graphRiskLlmFallback = $llmFallback,
                        s.graphRiskComputedAt = $computedAt,
                        s.graphRiskExpireAt = $expireAt
                    """, params);
        } catch (Exception e) {
            log.warn("[GraphScore] 综合评分物化到 Supplier 节点失败 supplierId={}: {}",
                    vo.getSupplierId(), e.getMessage());
        }
    }

    // ==================== Redis 缓存 ====================

    private SupplierGraphScoreVO readScoreCache(Long supplierId) {
        String json = readRedis(CacheConstants.SUPPLIER_GRAPH_SCORE_KEY + supplierId);
        if (json == null || json.isBlank()) {
            return null;
        }
        try {
            SupplierGraphScoreVO vo = JSONUtil.toBean(json, SupplierGraphScoreVO.class);
            if (vo.getExpireAt() != null && vo.getExpireAt() < System.currentTimeMillis()) {
                return null;
            }
            return vo;
        } catch (Exception e) {
            log.warn("[GraphScore] 解析评分缓存失败 supplierId={}: {}", supplierId, e.getMessage());
            return null;
        }
    }

    private void writeScoreCache(SupplierGraphScoreVO vo, long ttlSeconds) {
        if (vo == null || vo.getSupplierId() == null || ttlSeconds <= 0) {
            return;
        }
        writeRedis(CacheConstants.SUPPLIER_GRAPH_SCORE_KEY + vo.getSupplierId(),
                JSONUtil.toJsonStr(vo), ttlSeconds);
    }

    private Map<Long, Double> readPageRankCache() {
        String json = readRedis(CacheConstants.GRAPH_PAGERANK_CACHE_KEY);
        if (json == null || json.isBlank()) {
            return null;
        }
        try {
            JSONObject obj = JSONUtil.parseObj(json);
            Map<Long, Double> result = new LinkedHashMap<>();
            for (String key : obj.keySet()) {
                Object value = obj.get(key);
                if (value != null) {
                    result.put(Long.valueOf(key), Double.parseDouble(value.toString()));
                }
            }
            return result;
        } catch (Exception e) {
            log.warn("[GraphScore] 解析 PageRank 缓存失败: {}", e.getMessage());
            return null;
        }
    }

    private void writePageRankCache(Map<Long, Double> scores) {
        if (scores == null || scores.isEmpty()) {
            return;
        }
        Map<String, Double> serializable = new LinkedHashMap<>();
        scores.forEach((id, score) -> serializable.put(String.valueOf(id), score));
        writeRedis(CacheConstants.GRAPH_PAGERANK_CACHE_KEY,
                JSONUtil.toJsonStr(serializable), properties.getPageRankCacheSeconds());
    }

    private String readRedis(String key) {
        try {
            return stringRedisTemplate.opsForValue().get(key);
        } catch (Exception e) {
            log.warn("[GraphScore] Redis 读取失败 key={}: {}", key, e.getMessage());
            return null;
        }
    }

    private void writeRedis(String key, String value, long ttlSeconds) {
        if (ttlSeconds <= 0) {
            return;
        }
        try {
            stringRedisTemplate.opsForValue().set(key, value, Duration.ofSeconds(ttlSeconds));
        } catch (Exception e) {
            log.warn("[GraphScore] Redis 写入失败 key={}: {}", key, e.getMessage());
        }
    }

    private void unlock(RLock lock, boolean locked) {
        if (lock == null || !locked) {
            return;
        }
        try {
            if (lock.isHeldByCurrentThread()) {
                lock.unlock();
            }
        } catch (Exception e) {
            log.warn("[GraphScore] 释放 Redisson 锁失败: {}", e.getMessage());
        }
    }

    private long remainingTtlSeconds(SupplierGraphScoreVO vo) {
        if (vo.getExpireAt() == null) {
            return 1;
        }
        long remainingMs = vo.getExpireAt() - System.currentTimeMillis();
        return Math.max(1, (remainingMs + 999) / 1000);
    }

    // ==================== 工具方法 ====================

    private String str(Record r, String key) {
        Value v = r.get(key);
        return (v == null || v.isNull()) ? null : v.asString();
    }

    private List<String> stringList(Record r, String key) {
        Value v = r.get(key);
        if (v == null || v.isNull()) {
            return List.of();
        }
        return v.asList(Value::asString).stream().filter(Objects::nonNull).toList();
    }

    private Double doubleOrNull(Record r, String key) {
        Value v = r.get(key);
        return (v == null || v.isNull()) ? null : v.asNumber().doubleValue();
    }

    private double doubleOrDefault(Record r, String key, double defaultValue) {
        Double value = doubleOrNull(r, key);
        return value == null ? defaultValue : value;
    }

    private Long longOrNull(Record r, String key) {
        Value v = r.get(key);
        return (v == null || v.isNull()) ? null : v.asLong();
    }

    private Boolean boolOrNull(Record r, String key) {
        Value v = r.get(key);
        return (v == null || v.isNull()) ? null : v.asBoolean();
    }

    private static double clamp(double v, double min, double max) {
        return Math.max(min, Math.min(max, v));
    }

    private static double round4(double v) {
        return Math.round(v * 10000.0) / 10000.0;
    }

    private record PageRankResult(Map<Long, Double> scores, int supplierCount, int edgeCount) {
    }
}
