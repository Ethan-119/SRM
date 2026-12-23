package com.srm.modules.graph.config;

import lombok.Data;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.stereotype.Component;

/**
 * 供应商图谱风险评分配置。
 *
 * <p>评分公式：HHI + graphPageRank + 关联风险穿透 + LLM 定性风险加权求和；
 * 分数方向：0~1，分数越高表示风险越高。</p>
 */
@Data
@Component
@ConfigurationProperties(prefix = "srm.graph-score")
public class SupplierGraphScoreProperties {

    /** HHI 供应集中度风险权重 */
    private double hhiWeight = 0.4;

    /** graphPageRank 关系中心度风险权重 */
    private double pageRankWeight = 0.2;

    /** 关联风险穿透风险权重 */
    private double relationRiskWeight = 0.2;

    /** LLM 定性风险权重 */
    private double llmWeight = 0.2;

    /** 最终评分 Redis 缓存 TTL（秒） */
    private long ttlSeconds = 180;

    /** 全图 PageRank 缓存 TTL（秒） */
    private long pageRankCacheSeconds = 180;

    /** 全图 PageRank 定时刷新间隔（毫秒） */
    private long pageRankRefreshMs = 180_000;

    /** 应用启动后首次 PageRank 刷新延迟（毫秒） */
    private long pageRankInitialDelayMs = 5_000;

    /** PageRank 迭代次数 */
    private int pageRankIterations = 20;

    /** PageRank 阻尼系数 */
    private double pageRankDamping = 0.85;

    /** 是否开启 LLM 风险评分；关闭时使用规则兜底分 */
    private boolean llmEnabled = true;

    /** LLM 评分缓存 TTL（秒），避免每 3 分钟重复调用大模型 */
    private long llmCacheSeconds = 1_800;

    /** LLM 调用失败/兜底结果缓存 TTL（秒），短缓存避免持续打爆模型 */
    private long llmFallbackCacheSeconds = 60;
}
