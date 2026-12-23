package com.srm.modules.agent.service;

import cn.hutool.json.JSONObject;
import cn.hutool.json.JSONUtil;
import com.baomidou.mybatisplus.core.toolkit.Wrappers;
import com.srm.common.CacheConstants;
import com.srm.modules.agent.dto.ChatMessage;
import com.srm.modules.agent.entity.AgentMemorySummary;
import com.srm.modules.agent.mapper.AgentMemorySummaryMapper;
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

import java.time.Duration;
import java.util.List;
import java.util.concurrent.TimeUnit;

/**
 * 会话滚动摘要服务。
 *
 * <p>PostgreSQL {@code srm_agent_memory_summary} 保存每次生成的摘要快照，作为长期记忆；
 * Redis 只缓存每个会话最近一条摘要，默认 30 分钟滑动 TTL。原始消息窗口满 8 轮后，
 * 将本批消息原子移动到 pending 列表并异步生成摘要；摘要成功后先写 PG，再更新 Redis
 * summary key 并删除 pending。摘要失败时保留 pending，下次 assistant 落库后重试。</p>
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
    private final AgentMemorySummaryMapper agentMemorySummaryMapper;

    @Value("${srm.agent.summary-max-chars:1000}")
    private int summaryMaxChars;

    /** Redis 会话热数据 TTL（分钟），默认 30 分钟，读写滑动续期。 */
    @Value("${srm.agent.memory-ttl-minutes:30}")
    private long memoryTtlMinutes;

    /** 获取当前滚动摘要，供组装 LLM 上下文使用；Redis 未命中时从 PG 预热。 */
    public String getSummary(Long userId, String sessionId) {
        return readState(userId, sessionId).summary();
    }

    /** 最近一次成功摘要覆盖到的 PG 消息 ID，用于 Redis 未命中时只回源未摘要消息。 */
    public long getLastSummarizedMessageId(Long userId, String sessionId) {
        return readState(userId, sessionId).lastMessageId();
    }

    /** 获取摘要生成中的 pending 原始消息，用于摘要完成前保持上下文不丢失。 */
    public List<ChatMessage> getPendingMessages(Long userId, String sessionId) {
        String key = pendingKey(userId, sessionId);
        try {
            List<String> entries = stringRedisTemplate.opsForList().range(key, 0, -1);
            if (entries == null || entries.isEmpty()) {
                return List.of();
            }
            touch(key);
            return entries.stream().map(this::parseChatMessage).toList();
        } catch (Exception e) {
            log.warn("[AgentMemory] 读取 Redis pending 消息失败，按无 pending 处理 userId={} sessionId={}: {}",
                    userId, sessionId, e.getMessage());
            return List.of();
        }
    }

    /** 清理会话摘要、摘要历史和摘要过程中的缓冲消息。 */
    public void clear(Long userId, String sessionId) {
        RLock lock = redissonClient.getLock(CacheConstants.LOCK_AGENT_SUMMARY + userId + ":" + sessionId);
        boolean locked = false;
        try {
            // 等待正在进行的摘要生成结束，避免清理后异步任务又把摘要写回
            locked = lock.tryLock(10, TimeUnit.SECONDS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        } catch (Exception e) {
            log.warn("[AgentMemory] 清理摘要时获取互斥锁失败，继续清理持久化数据 userId={} sessionId={}: {}",
                    userId, sessionId, e.getMessage());
        }
        try {
            agentMemorySummaryMapper.delete(
                    Wrappers.<AgentMemorySummary>lambdaQuery()
                            .eq(AgentMemorySummary::getUserId, userId)
                            .eq(AgentMemorySummary::getSessionId, sessionId));
            deleteRedisQuietly(summaryKey(userId, sessionId));
            deleteRedisQuietly(pendingKey(userId, sessionId));
        } finally {
            if (locked) {
                try {
                    if (lock.isHeldByCurrentThread()) {
                        lock.unlock();
                    }
                } catch (Exception e) {
                    log.warn("[AgentMemory] 释放摘要清理锁失败 userId={} sessionId={}: {}",
                            userId, sessionId, e.getMessage());
                }
            }
        }
    }

    /**
     * 在会话历史锁内同步执行：窗口满 8 轮时原子移入 pending；
     * 若 pending 已存在（上次摘要失败）则返回 true，交给异步任务重试。
     */
    public boolean prepareBatch(Long userId, String sessionId, int batchSize) {
        if (userId == null || sessionId == null || sessionId.isBlank() || batchSize <= 0) {
            return false;
        }
        try {
            String pendingKey = pendingKey(userId, sessionId);
            Long pendingSize = stringRedisTemplate.opsForList().size(pendingKey);
            if (pendingSize != null && pendingSize > 0) {
                touch(pendingKey);
                return true;
            }
            Long moved = stringRedisTemplate.execute(MOVE_BATCH_SCRIPT,
                    List.of(historyKey(userId, sessionId), pendingKey), String.valueOf(batchSize));
            if (moved != null && moved > 0) {
                touch(pendingKey);
                touch(historyKey(userId, sessionId));
                return true;
            }
            return false;
        } catch (Exception e) {
            log.warn("[AgentMemory] 准备摘要批次失败，保留窗口等待后续重试 userId={} sessionId={}: {}",
                    userId, sessionId, e.getMessage());
            return false;
        }
    }

    /**
     * 异步生成 pending 批次的滚动摘要：成功则先写 PG 摘要快照、再更新 Redis summary 并清空 pending；
     * 失败则保留 pending，下轮 assistant 落库后自动重试。
     */
    @Async("taskExecutor")
    public void summarizePendingAsync(Long userId, String sessionId) {
        if (userId == null || sessionId == null || sessionId.isBlank()) {
            return;
        }
        RLock lock = redissonClient.getLock(CacheConstants.LOCK_AGENT_SUMMARY + userId + ":" + sessionId);
        boolean locked;
        try {
            locked = lock.tryLock();
        } catch (Exception e) {
            log.warn("[AgentMemory] 获取摘要互斥锁失败，保留 pending 等待重试 userId={} sessionId={}: {}",
                    userId, sessionId, e.getMessage());
            return;
        }
        if (!locked) {
            return;
        }
        try {
            String pendingKey = pendingKey(userId, sessionId);
            List<String> pendingEntries = stringRedisTemplate.opsForList().range(pendingKey, 0, -1);
            if (pendingEntries == null || pendingEntries.isEmpty()) {
                return;
            }
            touch(pendingKey);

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
            deleteRedisQuietly(pendingKey);
            log.info("[AgentMemory] 滚动摘要更新完成 userId={} sessionId={} summarizedToMessageId={} summaryLength={}",
                    userId, sessionId, lastMessageId, newSummary.length());
        } catch (Exception e) {
            log.warn("[AgentMemory] 会话摘要生成失败，保留 pending 等待下轮重试 userId={} sessionId={}: {}",
                    userId, sessionId, e.getMessage());
        } finally {
            try {
                if (lock.isHeldByCurrentThread()) {
                    lock.unlock();
                }
            } catch (Exception e) {
                log.warn("[AgentMemory] 释放摘要任务锁失败 userId={} sessionId={}: {}",
                        userId, sessionId, e.getMessage());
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

    /**
     * 读取最新摘要：Redis 命中则滑动续期；未命中则从 PostgreSQL 读取最近一条摘要并预热 Redis。
     */
    private SummaryState readState(Long userId, String sessionId) {
        String key = summaryKey(userId, sessionId);
        try {
            String raw = stringRedisTemplate.opsForValue().get(key);
            if (raw != null && !raw.isBlank()) {
                touch(key);
                return parseState(raw);
            }
        } catch (Exception e) {
            log.warn("[AgentMemory] 读取 Redis 摘要失败，尝试回源 PG userId={} sessionId={}: {}",
                    userId, sessionId, e.getMessage());
        }

        try {
            AgentMemorySummary latest = agentMemorySummaryMapper.selectOne(
                    Wrappers.<AgentMemorySummary>lambdaQuery()
                            .eq(AgentMemorySummary::getUserId, userId)
                            .eq(AgentMemorySummary::getSessionId, sessionId)
                            .orderByDesc(AgentMemorySummary::getId)
                            .last("LIMIT 1"));
            if (latest == null) {
                return new SummaryState("", 0L);
            }
            SummaryState state = new SummaryState(
                    latest.getSummary() == null ? "" : latest.getSummary(),
                    latest.getLastMessageId() == null ? 0L : latest.getLastMessageId());
            try {
                cacheState(userId, sessionId, state);
            } catch (Exception cacheError) {
                log.warn("[AgentMemory] 摘要已从 PG 读取，但回填 Redis 失败 userId={} sessionId={}: {}",
                        userId, sessionId, cacheError.getMessage());
            }
            return state;
        } catch (Exception e) {
            log.warn("[AgentMemory] 读取 PG 摘要失败 userId={} sessionId={}: {}", userId, sessionId, e.getMessage());
            return new SummaryState("", 0L);
        }
    }

    private void saveState(Long userId, String sessionId, SummaryState state) {
        AgentMemorySummary entity = new AgentMemorySummary();
        entity.setSessionId(sessionId);
        entity.setUserId(userId);
        entity.setSummary(state.summary());
        entity.setLastMessageId(state.lastMessageId());
        agentMemorySummaryMapper.insert(entity);
        try {
            cacheState(userId, sessionId, state);
        } catch (Exception e) {
            // PG 摘要快照已成功写入，Redis 回填失败不影响摘要持久化，后续读取会从 PG 预热
            log.warn("[AgentMemory] 摘要已写 PG，但回填 Redis 失败 userId={} sessionId={}: {}",
                    userId, sessionId, e.getMessage());
        }
    }

    private void cacheState(Long userId, String sessionId, SummaryState state) {
        JSONObject obj = new JSONObject();
        obj.set("summary", state.summary());
        obj.set("lastMessageId", String.valueOf(state.lastMessageId()));
        String key = summaryKey(userId, sessionId);
        stringRedisTemplate.opsForValue().set(key, JSONUtil.toJsonStr(obj));
        touch(key);
    }

    private SummaryState parseState(String raw) {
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
    }

    private void touch(String key) {
        if (memoryTtlMinutes <= 0) {
            return;
        }
        try {
            stringRedisTemplate.expire(key, Duration.ofMinutes(memoryTtlMinutes));
        } catch (Exception e) {
            log.warn("[AgentMemory] 刷新摘要热数据 TTL 失败 key={}: {}", key, e.getMessage());
        }
    }

    private void deleteRedisQuietly(String key) {
        try {
            stringRedisTemplate.delete(key);
        } catch (Exception e) {
            log.warn("[AgentMemory] 删除摘要热数据失败 key={}: {}", key, e.getMessage());
        }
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
