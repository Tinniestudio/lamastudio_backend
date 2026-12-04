package com.tinniestudio.api.modules.jobs;

import com.tinniestudio.api.modules.analytics.service.AnalyticsEventProcessor;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.data.redis.connection.RedisConnection;
import org.springframework.data.redis.connection.RedisConnectionFactory;
import org.springframework.data.redis.core.Cursor;
import org.springframework.data.redis.core.RedisTemplate;
import org.springframework.data.redis.core.ScanOptions;
import org.springframework.data.redis.core.script.RedisScript;
import org.springframework.data.redis.serializer.RedisSerializer;

import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.UUID;

import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

@ExtendWith(MockitoExtension.class)
class WatchTimeFlushJobTest {

    @Mock RedisTemplate<String, Object> redisTemplate;
    @Mock RedisConnectionFactory connectionFactory;
    @Mock RedisConnection connection;
    @Mock Cursor<byte[]> cursor;
    @Mock AnalyticsEventProcessor eventProcessor;

    @Test
    void flush_appliesNonZeroDeltaAndSkipsZero() {
        UUID contentA = UUID.randomUUID();
        UUID contentB = UUID.randomUUID();
        String keyA = "watchbuffer:" + contentA;
        String keyB = "watchbuffer:" + contentB;

        when(redisTemplate.getConnectionFactory()).thenReturn(connectionFactory);
        when(connectionFactory.getConnection()).thenReturn(connection);
        when(connection.scan(any(ScanOptions.class))).thenReturn(cursor);
        when(cursor.hasNext()).thenReturn(true, true, false);
        when(cursor.next()).thenReturn(
                keyA.getBytes(StandardCharsets.UTF_8),
                keyB.getBytes(StandardCharsets.UTF_8));
        when(redisTemplate.execute(any(RedisScript.class), any(RedisSerializer.class), any(RedisSerializer.class),
                eq(List.of(keyA)))).thenReturn(15L);
        when(redisTemplate.execute(any(RedisScript.class), any(RedisSerializer.class), any(RedisSerializer.class),
                eq(List.of(keyB)))).thenReturn(0L);

        WatchTimeFlushJob job = new WatchTimeFlushJob(redisTemplate, eventProcessor);
        job.flush();

        verify(eventProcessor).processWatchTimeEvent(contentA, 15L);
        verify(eventProcessor, never()).processWatchTimeEvent(eq(contentB), anyLong());
    }

    @Test
    void flush_swallowsExceptionsSoNextCycleCanRetry() {
        when(redisTemplate.getConnectionFactory()).thenThrow(new RuntimeException("redis down"));

        WatchTimeFlushJob job = new WatchTimeFlushJob(redisTemplate, eventProcessor);

        job.flush(); // must not throw
        verifyNoInteractions(eventProcessor);
    }
}