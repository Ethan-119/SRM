package com.srm.modules.graph.controller;

import com.srm.common.Result;
import com.srm.modules.graph.service.GraphIntelligenceService;
import com.srm.modules.graph.service.Neo4jSeedService;
import com.srm.modules.graph.service.Neo4jSyncReconcileService;
import com.srm.modules.graph.service.Neo4jSyncRetryService;
import com.srm.modules.graph.service.Neo4jSyncService;
import com.srm.modules.graph.service.SupplierGraphScoreService;
import com.srm.modules.graph.service.SupplierScoreService;
import com.srm.modules.graph.vo.AlternativeSupplierVO;
import com.srm.modules.graph.vo.BuyerProfileVO;
import com.srm.modules.graph.vo.ConcentrationRiskVO;
import com.srm.modules.graph.vo.RelationRiskVO;
import com.srm.modules.graph.vo.SupplierGraphScoreVO;
import com.srm.modules.graph.vo.SupplierScoreVO;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import lombok.RequiredArgsConstructor;
import org.springframework.web.bind.annotation.*;

import java.util.List;
import java.util.Map;

/**
 * 供应链智能分析接口（基于 Neo4j 知识图谱）。
 *
 * <p>分析接口按需触发；其中供应商 PageRank 由后台定时刷新，其余接口触发方式：
 * <ul>
 *   <li>启动同步：{@code srm.neo4j.sync-on-startup=true} 时全量同步业务库到图谱；</li>
 *   <li>启动灌种子：{@code srm.neo4j.seed-on-startup=true} 时灌入 SUPPLIES 供应关系；</li>
 *   <li>手动同步：{@code POST /api/graph/sync}；手动灌种子：{@code POST /api/graph/seed}；</li>
 *   <li>同步补偿：定时对账、Redis 失败重试队列、Neo4j 恢复后全量同步；</li>
 *   <li>按需分析：本控制器各 GET 接口（集中度/替代供应商/关联风险/评分/画像）；</li>
 *   <li>AI Agent 工具：{@code GraphAnalysisTools} 由 LLM 在对话中按需调用；</li>
 *   <li>RAG 混合检索：{@code FullRetrievalPipeline} 每次检索时查询图谱做结构化过滤。</li>
 * </ul>
 */
@Tag(name = "供应链智能分析")
@RestController
@RequestMapping("/api/graph")
@RequiredArgsConstructor
public class GraphIntelligenceController {

    private final GraphIntelligenceService graphIntelligenceService;
    private final SupplierScoreService supplierScoreService;
    private final SupplierGraphScoreService supplierGraphScoreService;
    private final Neo4jSyncService neo4jSyncService;
    private final Neo4jSyncReconcileService neo4jSyncReconcileService;
    private final Neo4jSyncRetryService neo4jSyncRetryService;
    private final Neo4jSeedService neo4jSeedService;

    @Operation(summary = "供应链集中度风险（赫芬达尔指数）")
    @GetMapping("/concentration")
    public Result<List<ConcentrationRiskVO>> concentration(@RequestParam String materialName) {
        return Result.ok(graphIntelligenceService.analyzeConcentration(materialName));
    }

    @Operation(summary = "替代供应商发现")
    @GetMapping("/alternative/{supplierId}")
    public Result<List<AlternativeSupplierVO>> alternative(@PathVariable Long supplierId) {
        return Result.ok(graphIntelligenceService.findAlternativeSuppliers(supplierId));
    }

    @Operation(summary = "关联风险穿透（多层）")
    @GetMapping("/relation-risk/{supplierId}")
    public Result<List<RelationRiskVO>> relationRisk(@PathVariable Long supplierId,
                                                     @RequestParam(defaultValue = "3") int maxDepth) {
        return Result.ok(graphIntelligenceService.penetrateRelationRisk(supplierId, maxDepth));
    }

    @Operation(summary = "供应商综合评分（价格/质量/交期/服务/风险五维）")
    @GetMapping("/supplier-score/{supplierId}")
    public Result<SupplierScoreVO> supplierScore(@PathVariable Long supplierId) {
        return Result.ok(supplierScoreService.score(supplierId));
    }

    @Operation(summary = "供应商图谱风险评分（HHI / PageRank / 关联风险穿透 / LLM 四部分加权，PG 权威值 + Redis 缓存）")
    @GetMapping("/supplier-graph-score/{supplierId}")
    public Result<SupplierGraphScoreVO> supplierGraphScore(@PathVariable Long supplierId) {
        return Result.ok(supplierGraphScoreService.getScore(supplierId));
    }

    @Operation(summary = "强制重算供应商图谱风险评分")
    @PostMapping("/supplier-graph-score/{supplierId}/refresh")
    public Result<SupplierGraphScoreVO> refreshSupplierGraphScore(@PathVariable Long supplierId) {
        return Result.ok(supplierGraphScoreService.forceRefresh(supplierId));
    }

    @Operation(summary = "刷新全图供应商 PageRank 并写入 Redis 缓存（不写 Neo4j）")
    @PostMapping("/pagerank/refresh")
    public Result<Map<String, Object>> refreshPageRank() {
        return Result.ok(supplierGraphScoreService.refreshPageRank());
    }

    @Operation(summary = "采购员画像")
    @GetMapping("/buyer-profile/{userId}")
    public Result<BuyerProfileVO> buyerProfile(@PathVariable Long userId) {
        return Result.ok(graphIntelligenceService.buildBuyerProfile(userId));
    }

    @Operation(summary = "全量同步业务库数据到 Neo4j 图谱（首次部署/数据迁移/全量补偿）")
    @PostMapping("/sync")
    public Result<Map<String, Integer>> sync() {
        return Result.ok(neo4jSyncService.syncAll());
    }

    @Operation(summary = "手动触发 PG 与 Neo4j 全量对账，发现差异时自动补偿同步")
    @PostMapping("/reconcile")
    public Result<Map<String, Object>> reconcile() {
        return Result.ok(neo4jSyncReconcileService.reconcile());
    }

    @Operation(summary = "手动执行一轮 Neo4j 增量同步失败任务重试")
    @PostMapping("/retry/process")
    public Result<Map<String, Object>> processRetry() {
        return Result.ok(neo4jSyncRetryService.retryPending());
    }

    @Operation(summary = "查看 Neo4j 增量同步失败重试队列长度")
    @GetMapping("/retry/pending")
    public Result<Map<String, Object>> pendingRetry() {
        return Result.ok(Map.of("pending", neo4jSyncRetryService.pendingCount()));
    }

    @Operation(summary = "灌入图谱种子数据（SUPPLIES 供应关系，HHI 集中度分析依赖）")
    @PostMapping("/seed")
    public Result<Map<String, Integer>> seed() {
        return Result.ok(neo4jSeedService.loadSeed());
    }
}
