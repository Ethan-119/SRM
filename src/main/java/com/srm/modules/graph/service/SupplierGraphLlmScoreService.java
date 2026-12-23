package com.srm.modules.graph.service;

import cn.hutool.json.JSONObject;
import cn.hutool.json.JSONUtil;
import com.srm.common.CacheConstants;
import com.srm.modules.graph.config.SupplierGraphScoreProperties;
import com.srm.modules.graph.dto.SupplierRiskProfile;
import lombok.extern.slf4j.Slf4j;
import org.springframework.ai.chat.client.ChatClient;
import org.springframework.ai.chat.model.ChatModel;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.scheduling.annotation.Async;
import org.springframework.stereotype.Service;

import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 供应商图谱评分中的 LLM 定性风险分。
 *
 * <p>LLM 调用不放在查询热路径：查询时只读 Redis 缓存，缓存不存在时使用规则兜底分，
 * 同时异步调用 LLM 刷新缓存。这样接口不会因为大模型慢而拖高 P95/P99。</p>
 */
@Slf4j
@Service
public class SupplierGraphLlmScoreService {

    private static final Pattern NUMBER = Pattern.compile("\\d+(?:\\.\\d+)?");

    private final ChatClient chatClient;
    private final StringRedisTemplate stringRedisTemplate;
    private final SupplierGraphScoreProperties properties;

    public SupplierGraphLlmScoreService(ChatModel chatModel,
                                        StringRedisTemplate stringRedisTemplate,
                                        SupplierGraphScoreProperties properties) {
        this.chatClient = ChatClient.builder(chatModel).build();
        this.stringRedisTemplate = stringRedisTemplate;
        this.properties = properties;
    }

    /** 读取已缓存的 LLM 风险分；没有缓存时返回 empty。 */
    public Optional<LlmScoreResult> getCached(Long supplierId) {
        String key = CacheConstants.GRAPH_LLM_SCORE_KEY + supplierId;
        try {
            String json = stringRedisTemplate.opsForValue().get(key);
            if (json == null || json.isBlank()) {
                return Optional.empty();
            }
            JSONObject obj = JSONUtil.parseObj(json);
            Object scoreObj = obj.get("score");
            Object reasonObj = obj.get("reason");
            Object fallbackObj = obj.get("fallback");
            double score = scoreObj == null ? 0.5 : clamp(Double.parseDouble(scoreObj.toString()), 0, 1);
            String reason = reasonObj == null ? "" : reasonObj.toString();
            boolean fallback = fallbackObj != null && Boolean.parseBoolean(fallbackObj.toString());
            return Optional.of(new LlmScoreResult(score, reason, fallback));
        } catch (Exception e) {
            log.warn("[GraphScore] 读取 LLM 评分缓存失败 supplierId={}: {}", supplierId, e.getMessage());
            return Optional.empty();
        }
    }

    /** 规则兜底分：LLM 缓存未命中或调用失败时，保证查询链路不被阻塞。 */
    public LlmScoreResult fallback(SupplierRiskProfile profile, String reason) {
        return new LlmScoreResult(heuristicScore(profile), reason, true);
    }

    /**
     * 异步调用 LLM 重新计算并缓存风险分。
     * 由 {@code SupplierGraphScoreService} 跨 Bean 调用，确保 @Async 代理生效。
     */
    @Async("taskExecutor")
    public void refreshAsync(SupplierRiskProfile profile,
                            double hhiScore,
                            double pageRankScore,
                            double relationRiskScore) {
        if (!properties.isLlmEnabled()) {
            return;
        }
        Long supplierId = profile.supplierId();
        String key = CacheConstants.GRAPH_LLM_SCORE_KEY + supplierId;
        try {
            String system = """
                    你是供应商风险评分器。请根据供应商的图谱画像、供应集中度风险、关系中心度风险、关联风险穿透风险，
                    给出一个 0 到 1 之间的综合定性风险分：分数越高风险越高，0 表示很低风险，1 表示极高风险。
                    只输出一个数字，不要输出解释、单位、百分号或其它文字。
                    """;
            String user = buildPrompt(profile, hhiScore, pageRankScore, relationRiskScore);
            String text = chatClient.prompt()
                    .system(system)
                    .user(user)
                    .call()
                    .content();
            Double parsed = parseScore(text);
            if (parsed == null) {
                LlmScoreResult fallback = new LlmScoreResult(heuristicScore(profile),
                        "LLM 输出无法解析，使用规则兜底", true);
                writeCache(key, fallback, properties.getLlmFallbackCacheSeconds());
                return;
            }
            LlmScoreResult result = new LlmScoreResult(parsed, "LLM 基于供应商画像与图谱风险综合评估", false);
            writeCache(key, result, properties.getLlmCacheSeconds());
        } catch (Exception e) {
            log.warn("[GraphScore] LLM 评分失败 supplierId={}，使用规则兜底: {}", supplierId, e.getMessage());
            LlmScoreResult fallback = new LlmScoreResult(heuristicScore(profile),
                    "LLM 调用失败，使用规则兜底", true);
            writeCache(key, fallback, properties.getLlmFallbackCacheSeconds());
        }
    }

    private String buildPrompt(SupplierRiskProfile profile,
                                 double hhiScore,
                                 double pageRankScore,
                                 double relationRiskScore) {
        return "供应商ID：" + profile.supplierId() + "\n"
                + "供应商名称：" + valueOrUnknown(profile.supplierName()) + "\n"
                + "状态：" + valueOrUnknown(profile.status()) + "\n"
                + "信用等级：" + valueOrUnknown(profile.creditLevel()) + "\n"
                + "主营品类：" + valueOrUnknown(profile.category()) + "\n"
                + "地区：" + valueOrUnknown(profile.regionName())
                + "（地域风险：" + valueOrUnknown(profile.regionRiskTag()) + "）\n"
                + "供应物料：" + summarize(profile.materials(), 10) + "\n"
                + "关联供应商数量：" + (profile.relatedSuppliers() == null ? 0 : profile.relatedSuppliers().size()) + "\n"
                + "关联供应商示例：" + summarize(profile.relatedSuppliers(), 8) + "\n"
                + "资质证书：" + summarize(profile.certs(), 8) + "\n"
                + "HHI 供应集中度风险分：" + round4(hhiScore) + "\n"
                + "graphPageRank 关系中心度风险分：" + round4(pageRankScore) + "\n"
                + "关联风险穿透风险分：" + round4(relationRiskScore) + "\n"
                + "请只输出 0~1 的风险分数字。";
    }

    private double heuristicScore(SupplierRiskProfile profile) {
        double score = 0.5;

        String status = profile.status() == null ? "" : profile.status();
        score += switch (status) {
            case "黑名单" -> 0.40;
            case "冻结" -> 0.25;
            case "待审核" -> 0.10;
            case "注册" -> 0.05;
            case "已准入" -> -0.05;
            case "合作中" -> -0.10;
            default -> 0.0;
        };

        String credit = profile.creditLevel() == null ? "" : profile.creditLevel().toUpperCase();
        score += switch (credit) {
            case "AAA" -> -0.15;
            case "AA" -> -0.08;
            case "A" -> 0.0;
            case "BBB" -> 0.08;
            default -> 0.10;
        };

        String regionRisk = profile.regionRiskTag() == null ? "" : profile.regionRiskTag();
        score += switch (regionRisk) {
            case "高风险" -> 0.15;
            case "关注" -> 0.05;
            default -> 0.0;
        };

        int relatedCount = profile.relatedSuppliers() == null ? 0 : profile.relatedSuppliers().size();
        score += Math.min(0.15, relatedCount * 0.03);

        return round4(clamp(score, 0, 1));
    }

    private void writeCache(String key, LlmScoreResult result, long ttlSeconds) {
        if (ttlSeconds <= 0) {
            return;
        }
        try {
            Map<String, Object> cache = new LinkedHashMap<>();
            cache.put("score", result.score());
            cache.put("reason", result.reason());
            cache.put("fallback", result.fallback());
            stringRedisTemplate.opsForValue().set(key, JSONUtil.toJsonStr(cache), Duration.ofSeconds(ttlSeconds));
        } catch (Exception e) {
            log.warn("[GraphScore] 写入 LLM 评分缓存失败 key={}: {}", key, e.getMessage());
        }
    }

    private Double parseScore(String text) {
        if (text == null || text.isBlank()) {
            return null;
        }
        Matcher matcher = NUMBER.matcher(text);
        if (!matcher.find()) {
            return null;
        }
        double value = Double.parseDouble(matcher.group());
        if (value > 1.0 && value <= 100.0) {
            value = value / 100.0;
        }
        return round4(clamp(value, 0, 1));
    }

    private String summarize(List<String> values, int limit) {
        if (values == null || values.isEmpty()) {
            return "无";
        }
        int n = Math.min(values.size(), limit);
        String joined = String.join("、", values.subList(0, n));
        return values.size() > n ? joined + " 等" + values.size() + "项" : joined;
    }

    private String valueOrUnknown(String value) {
        return value == null || value.isBlank() ? "未知" : value;
    }

    private static double clamp(double v, double min, double max) {
        return Math.max(min, Math.min(max, v));
    }

    private static double round4(double v) {
        return Math.round(v * 10000.0) / 10000.0;
    }

    /** LLM 风险分结果。 */
    public record LlmScoreResult(double score, String reason, boolean fallback) {
    }
}
