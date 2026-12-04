package com.tinniestudio.api.modules.analytics.service;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.data.redis.RedisConnectionFailureException;
import org.springframework.data.redis.core.RedisTemplate;
import org.springframework.data.redis.core.ValueOperations;

import java.util.UUID;

import static org.mockito.Mockito.*;

@ExtendWith(MockitoExtension.class)
class WatchTimeBufferServiceTest {

    @Mock RedisTemplate<String, Object> redisTemplate;
    @Mock ValueOperations<String, Object> valueOperations;
    @Mock AnalyticsEventProcessor eventProcessor;

    @InjectMocks WatchTimeBufferService bufferService;

    @Test
    void increment_incrbysTheBufferKey_onHealthyRedis() {
        UUID contentId = UUID.randomUUID();
        when(redisTemplate.opsForValue()).thenReturn(valueOperations);

        bufferService.increment(contentId, 12L);

        verify(valueOperations).increment("watchbuffer:" + contentId, 12L);
        verifyNoInteractions(eventProcessor);
    }

    @Test
    void increment_fallsBackToDirectWrite_whenRedisUnavailable() {
        UUID contentId = UUID.randomUUID();
        when(redisTemplate.opsForValue()).thenThrow(new RedisConnectionFailureException("down"));

        bufferService.increment(contentId, 12L);

        verify(eventProcessor).processWatchTimeEvent(contentId, 12L);
    }

    @Test
    void increment_ignoresNonPositiveDelta() {
        bufferService.increment(UUID.randomUUID(), 0L);

        verifyNoInteractions(redisTemplate, eventProcessor);
    }
}