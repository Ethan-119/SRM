package com.srm.modules.agent.service;

import cn.hutool.json.JSONObject;
import cn.hutool.json.JSONUtil;
import com.srm.common.CacheConstants;
import com.srm.modules.agent.dto.ChatMessage;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.redisson.api.RLock;
import org.redisson.api.RedissonClient;
import org.springframework.ai.chat.client.ChatClient;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.DefaultRedisScript;
import org.springframework.scheduling.annotation.Async;
import org.springframework.stereotype.Service;

import java.util.List;

/**
 * 会话滚动摘要服务。
 *
 * <p>原始消息窗口满 8 轮（16 条）后，将本批消息原子移动到 pending 列表并异步生成摘要；
 * 摘要成功后写入独立 summary key、删除 pending，历史原始消息继续从空闲窗口累积。
 * 摘要失败时保留 pending，下次 assistant 落库后自动重试；Redis 异常时由 PG 原始消息兜底。</p>
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class ChatSummaryService {

    /** 原子移动：仅当窗口末尾是 assistant（完整轮次）且数量达到阈值时，把前 batchSize 条移到 pending。 */
    private static final DefaultRedisScript<Long> MOVE_BATCH_SCRIPT = new DefaultRedisScript<>("""
            local batchSize = tonumber(ARGV[1])
            local items = redis.call('LRANGE', KEYS[1], 0, -1)
            if #items < batchSize then
                return 0
            end
            local ok, lastObj = pcall(cjson.decode, items[#items])
            if not ok or lastObj.role ~= 'assistant' then
                return 0
            end
            redis.call('DEL', KEYS[2])
            for i = 1, batchSize do
                redis.call('RPUSH', KEYS[2], items[i])
            end
            redis.call('LTRIM', KEYS[1], batchSize, -1)
            return 1
            """, Long.class);

    private final StringRedisTemplate stringRedisTemplate;
    private final RedissonClient redissonClient;
    private final ChatClient chatClient;

    @Value("${srm.agent.summary-max-chars:1000}")
    private int summaryMaxChars;

    /** 获取当前滚动摘要，供组装 LLM 上下文使用。 */
    public String getSummary(Long userId, String sessionId) {
        return readState(userId, sessionId).summary();
    }

    /** 最近一次成功摘要覆盖到的 PG 消息 ID，用于 Redis 未命中时只回源未摘要消息。 */
    public long getLastSummarizedMessageId(Long userId, String sessionId) {
        return readState(userId, sessionId).lastMessageId();
    }

    /** 获取摘要生成中的 pending 原始消息，用于摘要完成前保持上下文不丢失。 */
    public List<ChatMessage> getPendingMessages(Long userId, String sessionId) {
        List<String> entries = stringRedisTemplate.opsForList().range(pendingKey(userId, sessionId), 0, -1);
        if (entries == null || entries.isEmpty()) {
            return List.of();
        }
        return entries.stream().map(this::parseChatMessage).toList();
    }

    /** 清理会话摘要与摘要过程中的缓冲消息。 */
    public void clear(Long userId, String sessionId) {
        stringRedisTemplate.delete(summaryKey(userId, sessionId));
        stringRedisTemplate.delete(pendingKey(userId, sessionId));
    }

    /**
     * 在会话历史锁内同步执行：窗口满 8 轮时原子移入 pending；
     * 若 pending 已存在（上次摘要失败）则返回 true，交给异步任务重试。
     */
    public boolean prepareBatch(Long userId, String sessionId, int batchSize) {
        if (userId == null || sessionId == null || sessionId.isBlank() || batchSize <= 0) {
            return false;
        }
        String pendingKey = pendingKey(userId, sessionId);
        Long pendingSize = stringRedisTemplate.opsForList().size(pendingKey);
        if (pendingSize != null && pendingSize > 0) {
            return true;
        }
        Long moved = stringRedisTemplate.execute(MOVE_BATCH_SCRIPT,
                List.of(historyKey(userId, sessionId), pendingKey), String.valueOf(batchSize));
        return moved != null && moved > 0;
    }

    /**
     * 异步生成 pending 批次的滚动摘要：成功则原子替换摘要并清空 pending；
     * 失败则保留 pending，下轮 assistant 落库后自动重试。
     */
    @Async("taskExecutor")
    public void summarizePendingAsync(Long userId, String sessionId) {
        if (userId == null || sessionId == null || sessionId.isBlank()) {
            return;
        }
        RLock lock = redissonClient.getLock(CacheConstants.LOCK_AGENT_SUMMARY + userId + ":" + sessionId);
        if (!lock.tryLock()) {
            return;
        }
        try {
            String pendingKey = pendingKey(userId, sessionId);
            List<String> pendingEntries = stringRedisTemplate.opsForList().range(pendingKey, 0, -1);
            if (pendingEntries == null || pendingEntries.isEmpty()) {
                return;
            }

            SummaryState state = readState(userId, sessionId);
            String newSummary = summarize(state.summary(), pendingEntries);
            if (newSummary == null || newSummary.isBlank()) {
                log.warn("[AgentMemory] 摘要结果为空，保留 pending 等待重试 userId={} sessionId={}", userId, sessionId);
                return;
            }

            // clear() 可能在摘要生成期间清理了会话，避免把已清空会话的摘要写回 Redis
            Long stillPending = stringRedisTemplate.opsForList().size(pendingKey);
            if (stillPending == null || stillPending == 0) {
                log.info("[AgentMemory] 摘要任务完成但会话缓冲已清理，跳过写入 userId={} sessionId={}", userId, sessionId);
                return;
            }

            long lastMessageId = extractLastMessageId(pendingEntries);
            saveState(userId, sessionId, new SummaryState(newSummary, lastMessageId));
            stringRedisTemplate.delete(pendingKey);
            log.info("[AgentMemory] 滚动摘要更新完成 userId={} sessionId={} summarizedToMessageId={} summaryLength={}",
                    userId, sessionId, lastMessageId, newSummary.length());
        } catch (Exception e) {
            log.warn("[AgentMemory] 会话摘要生成失败，保留 pending 等待下轮重试 userId={} sessionId={}: {}",
                    userId, sessionId, e.getMessage());
        } finally {
            if (lock.isHeldByCurrentThread()) {
                lock.unlock();
            }
        }
    }

    private String summarize(String oldSummary, List<String> pendingEntries) {
        int maxChars = summaryMaxChars > 0 ? summaryMaxChars : 1000;
        StringBuilder dialog = new StringBuilder();
        for (String raw : pendingEntries) {
            JSONObject obj = JSONUtil.parseObj(raw);
            String role = obj.getStr("role");
            String content = obj.getStr("content");
            dialog.append("user".equalsIgnoreCase(role) ? "用户：" : "助手：")
                    .append(content == null ? "" : content)
                    .append('\n');
        }
        String old = (oldSummary == null || oldSummary.isBlank()) ? "无" : oldSummary;
        String system = """
                你是会话记忆压缩器。请把“已有摘要”和“新增对话”合并成一份新的滚动摘要。
                必须保留：用户目标、偏好、已确认事实、关键约束、未完成任务和重要结论。
                忽略寒暄、重复表达和无关细节；不得编造；使用简体中文分点输出；总长度不超过 %d 字。
                """.formatted(Math.max(200, maxChars));
        String user = "已有摘要：\n" + old
                + "\n\n新增对话：\n" + dialog
                + "\n请只输出合并后的新摘要，不要输出其他说明。";
        String result = chatClient.prompt()
                .system(system)
                .user(user)
                .call()
                .content();
        if (result == null || result.isBlank()) {
            return "";
        }
        String trimmed = result.trim();
        if (trimmed.length() > maxChars) {
            trimmed = trimmed.substring(0, maxChars);
        }
        return trimmed;
    }

    private SummaryState readState(Long userId, String sessionId) {
        try {
            String raw = stringRedisTemplate.opsForValue().get(summaryKey(userId, sessionId));
            if (raw == null || raw.isBlank()) {
                return new SummaryState("", 0L);
            }
            JSONObject obj = JSONUtil.parseObj(raw);
            String summary = obj.getStr("summary");
            String lastMessageIdStr = obj.getStr("lastMessageId");
            long lastMessageId = 0L;
            if (lastMessageIdStr != null && !lastMessageIdStr.isBlank()) {
                try {
                    lastMessageId = Long.parseLong(lastMessageIdStr);
                } catch (NumberFormatException ignored) {
                    // 兼容损坏的 lastMessageId，按未摘要处理
                }
            }
            return new SummaryState(summary == null ? "" : summary, lastMessageId);
        } catch (Exception e) {
            log.warn("[AgentMemory] 读取会话摘要失败 userId={} sessionId={}: {}", userId, sessionId, e.getMessage());
            return new SummaryState("", 0L);
        }
    }

    private void saveState(Long userId, String sessionId, SummaryState state) {
        JSONObject obj = new JSONObject();
        obj.set("summary", state.summary());
        obj.set("lastMessageId", String.valueOf(state.lastMessageId()));
        stringRedisTemplate.opsForValue().set(summaryKey(userId, sessionId), JSONUtil.toJsonStr(obj));
    }

    private ChatMessage parseChatMessage(String raw) {
        try {
            JSONObject obj = JSONUtil.parseObj(raw);
            return new ChatMessage(obj.getStr("role"), obj.getStr("content"));
        } catch (Exception e) {
            return new ChatMessage("assistant", "");
        }
    }

    private long extractLastMessageId(List<String> pendingEntries) {
        if (pendingEntries == null || pendingEntries.isEmpty()) {
            return 0L;
        }
        try {
            JSONObject obj = JSONUtil.parseObj(pendingEntries.get(pendingEntries.size() - 1));
            String id = obj.getStr("id");
            return id == null || id.isBlank() ? 0L : Long.parseLong(id);
        } catch (Exception e) {
            return 0L;
        }
    }

    private String historyKey(Long userId, String sessionId) {
        return CacheConstants.AGENT_HISTORY_KEY + userId + ":" + sessionId;
    }

    private String pendingKey(Long userId, String sessionId) {
        return CacheConstants.AGENT_SUMMARY_PENDING_KEY + userId + ":" + sessionId;
    }

    private String summaryKey(Long userId, String sessionId) {
        return CacheConstants.AGENT_SUMMARY_KEY + userId + ":" + sessionId;
    }

    private record SummaryState(String summary, long lastMessageId) {
    }
}