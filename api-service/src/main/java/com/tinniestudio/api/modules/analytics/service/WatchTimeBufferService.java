package com.tinniestudio.api.modules.analytics.service;

import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.data.redis.core.RedisTemplate;
import org.springframework.stereotype.Service;

import java.util.UUID;

/**
 * Hot-path write target for watch-duration heartbeats (one call per
 * PROGRESS_TRACKED event with
 * a positive delta). Buffers deltas in Redis via INCRBY instead of writing
 * Postgres directly
 * WatchTimeFlushJob periodically drains these counters into the real tables.
 *
 * <p>
 * INCRBY (ValueOperations#increment(K, long)) operates on the raw Redis wire
 * value via
 * RedisConnection#stringCommands directly it never goes through the template's
 * configured
 * value serializer so it's safe to share the app-wide RedisTemplate&lt;String,
 * Object&gt; bean
 * here even though its value serializer is GenericJackson2JsonRedisSerializer.
 * See
 * WatchTimeFlushJob for why *reading* this key back needs a different approach.
 *
 * <p>
 * Unlike RedisRateLimiterService's fail-open/fail-closed split, there is no
 * safe "fail closed"
 * option for losing watch-time data, so any Redis failure here not just a
 * connectivity error
 * falls back to writing the event straight to Postgres via
 * AnalyticsEventProcessor (the original,
 * non-buffered path): slower during an outage, never silently dropped.
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class WatchTimeBufferService {

    public static final String BUFFER_KEY_PREFIX = "watchbuffer:";

    private final RedisTemplate<String, Object> redisTemplate;
    private final AnalyticsEventProcessor eventProcessor;

    public void increment(UUID contentId, long deltaSeconds) {
        if (deltaSeconds <= 0)
            return;
        try {
            redisTemplate.opsForValue().increment(BUFFER_KEY_PREFIX + contentId, deltaSeconds);
        } catch (Exception e) {
            log.warn("Redis unavailable buffering watch time for content {}  writing directly: {}",
                    contentId, e.getMessage());
            eventProcessor.processWatchTimeEvent(contentId, deltaSeconds);
        }
    }
}