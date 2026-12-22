package com.tomato.live.dispatch;

import com.tomato.live.common.RedisKeys;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.data.redis.connection.stream.ReadOffset;
import org.springframework.data.redis.connection.stream.StreamRecords;
import org.springframework.data.redis.core.RedisCallback;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.DefaultRedisScript;
import org.springframework.stereotype.Component;

/**
 * Redis coordination primitives for async dispatch:
 *   - Distributed per-order lease lock with atomic compare-and-delete release
 *   - Redis Streams enqueue & consumer-group initialization
 *   - Retry ZSET for orders temporarily awaiting an available rider
 */
@Component
public class DispatchQueueSupport {

    private static final Logger log = LoggerFactory.getLogger(DispatchQueueSupport.class);

    private static final DefaultRedisScript<Long> RELEASE_LEASE_SCRIPT = new DefaultRedisScript<>(
            """
            if redis.call('GET', KEYS[1]) == ARGV[1] then
              return redis.call('DEL', KEYS[1])
            end
            return 0
            """,
            Long.class
    );

    @SuppressWarnings("rawtypes")
    private static final DefaultRedisScript<List> POP_DUE_RETRIES_SCRIPT = new DefaultRedisScript<>(
            """
            local members = redis.call('ZRANGEBYSCORE', KEYS[1], '-inf', ARGV[1], 'LIMIT', 0, tonumber(ARGV[2]))
            if #members == 0 then
              return {}
            end
            for i = 1, #members do
              redis.call('ZREM', KEYS[1], members[i])
            end
            return members
            """,
            List.class
    );

    private final StringRedisTemplate redis;

    public DispatchQueueSupport(StringRedisTemplate redis) {
        this.redis = redis;
    }

    public Optional<String> acquireOrderLease(UUID orderId, Duration ttl) {
        String token = UUID.randomUUID().toString();
        Boolean acquired = redis.opsForValue().setIfAbsent(RedisKeys.dispatchLock(orderId), token, ttl);
        return Boolean.TRUE.equals(acquired) ? Optional.of(token) : Optional.empty();
    }

    public void releaseOrderLease(UUID orderId, String token) {
        if (token == null) {
            return;
        }
        try {
            redis.execute(RELEASE_LEASE_SCRIPT, List.of(RedisKeys.dispatchLock(orderId)), token);
        } catch (Exception ex) {
            log.debug("Failed to release dispatch lease for order {}", orderId, ex);
        }
    }

    public void ensureConsumerGroup() {
        byte[] streamKey = RedisKeys.DISPATCH_STREAM.getBytes(StandardCharsets.UTF_8);
        try {
            redis.execute((RedisCallback<String>) connection ->
                    connection.streamCommands().xGroupCreate(
                            streamKey,
                            RedisKeys.DISPATCH_GROUP,
                            ReadOffset.from("0-0"),
                            true
                    ));
        } catch (Exception ex) {
            if (isBusyGroup(ex)) {
                return;
            }
            throw ex;
        }
    }

    public void enqueueDispatchJob(UUID orderId, long outboxId, int attempt) {
        Map<String, String> payload = Map.of(
                "order_id", orderId.toString(),
                "outbox_id", Long.toString(outboxId),
                "attempt", Integer.toString(attempt)
        );
        redis.opsForStream().add(
                StreamRecords.newRecord()
                        .ofMap(payload)
                        .withStreamKey(RedisKeys.DISPATCH_STREAM)
        );
    }

    public void scheduleRetry(UUID orderId, Instant retryAt) {
        redis.opsForZSet().add(RedisKeys.DISPATCH_RETRY, orderId.toString(), retryAt.toEpochMilli());
    }

    public void cancelRetry(UUID orderId) {
        redis.opsForZSet().remove(RedisKeys.DISPATCH_RETRY, orderId.toString());
    }

    public List<UUID> popDueRetries(Instant now, int batchSize) {
        int bounded = Math.max(1, Math.min(batchSize, 500));
        @SuppressWarnings("unchecked")
        List<Object> raw = redis.execute(
                POP_DUE_RETRIES_SCRIPT,
                List.of(RedisKeys.DISPATCH_RETRY),
                Long.toString(now.toEpochMilli()),
                Integer.toString(bounded)
        );
        if (raw == null || raw.isEmpty()) {
            return List.of();
        }
        List<UUID> orderIds = new ArrayList<>(raw.size());
        for (Object item : raw) {
            try {
                orderIds.add(UUID.fromString(String.valueOf(item)));
            } catch (IllegalArgumentException ex) {
                log.debug("Ignoring malformed UUID in dispatch retry set: {}", item);
            }
        }
        return orderIds;
    }

    public void publishOrderStatusEvent(UUID orderId, String jsonPayload) {
        redis.convertAndSend(RedisKeys.trackOrderChannel(orderId), jsonPayload);
    }

    static boolean isBusyGroup(Throwable ex) {
        Throwable cursor = ex;
        while (cursor != null) {
            String message = cursor.getMessage();
            if (message != null && message.contains("BUSYGROUP")) {
                return true;
            }
            cursor = cursor.getCause();
        }
        return false;
    }
}
