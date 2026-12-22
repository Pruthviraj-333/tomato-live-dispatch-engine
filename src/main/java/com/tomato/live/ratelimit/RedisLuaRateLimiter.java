package com.tomato.live.ratelimit;

import java.time.Clock;
import java.util.List;
import java.util.UUID;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.DefaultRedisScript;
import org.springframework.stereotype.Component;

/**
 * Atomic Redis Lua sliding-window log rate limiter.
 * Returns {allowed (1|0), remaining, resetEpochSeconds}.
 * Fails open if Redis is momentarily unavailable so outages do not amplify into 429 storms.
 */
@Component
@ConditionalOnProperty(name = "app.rate-limit.enabled", havingValue = "true", matchIfMissing = true)
public class RedisLuaRateLimiter {

    private static final Logger log = LoggerFactory.getLogger(RedisLuaRateLimiter.class);

    @SuppressWarnings("rawtypes")
    private static final DefaultRedisScript<List> SLIDING_WINDOW_SCRIPT = new DefaultRedisScript<>(
            """
            local key = KEYS[1]
            local now_ms = tonumber(ARGV[1])
            local window_ms = tonumber(ARGV[2])
            local limit = tonumber(ARGV[3])
            local member = ARGV[4]

            redis.call('ZREMRANGEBYSCORE', key, '-inf', now_ms - window_ms)
            local count = redis.call('ZCARD', key)
            local reset_ms = now_ms + window_ms

            if count >= limit then
              local oldest = redis.call('ZRANGE', key, 0, 0, 'WITHSCORES')
              if oldest and #oldest >= 2 then
                reset_ms = tonumber(oldest[2]) + window_ms
              end
              redis.call('PEXPIRE', key, window_ms)
              return {0, 0, reset_ms}
            end

            redis.call('ZADD', key, now_ms, member)
            redis.call('PEXPIRE', key, window_ms)
            return {1, limit - count - 1, reset_ms}
            """,
            List.class
    );

    private final StringRedisTemplate redis;
    private final Clock clock;

    public RedisLuaRateLimiter(StringRedisTemplate redis, Clock clock) {
        this.redis = redis;
        this.clock = clock;
    }

    public RateLimitDecision check(String key, int limit, long windowMs) {
        long nowMs = clock.instant().toEpochMilli();
        String uniqueMember = nowMs + "-" + UUID.randomUUID().toString().substring(0, 8);
        try {
            @SuppressWarnings("unchecked")
            List<Object> result = redis.execute(
                    SLIDING_WINDOW_SCRIPT,
                    List.of(key),
                    Long.toString(nowMs),
                    Long.toString(windowMs),
                    Integer.toString(limit),
                    uniqueMember
            );
            if (result == null || result.size() < 3) {
                return RateLimitDecision.allow(limit, (nowMs + windowMs) / 1000L);
            }
            boolean allowed = toLong(result.get(0), 1L) == 1L;
            long remaining = Math.max(0L, toLong(result.get(1), limit));
            long resetMs = toLong(result.get(2), nowMs + windowMs);
            long retryAfterSeconds = Math.max(1L, (long) Math.ceil(Math.max(0L, resetMs - nowMs) / 1000.0));
            return new RateLimitDecision(allowed, limit, remaining, resetMs / 1000L, retryAfterSeconds);
        } catch (Exception ex) {
            log.warn("Rate limiter failing open for key={} due to Redis error: {}", key, ex.getMessage());
            return RateLimitDecision.allow(limit, (nowMs + windowMs) / 1000L);
        }
    }

    private static long toLong(Object value, long fallback) {
        if (value instanceof Number n) {
            return n.longValue();
        }
        try {
            return Long.parseLong(String.valueOf(value));
        } catch (Exception ex) {
            return fallback;
        }
    }

    public record RateLimitDecision(
            boolean allowed,
            int limit,
            long remaining,
            long resetEpochSeconds,
            long retryAfterSeconds
    ) {
        static RateLimitDecision allow(int limit, long resetEpochSeconds) {
            return new RateLimitDecision(true, limit, limit, resetEpochSeconds, 0L);
        }
    }
}
