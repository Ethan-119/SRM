package com.srm.modules.agent.service;

import com.srm.modules.agent.entity.AgentMemorySummary;
import com.srm.modules.agent.mapper.AgentMemorySummaryMapper;
import org.junit.jupiter.api.Test;
import org.redisson.api.RedissonClient;
import org.springframework.ai.chat.client.ChatClient;
import org.springframework.data.redis.core.ListOperations;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.ValueOperations;
import org.springframework.test.util.ReflectionTestUtils;

import java.time.Duration;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class ChatSummaryServiceTest {

    @Test
    @SuppressWarnings("unchecked")
    void redisMissLoadsLatestSummaryFromPostgresAndPreheatsWithTtl() {
        StringRedisTemplate redisTemplate = mock(StringRedisTemplate.class);
        ValueOperations<String, String> valueOperations = mock(ValueOperations.class);
        RedissonClient redissonClient = mock(RedissonClient.class);
        ChatClient chatClient = mock(ChatClient.class);
        AgentMemorySummaryMapper summaryMapper = mock(AgentMemorySummaryMapper.class);

        when(redisTemplate.opsForValue()).thenReturn(valueOperations);
        when(valueOperations.get(anyString())).thenReturn(null, "{\"summary\":\"旧摘要\",\"lastMessageId\":\"88\"}");
        AgentMemorySummary latest = new AgentMemorySummary();
        latest.setId(10L);
        latest.setUserId(1L);
        latest.setSessionId("s1");
        latest.setSummary("旧摘要");
        latest.setLastMessageId(88L);
        when(summaryMapper.selectOne(any())).thenReturn(latest);

        ChatSummaryService service = new ChatSummaryService(
                redisTemplate, redissonClient, chatClient, summaryMapper);
        ReflectionTestUtils.setField(service, "memoryTtlMinutes", 30L);
        ReflectionTestUtils.setField(service, "summaryMaxChars", 1000);

        assertThat(service.getSummary(1L, "s1")).isEqualTo("旧摘要");
        assertThat(service.getLastSummarizedMessageId(1L, "s1")).isEqualTo(88L);
        verify(valueOperations).set(anyString(), anyString());
        verify(redisTemplate, org.mockito.Mockito.atLeastOnce()).expire(anyString(), eq(Duration.ofMinutes(30)));
    }

    @Test
    @SuppressWarnings("unchecked")
    void pendingReadFailureReturnsEmptyInsteadOfBreakingChat() {
        StringRedisTemplate redisTemplate = mock(StringRedisTemplate.class);
        ListOperations<String, String> listOperations = mock(ListOperations.class);
        RedissonClient redissonClient = mock(RedissonClient.class);
        ChatClient chatClient = mock(ChatClient.class);
        AgentMemorySummaryMapper summaryMapper = mock(AgentMemorySummaryMapper.class);
        when(redisTemplate.opsForList()).thenReturn(listOperations);
        when(listOperations.range(anyString(), eq(0L), eq(-1L)))
                .thenThrow(new RuntimeException("redis down"));

        ChatSummaryService service = new ChatSummaryService(
                redisTemplate, redissonClient, chatClient, summaryMapper);

        assertThat(service.getPendingMessages(1L, "s1")).isEmpty();
    }
}
