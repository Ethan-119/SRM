package com.srm.modules.agent.service;

import com.srm.modules.agent.dto.ChatMessage;
import com.srm.modules.agent.entity.AgentMessage;
import com.srm.modules.agent.mapper.AgentMessageMapper;
import org.junit.jupiter.api.Test;
import org.springframework.data.redis.core.ListOperations;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.test.util.ReflectionTestUtils;

import java.time.Duration;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.doThrow;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class ChatHistoryServiceTest {

    @Test
    @SuppressWarnings("unchecked")
    void coldCacheWithoutSummaryPreheatsMessagesAndSetsTtl() {
        AgentMessageMapper messageMapper = mock(AgentMessageMapper.class);
        StringRedisTemplate redisTemplate = mock(StringRedisTemplate.class);
        ListOperations<String, String> listOperations = mock(ListOperations.class);
        ChatSummaryService summaryService = mock(ChatSummaryService.class);

        when(redisTemplate.opsForList()).thenReturn(listOperations);
        when(listOperations.range(anyString(), eq(0L), eq(-1L))).thenReturn(List.of());
        when(summaryService.getPendingMessages(1L, "s1")).thenReturn(List.of());
        when(summaryService.getLastSummarizedMessageId(1L, "s1")).thenReturn(0L);

        AgentMessage user = message("user", "你好");
        AgentMessage assistant = message("assistant", "您好");
        // Mapper 按 ID 倒序返回，service 反转后恢复为时间正序
        when(messageMapper.selectList(any())).thenReturn(List.of(assistant, user));

        ChatHistoryService service = new ChatHistoryService(messageMapper, redisTemplate, summaryService);
        ReflectionTestUtils.setField(service, "historyWindow", 16);
        ReflectionTestUtils.setField(service, "memoryTtlMinutes", 30L);
        ReflectionTestUtils.setField(service, "preheatMaxMessages", 200);

        List<ChatMessage> result = service.get("s1", 1L);

        assertThat(result).extracting(ChatMessage::getContent).containsExactly("你好", "您好");
        verify(listOperations).rightPushAll(anyString(), anyList());
        verify(redisTemplate).expire(anyString(), eq(Duration.ofMinutes(30)));
    }

    @Test
    @SuppressWarnings("unchecked")
    void redisReadFailureFallsBackToPostgresAndReturnsMessages() {
        AgentMessageMapper messageMapper = mock(AgentMessageMapper.class);
        StringRedisTemplate redisTemplate = mock(StringRedisTemplate.class);
        ListOperations<String, String> listOperations = mock(ListOperations.class);
        ChatSummaryService summaryService = mock(ChatSummaryService.class);

        when(redisTemplate.opsForList()).thenReturn(listOperations);
        when(listOperations.range(anyString(), eq(0L), eq(-1L)))
                .thenThrow(new RuntimeException("redis down"));
        when(listOperations.rightPushAll(anyString(), anyList()))
                .thenThrow(new RuntimeException("redis down"));
        when(summaryService.getPendingMessages(1L, "s1")).thenReturn(List.of());
        when(summaryService.getLastSummarizedMessageId(1L, "s1")).thenReturn(0L);
        when(messageMapper.selectList(any())).thenReturn(List.of(message("assistant", "您好"), message("user", "你好")));

        ChatHistoryService service = new ChatHistoryService(messageMapper, redisTemplate, summaryService);
        ReflectionTestUtils.setField(service, "historyWindow", 16);
        ReflectionTestUtils.setField(service, "memoryTtlMinutes", 30L);
        ReflectionTestUtils.setField(service, "preheatMaxMessages", 200);

        List<ChatMessage> result = service.get("s1", 1L);

        assertThat(result).extracting(ChatMessage::getContent).containsExactly("你好", "您好");
    }

    @Test
    @SuppressWarnings("unchecked")
    void appendPersistsToPostgresEvenWhenRedisWriteFails() {
        AgentMessageMapper messageMapper = mock(AgentMessageMapper.class);
        StringRedisTemplate redisTemplate = mock(StringRedisTemplate.class);
        ListOperations<String, String> listOperations = mock(ListOperations.class);
        ChatSummaryService summaryService = mock(ChatSummaryService.class);

        when(redisTemplate.opsForList()).thenReturn(listOperations);
        doThrow(new RuntimeException("redis down")).when(listOperations)
                .rightPush(anyString(), anyString());

        ChatHistoryService service = new ChatHistoryService(messageMapper, redisTemplate, summaryService);
        ReflectionTestUtils.setField(service, "historyWindow", 16);
        ReflectionTestUtils.setField(service, "memoryTtlMinutes", 30L);
        ReflectionTestUtils.setField(service, "preheatMaxMessages", 200);

        service.append("s1", 1L, new ChatMessage("user", "你好"));

        verify(messageMapper).insert(any(AgentMessage.class));
    }

    private AgentMessage message(String role, String content) {
        AgentMessage message = new AgentMessage();
        message.setId(1L);
        message.setRole(role);
        message.setContent(content);
        return message;
    }
}
