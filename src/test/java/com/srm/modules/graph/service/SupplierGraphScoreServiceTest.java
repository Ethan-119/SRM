package com.srm.modules.graph.service;

import com.srm.modules.graph.config.SupplierGraphScoreProperties;
import com.srm.modules.graph.repository.GraphRepository;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.redisson.api.RLock;
import org.redisson.api.RedissonClient;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.ValueOperations;

import java.util.List;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyMap;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class SupplierGraphScoreServiceTest {

    private SupplierGraphScoreProperties properties;
    private SupplierRiskPersistenceService persistenceService;
    private SupplierGraphScoreService scoreService;

    @BeforeEach
    @SuppressWarnings("unchecked")
    void setUp() throws Exception {
        GraphRepository graphRepository = mock(GraphRepository.class);
        StringRedisTemplate redisTemplate = mock(StringRedisTemplate.class);
        ValueOperations<String, String> valueOperations = mock(ValueOperations.class);
        RedissonClient redissonClient = mock(RedissonClient.class);
        RLock lock = mock(RLock.class);
        SupplierGraphLlmScoreService llmScoreService = mock(SupplierGraphLlmScoreService.class);
        persistenceService = mock(SupplierRiskPersistenceService.class);
        properties = new SupplierGraphScoreProperties();

        when(redisTemplate.opsForValue()).thenReturn(valueOperations);
        when(valueOperations.get(anyString())).thenReturn(null);
        when(redissonClient.getLock(anyString())).thenReturn(lock);
        when(lock.tryLock(anyLong(), anyLong(), any(TimeUnit.class))).thenReturn(true);
        when(lock.isHeldByCurrentThread()).thenReturn(false);
        when(persistenceService.read(1L)).thenReturn(null);
        when(graphRepository.query(anyString(), anyMap())).thenReturn(List.of());

        scoreService = new SupplierGraphScoreService(
                graphRepository,
                redisTemplate,
                redissonClient,
                properties,
                llmScoreService,
                persistenceService);
    }

    @Test
    void queryReadMissIsReadOnlyAndDoesNotPersistRiskScore() {
        assertThat(scoreService.getScore(1L)).isNull();
        verify(persistenceService, never()).save(any());
    }

    @Test
    void calculatesFourPartWeightedRiskScore() {
        // 默认权重：HHI 0.4 / PageRank 0.2 / 关联风险穿透 0.2 / LLM 0.2
        double score = scoreService.weightedScore(0.8, 0.4, 0.6, 0.2);

        assertThat(score).isEqualTo(0.56);
    }
}
