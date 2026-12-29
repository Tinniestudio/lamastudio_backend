package com.tinniestudio.api.modules.jobs;

import com.tinniestudio.api.modules.analytics.service.AnalyticsEventProcessor;
import com.tinniestudio.api.modules.analytics.service.WatchTimeBufferService;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.data.redis.connection.RedisConnection;
import org.springframework.data.redis.core.Cursor;
import org.springframework.data.redis.core.RedisTemplate;
import org.springframework.data.redis.core.ScanOptions;
import org.springframework.data.redis.core.script.DefaultRedisScript;
import org.springframework.data.redis.core.script.RedisScript;
import org.springframework.data.redis.serializer.GenericToStringSerializer;
import org.springframework.data.redis.serializer.RedisSerializer;
import org.springframework.data.redis.serializer.StringRedisSerializer;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import java.nio.charset.StandardCharsets;
import java.util.Collections;
import java.util.UUID;

/**
 * Drains the Redis watch-time buffer (see WatchTimeBufferService) into Postgres
 * every 60s.
 *
 * <p>
 * No JobLogger/job_execution_log entry here, unlike WeeklyAnalyticsRollupJob
 * that table is
 * for infrequent, audited jobs; logging every 60s run would add ~1440 rows/day
 * for a routine
 * drain loop. Plain SLF4J logging is enough.
 *
 * <p>
 * No @SchedulerLock either: the GET+DEL Lua script below is atomic per-key even
 * with multiple
 * app instances flushing concurrently, so two instances just safely split the
 * work rather than
 * double-counting (both running SCAN every cycle is mildly redundant, not
 * incorrect).
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class WatchTimeFlushJob {

    private final RedisTemplate<String, Object> redisTemplate;
    private final AnalyticsEventProcessor eventProcessor;

    // Atomically read-and-clear a counter in one round trip: no window where a
    // concurrent
    // INCRBY (a heartbeat landing mid-flush) could be read then immediately wiped
    // by a plain DEL.
    private static final RedisScript<Long> GET_AND_DELETE_SCRIPT = new DefaultRedisScript<>(
            "local v = redis.call('GET', KEYS[1]) " +
                    "if v then redis.call('DEL', KEYS[1]) end " +
                    "return v",
            Long.class);

    // Same gotcha RedisRateLimiterService already documents: the shared template's
    // default
    // value serializer is JSON, but INCRBY writes (and this script reads) a plain
    // Redis integer
    // string script args/result need plain wire-type serializers, never the
    // template's JSON
    // default, or deserialization fails.
    private static final RedisSerializer<String> SCRIPT_ARGS_SERIALIZER = new StringRedisSerializer();
    private static final RedisSerializer<Long> SCRIPT_RESULT_SERIALIZER = new GenericToStringSerializer<>(Long.class);

    @Scheduled(fixedRate = 60_000)
    public void flush() {
        int flushed = 0;
        try (RedisConnection connection = redisTemplate.getConnectionFactory().getConnection()) {
            Cursor<byte[]> cursor = connection.scan(ScanOptions.scanOptions()
                    .match(WatchTimeBufferService.BUFFER_KEY_PREFIX + "*")
                    .count(200)
                    .build());
            while (cursor.hasNext()) {
                String key = new String(cursor.next(), StandardCharsets.UTF_8);
                Long delta = redisTemplate.execute(GET_AND_DELETE_SCRIPT,
                        SCRIPT_ARGS_SERIALIZER, SCRIPT_RESULT_SERIALIZER,
                        Collections.singletonList(key));
                if (delta == null || delta <= 0)
                    continue;

                UUID contentId = UUID.fromString(key.substring(WatchTimeBufferService.BUFFER_KEY_PREFIX.length()));
                eventProcessor.processWatchTimeEvent(contentId, delta);
                flushed++;
            }
        } catch (Exception e) {
            log.error("WatchTimeFlushJob failed mid-flush  remaining keys retried next cycle: {}", e.getMessage(), e);
        }
        if (flushed > 0) {
            log.debug("WatchTimeFlushJob flushed {} content watch-time buffer(s)", flushed);
        }
    }
}