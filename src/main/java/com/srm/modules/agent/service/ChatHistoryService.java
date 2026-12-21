package com.srm.modules.agent.service;

import cn.hutool.json.JSONObject;
import cn.hutool.json.JSONUtil;
import com.baomidou.mybatisplus.core.toolkit.Wrappers;
import com.srm.common.CacheConstants;
import com.srm.modules.agent.dto.ChatMessage;
import com.srm.modules.agent.entity.AgentMessage;
import com.srm.modules.agent.mapper.AgentMessageMapper;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.stereotype.Service;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

/**
 * 会话历史存储：PG 长期原文 + Redis 原始窗口 + 滚动摘要。
 *
 * <p>PG 表 {@code srm_agent_message} 保存全量原始消息（长期记忆，前端展示直接读取）；
 * Redis LIST（{@code srm:agent:history:{userId}:{sessionId}}）保存当前尚未摘要的消息窗口；
 * Redis LIST（{@code srm:agent:summary:pending:{userId}:{sessionId}}）保存摘要生成/重试中的批次；
 * Redis STRING（{@code srm:agent:summary:{userId}:{sessionId}}）保存上一批窗口生成的滚动摘要。</p>
 *
 * <p>每轮对话包含 user + assistant 两条消息，默认窗口 16 条即 8 轮完整对话；
 * assistant 落库后异步触发摘要，摘要生成期间的消息暂存 pending 列表，避免上下文丢失。</p>
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class ChatHistoryService {

    private final AgentMessageMapper agentMessageMapper;
    private final StringRedisTemplate stringRedisTemplate;
    private final ChatSummaryService chatSummaryService;

    /** 原始消息窗口大小：默认 8 轮（16 条消息）。 */
    @Value("${srm.agent.history-window:16}")
    private int historyWindow;

    /**
     * 最近未摘要消息（LLM 上下文用）：pending 缓冲优先 + Redis 原始窗口，未命中回源 PG。
     * 按用户隔离。
     */
    public List<ChatMessage> get(String sessionId, Long userId) {
        List<ChatMessage> pending = chatSummaryService.getPendingMessages(userId, sessionId);
        List<ChatMessage> recent = readHistoryCache(userId, sessionId);
        if (!pending.isEmpty() || !recent.isEmpty()) {
            if (pending.isEmpty()) {
                return recent;
            }
            if (recent.isEmpty()) {
                return pending;
            }
            List<ChatMessage> combined = new ArrayList<>(pending.size() + recent.size());
            combined.addAll(pending);
            combined.addAll(recent);
            return combined;
        }

        long lastSummarizedId = chatSummaryService.getLastSummarizedMessageId(userId, sessionId);
        List<AgentMessage> entities = loadRecentFromDb(sessionId, userId, lastSummarizedId);
        fillCache(userId, sessionId, entities);
        return entities.stream().map(this::toChatMessage).toList();
    }

    /** 当前滚动摘要；摘要独立于原始消息，不写入前端聊天记录。 */
    public String getSummary(String sessionId, Long userId) {
        return chatSummaryService.getSummary(userId, sessionId);
    }

    /**
     * 全量历史（前端展示用）：直接查 PG 长期记忆，按用户隔离。
     */
    public List<ChatMessage> getFull(String sessionId, Long userId) {
        List<AgentMessage> list = agentMessageMapper.selectList(
                Wrappers.<AgentMessage>lambdaQuery()
                        .eq(AgentMessage::getSessionId, sessionId)
                        .eq(AgentMessage::getUserId, userId)
                        .orderByAsc(AgentMessage::getId));
        return list.stream().map(this::toChatMessage).toList();
    }

    /**
     * 追加一条消息：先落 PG 长期记忆，再更新 Redis 原始窗口。
     * assistant 消息代表一轮完整对话结束，达到窗口大小后异步生成滚动摘要。
     */
    public void append(String sessionId, Long userId, ChatMessage message) {
        AgentMessage entity = new AgentMessage();
        entity.setSessionId(sessionId);
        entity.setUserId(userId);
        entity.setRole(message.getRole());
        entity.setContent(message.getContent());
        agentMessageMapper.insert(entity);

        String key = historyKey(userId, sessionId);
        int maxBuffered = Math.max(1, historyWindow) * 2;
        stringRedisTemplate.opsForList().rightPush(key, cacheEntry(entity));
        stringRedisTemplate.opsForList().trim(key, -maxBuffered, -1);

        if ("assistant".equalsIgnoreCase(message.getRole())) {
            try {
                int batchSize = Math.max(1, historyWindow);
                // prepareBatch 在 AgentService 的会话历史锁内同步执行，避免摘要移动与上下文读取竞态
                if (chatSummaryService.prepareBatch(userId, sessionId, batchSize)) {
                    chatSummaryService.summarizePendingAsync(userId, sessionId);
                }
            } catch (Exception e) {
                // 摘要调度本身失败不影响主对话；pending/原始窗口仍在，下轮继续尝试
                log.warn("[AgentMemory] 提交摘要任务失败 userId={} sessionId={}: {}",
                        userId, sessionId, e.getMessage());
            }
        }
    }

    /**
     * 清空会话：删除 PG 长期原文 + Redis 原始窗口 + pending 缓冲 + 滚动摘要。
     */
    public void clear(String sessionId, Long userId) {
        agentMessageMapper.delete(Wrappers.<AgentMessage>lambdaQuery()
                .eq(AgentMessage::getSessionId, sessionId)
                .eq(AgentMessage::getUserId, userId));
        stringRedisTemplate.delete(historyKey(userId, sessionId));
        chatSummaryService.clear(userId, sessionId);
    }

    private List<ChatMessage> readHistoryCache(Long userId, String sessionId) {
        String key = historyKey(userId, sessionId);
        List<String> cached = stringRedisTemplate.opsForList().range(key, 0, -1);
        if (cached == null || cached.isEmpty()) {
            return List.of();
        }
        List<ChatMessage> result = new ArrayList<>(cached.size());
        for (String raw : cached) {
            try {
                JSONObject obj = JSONUtil.parseObj(raw);
                // 旧版本缓存没有消息 ID，直接丢弃后回源 PG 重建，避免摘要游标失真
                if (obj.getStr("id") == null) {
                    stringRedisTemplate.delete(key);
                    return List.of();
                }
                result.add(new ChatMessage(obj.getStr("role"), obj.getStr("content")));
            } catch (Exception e) {
                stringRedisTemplate.delete(key);
                return List.of();
            }
        }
        return result;
    }

    private List<AgentMessage> loadRecentFromDb(String sessionId, Long userId, long lastSummarizedId) {
        List<AgentMessage> list = agentMessageMapper.selectList(
                Wrappers.<AgentMessage>lambdaQuery()
                        .eq(AgentMessage::getSessionId, sessionId)
                        .eq(AgentMessage::getUserId, userId)
                        .gt(lastSummarizedId > 0, AgentMessage::getId, lastSummarizedId)
                        .orderByDesc(AgentMessage::getId)
                        .last("LIMIT " + Math.max(1, historyWindow)));
        Collections.reverse(list);
        return list;
    }

    private void fillCache(Long userId, String sessionId, List<AgentMessage> messages) {
        if (messages == null || messages.isEmpty()) {
            return;
        }
        String key = historyKey(userId, sessionId);
        stringRedisTemplate.opsForList().rightPushAll(
                key, messages.stream().map(this::cacheEntry).toList());
        stringRedisTemplate.opsForList().trim(key, -Math.max(1, historyWindow), -1);
    }

    private ChatMessage toChatMessage(AgentMessage entity) {
        return new ChatMessage(entity.getRole(), entity.getContent());
    }

    private String cacheEntry(AgentMessage entity) {
        JSONObject obj = new JSONObject();
        obj.set("id", entity.getId() == null ? null : String.valueOf(entity.getId()));
        obj.set("role", entity.getRole());
        obj.set("content", entity.getContent());
        return JSONUtil.toJsonStr(obj);
    }

    private ChatMessage parseCacheMessage(String raw) {
        try {
            JSONObject obj = JSONUtil.parseObj(raw);
            return new ChatMessage(obj.getStr("role"), obj.getStr("content"));
        } catch (Exception e) {
            return new ChatMessage("assistant", "");
        }
    }

    private String historyKey(Long userId, String sessionId) {
        return CacheConstants.AGENT_HISTORY_KEY + userId + ":" + sessionId;
    }
}