package com.srm.modules.agent.service;

import com.srm.common.CacheConstants;
import com.srm.common.exception.BusinessException;
import com.srm.modules.agent.dto.ChatMessage;
import com.srm.modules.agent.tools.GraphAnalysisTools;
import com.srm.modules.agent.tools.PriceTools;
import com.srm.modules.agent.tools.RagSearchTools;
import com.srm.modules.agent.tools.StatusFlowTools;
import com.srm.modules.agent.tools.SupplierTools;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.redisson.api.RLock;
import org.redisson.api.RedissonClient;
import org.springframework.ai.chat.client.ChatClient;
import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.chat.messages.Message;
import org.springframework.ai.chat.messages.UserMessage;
import org.springframework.stereotype.Service;
import reactor.core.publisher.Flux;

import java.util.List;
import java.util.concurrent.TimeUnit;

/**
 * 内生智能采购 Agent（Spring AI 内嵌）。
 * 直接调用 Java 业务服务工具，替代原 Python HTTP 透传。
 *
 * <p>会话记忆并发控制：Redisson 分布式锁，粒度「用户 + 会话」
 * （srm:lock:agent:memory:history:{userId}:{sessionId}），同一会话串行写、不同会话互不阻塞。</p>
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class AgentService {

    private static final String SYSTEM_PROMPT = """
            你是 SRM 供应商管理系统的智能采购助手，帮助采购人员完成供应商检索、比价和风险评估。
            你可以调用工具完成：
            - 供应商检索与综合评分：先找出候选供应商，拿到价格、交期、质量等基础评分；
            - 历史价格与多供应商比价：查询物料历史成交价格、价格走势，并使用阶梯折扣工具计算采购总成本；
            - 图谱风险分析：供应链集中度风险、替代供应商发现、供应商关联风险穿透、供应商图谱风险评分和采购员画像；
            - 知识库语义检索：当用户询问与已上传文档相关的问题时，调用知识库检索工具获取最相关片段并说明来源。
            当用户要「找出某地区/某品类的供应商并对比」时，优先一次性调用「搜索+评分」工具，再根据需要对候选供应商查询历史价格、计算总成本和复核风险。
            当用户需要决策（选供应商、评估风险、比价定标）时，先收集客观数据，再综合给出结论与推荐，并说明理由。
            回答请使用简洁、结构化（分点/表格）的中文，涉及金额时保留两位小数并带货币单位。

            正文使用简洁的 Markdown：分节标题用 ###，重点内容用 **加粗**；不要输出 HTML，不要使用 *** 或多余的未闭合 Markdown 符号。
            当分析结果适合可视化时，可在正文末尾追加图表数据块（每个块独立用 ```chart 围栏包裹，放在最后）：
            - 仪表盘：{"type":"gauge","title":"标题","value":0.32,"min":0,"max":1,"name":"HHI"}（适合集中度 HHI、综合评分总分；max<=1 时按百分比显示）
            - 雷达图：每个供应商必须单独一个 series，name 使用供应商完整名称，禁止把多个供应商合并成一个 series。例如：{"type":"radar","title":"供应商五维评分对比","indicators":["价格","质量","交期","服务","风险"],"series":[{"name":"供应商A","values":[80,75,90,60,70]},{"name":"供应商B","values":[65,80,85,70,90]}]}
            - 柱状图：{"type":"bar","title":"标题","categories":["物料A","物料B"],"series":[{"name":"我的采购价","values":[100,200]},{"name":"市场均价","values":[110,215]}]}（适合对比）
            - 饼图：{"type":"pie","title":"标题","data":[{"name":"品类","value":12}]}（适合占比）
            要求：JSON 必须合法；所有数字取自工具返回的真实数据，禁止编造；标题简短；雷达图的 series 数量必须等于参与对比的供应商数量。
            """;

    private final ChatClient chatClient;
    private final ChatHistoryService chatHistoryService;
    private final RedissonClient redissonClient;
    private final SupplierTools supplierTools;
    private final PriceTools priceTools;
    private final StatusFlowTools statusFlowTools;
    private final GraphAnalysisTools graphAnalysisTools;
    private final RagSearchTools ragSearchTools;

    /** 非流式对话。 */
    public String chat(String query, String sessionId, Long userId) {
        String sessionKey = normalizeSessionId(sessionId);
        String contentQuery = requireQuery(query);
        String lockKey = CacheConstants.LOCK_AGENT_HISTORY + userId + ":" + sessionKey;
        RLock lock = redissonClient.getLock(lockKey);
        acquire(lock);

        try {
            HistoryContext memory = loadHistoryContext(sessionKey, userId);
            chatHistoryService.append(sessionKey, userId, new ChatMessage("user", contentQuery));

            String answer = chatClient.prompt()
                    .tools(supplierTools, priceTools, statusFlowTools, graphAnalysisTools, ragSearchTools)
                    .system(buildSystemPrompt(memory.summary()))
                    .messages(memory.messages())
                    .user(contentQuery)
                    .call()
                    .content();

            if (answer != null && !answer.isBlank()) {
                chatHistoryService.append(sessionKey, userId, new ChatMessage("assistant", answer));
            }
            return answer == null ? "" : answer;
        } finally {
            unlockIfHeld(lock);
        }
    }

    /** 流式对话（SSE），返回逐 token 的文本流，并在完成/断连时把已生成内容写入历史。 */
    public Flux<String> stream(String query, String sessionId, Long userId) {
        String sessionKey = normalizeSessionId(sessionId);
        String contentQuery = requireQuery(query);
        String lockKey = CacheConstants.LOCK_AGENT_HISTORY + userId + ":" + sessionKey;
        RLock lock = redissonClient.getLock(lockKey);
        acquire(lock);
        long holderThreadId = Thread.currentThread().getId();

        //锁的粒度是Session级别，防止上一条消息答案未生成完毕，所有acquire应该在消息落库之前，以此达到单个消息的锁。
        try {
            HistoryContext memory = loadHistoryContext(sessionKey, userId);
            chatHistoryService.append(sessionKey, userId, new ChatMessage("user", contentQuery));

            StringBuilder full = new StringBuilder();
            return chatClient.prompt()
                    .tools(supplierTools, priceTools, statusFlowTools, graphAnalysisTools, ragSearchTools)
                    .system(buildSystemPrompt(memory.summary()))
                    .messages(memory.messages())
                    .user(contentQuery)
                    .stream()
                    .content()
                    .doOnNext(full::append)
                    .doFinally(sig -> {
                        try {
                            // 完成、取消（断连）、出错都落一次：断连时也能保留已生成的半截内容
                            if (full.length() > 0) {
                                chatHistoryService.append(sessionKey, userId,
                                        new ChatMessage("assistant", full.toString()));
                            }
                        } finally {
                            // 锁在请求线程获取、在 Reactor 线程释放：按持有者线程 ID 解锁
                            lock.unlockAsync(holderThreadId);
                        }
                    });
        } catch (Exception e) {
            unlockIfHeld(lock);
            throw e;
        }
    }

    public List<ChatMessage> history(String sessionId, Long userId) {
        return chatHistoryService.getFull(normalizeSessionId(sessionId), userId);
    }

    /** 清空对话与流式生成共用同一会话锁，避免清理过程中又被流式回调写回消息或摘要。 */
    public void clearHistory(String sessionId, Long userId) {
        sessionId = normalizeSessionId(sessionId);
        String lockKey = CacheConstants.LOCK_AGENT_HISTORY + userId + ":" + sessionId;
        RLock lock = redissonClient.getLock(lockKey);
        acquire(lock);
        try {
            chatHistoryService.clear(sessionId, userId);
        } finally {
            unlockIfHeld(lock);
        }
    }

    /**
     *
     * 触发时机：用户第一条消息的回答还没有生成完毕，此时用户又发送了一条消息
     * @param lock
     */
    private void acquire(RLock lock) {
        try {
            if (!lock.tryLock(10, TimeUnit.SECONDS)) {
                throw new BusinessException(429, "操作过于频繁，请稍后重试");
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new BusinessException("系统繁忙，请稍后重试");
        }
    }

    private String normalizeSessionId(String sessionId) {
        if (sessionId == null || sessionId.isBlank()) {
            return "default";
        }
        String normalized = sessionId.trim();
        if (normalized.length() > 64) {
            throw new BusinessException(400, "会话ID长度不能超过64个字符");
        }
        return normalized;
    }

    private String requireQuery(String query) {
        if (query == null || query.isBlank()) {
            throw new BusinessException(400, "问题不能为空");
        }
        return query.trim();
    }
    private void unlockIfHeld(RLock lock) {
        if (lock == null) {
            return;
        }
        try {
            if (lock.isHeldByCurrentThread()) {
                lock.unlock();
            }
        } catch (Exception e) {
            log.warn("[AgentMemory] 释放会话锁失败 lock={}: {}", lock.getName(), e.getMessage());
        }
    }

    private HistoryContext loadHistoryContext(String sessionId, Long userId) {
        // 先读原始窗口，再读摘要：若摘要刚好完成，最多产生一次重复上下文，不会丢失原始消息
        List<ChatMessage> recent = chatHistoryService.get(sessionId, userId);
        String summary = chatHistoryService.getSummary(sessionId, userId);
        return new HistoryContext(toAiMessages(recent), summary);
    }

    private String buildSystemPrompt(String summary) {
        if (summary == null || summary.isBlank()) {
            return SYSTEM_PROMPT;
        }
        return SYSTEM_PROMPT + "\n\n以下是与当前用户的历史会话摘要，请结合最近对话保持记忆连续性：\n" + summary;
    }

    private List<Message> toAiMessages(List<ChatMessage> messages) {
        if (messages == null) {
            return List.of();
        }
        return messages.stream().map(m -> {
            if ("user".equals(m.getRole())) {
                return (Message) new UserMessage(m.getContent());
            }
            return new AssistantMessage(m.getContent());
        }).toList();
    }

    private record HistoryContext(List<Message> messages, String summary) {
    }
}
