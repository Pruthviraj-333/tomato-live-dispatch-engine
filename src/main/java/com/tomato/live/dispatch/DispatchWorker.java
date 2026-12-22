package com.tomato.live.dispatch;

import com.tomato.live.common.RedisKeys;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicBoolean;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.autoconfigure.condition.ConditionalOnExpression;
import org.springframework.context.SmartLifecycle;
import org.springframework.data.domain.Range;
import org.springframework.data.redis.connection.stream.Consumer;
import org.springframework.data.redis.connection.stream.MapRecord;
import org.springframework.data.redis.connection.stream.PendingMessage;
import org.springframework.data.redis.connection.stream.PendingMessages;
import org.springframework.data.redis.connection.stream.ReadOffset;
import org.springframework.data.redis.connection.stream.RecordId;
import org.springframework.data.redis.connection.stream.StreamOffset;
import org.springframework.data.redis.connection.stream.StreamReadOptions;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.stereotype.Component;

/**
 * Asynchronous Redis Streams consumer running on a Java 21 virtual thread.
 * Uses blocking XREADGROUP (1.5s) for low dispatch latency and low idle CPU/Redis usage,
 * and periodically reclaims stuck pending messages from crashed workers.
 */
@Component
@ConditionalOnExpression("${app.dispatch.run-worker-in-process:true} && ${app.scheduling.enabled:true}")
public class DispatchWorker implements SmartLifecycle {

    private static final Logger log = LoggerFactory.getLogger(DispatchWorker.class);
    private static final int READ_BATCH_SIZE = 10;
    private static final Duration BLOCK_DURATION = Duration.ofMillis(1500);
    private static final Duration PENDING_MIN_IDLE = Duration.ofSeconds(30);
    private static final long RECLAIM_INTERVAL_MS = 15_000L;
    private static final long ERROR_BACKOFF_MS = 1_000L;

    private final StringRedisTemplate redis;
    private final DispatchQueueSupport queueSupport;
    private final DispatchService dispatchService;
    private final String consumerName = "worker-" + UUID.randomUUID().toString().substring(0, 8);
    private final AtomicBoolean running = new AtomicBoolean(false);
    private volatile Thread workerThread;
    private volatile boolean groupInitialized = false;
    private long lastReclaimAtMs = 0L;

    public DispatchWorker(
            StringRedisTemplate redis,
            DispatchQueueSupport queueSupport,
            DispatchService dispatchService
    ) {
        this.redis = redis;
        this.queueSupport = queueSupport;
        this.dispatchService = dispatchService;
    }

    @Override
    public void start() {
        if (running.compareAndSet(false, true)) {
            workerThread = Thread.ofVirtual()
                    .name("dispatch-worker-" + consumerName)
                    .start(this::runLoop);
            log.info("Started async dispatch worker consumer={}", consumerName);
        }
    }

    @Override
    public void stop() {
        if (running.compareAndSet(true, false)) {
            Thread thread = workerThread;
            if (thread != null) {
                thread.interrupt();
                try {
                    thread.join(3000);
                } catch (InterruptedException ex) {
                    Thread.currentThread().interrupt();
                }
            }
            log.info("Stopped async dispatch worker consumer={}", consumerName);
        }
    }

    @Override
    public boolean isRunning() {
        return running.get();
    }

    private void runLoop() {
        while (running.get()) {
            try {
                if (!groupInitialized) {
                    queueSupport.ensureConsumerGroup();
                    groupInitialized = true;
                }

                long nowMs = System.currentTimeMillis();
                if (nowMs - lastReclaimAtMs >= RECLAIM_INTERVAL_MS) {
                    lastReclaimAtMs = nowMs;
                    reclaimStuckMessages();
                }

                List<MapRecord<String, Object, Object>> records = redis.opsForStream().read(
                        Consumer.from(RedisKeys.DISPATCH_GROUP, consumerName),
                        StreamReadOptions.empty().count(READ_BATCH_SIZE).block(BLOCK_DURATION),
                        StreamOffset.create(RedisKeys.DISPATCH_STREAM, ReadOffset.lastConsumed())
                );
                if (records != null && !records.isEmpty()) {
                    for (MapRecord<String, Object, Object> record : records) {
                        processRecord(record);
                    }
                }
            } catch (Exception ex) {
                if (!running.get() || Thread.currentThread().isInterrupted()) {
                    break;
                }
                if (ex.getMessage() != null && ex.getMessage().contains("NOGROUP")) {
                    groupInitialized = false;
                }
                log.warn("Dispatch worker loop error; backing off {}ms", ERROR_BACKOFF_MS, ex);
                sleepQuietly(ERROR_BACKOFF_MS);
            }
        }
    }

    private void reclaimStuckMessages() {
        try {
            PendingMessages pending = redis.opsForStream().pending(
                    RedisKeys.DISPATCH_STREAM,
                    RedisKeys.DISPATCH_GROUP,
                    Range.unbounded(),
                    20
            );
            if (pending == null || pending.isEmpty()) {
                return;
            }
            List<RecordId> staleIds = pending.stream()
                    .filter(pm -> pm.getElapsedTimeSinceLastDelivery().compareTo(PENDING_MIN_IDLE) >= 0)
                    .map(PendingMessage::getId)
                    .toList();
            if (staleIds.isEmpty()) {
                return;
            }
        List<MapRecord<String, Object, Object>> claimed = claimPending(staleIds);
            if (claimed != null) {
                for (MapRecord<String, Object, Object> record : claimed) {
                    processRecord(record);
                }
            }
        } catch (Exception ex) {
            log.debug("Pending message reclaim failed", ex);
        }
    }

    @SuppressWarnings("unchecked")
    private List<MapRecord<String, Object, Object>> claimPending(List<RecordId> staleIds) {
        return (List<MapRecord<String, Object, Object>>) (List<?>) redis.opsForStream().claim(
                RedisKeys.DISPATCH_STREAM,
                RedisKeys.DISPATCH_GROUP,
                consumerName,
                PENDING_MIN_IDLE,
                staleIds.toArray(RecordId[]::new)
        );
    }

    void processRecord(MapRecord<String, Object, Object> record) {
        Map<Object, Object> body = record.getValue();
        Object rawOrderId = body.get("order_id");
        if (rawOrderId == null) {
            acknowledge(record.getId());
            return;
        }
        UUID orderId;
        try {
            orderId = UUID.fromString(String.valueOf(rawOrderId));
        } catch (IllegalArgumentException ex) {
            log.warn("Dropping dispatch stream message {} with malformed order_id={}", record.getId(), rawOrderId);
            acknowledge(record.getId());
            return;
        }

        try {
            DispatchService.DispatchOutcome outcome = dispatchService.dispatchOrder(orderId);
            log.debug("Processed dispatch record={} order={} outcome={}", record.getId(), orderId, outcome);
            if (outcome != DispatchService.DispatchOutcome.LOCKED_BY_OTHER) {
                acknowledge(record.getId());
            } else {
                // Another worker currently holds the lease; re-queue shortly so this record does not stall.
                queueSupport.scheduleRetry(orderId, java.time.Instant.now().plusMillis(500));
                acknowledge(record.getId());
            }
        } catch (Exception ex) {
            // Leave unacknowledged so XAUTOCLAIM/reclaim retries it after PENDING_MIN_IDLE.
            log.warn("Dispatch failed for order {} record {}; will reclaim", orderId, record.getId(), ex);
        }
    }

    private void acknowledge(RecordId recordId) {
        try {
            redis.opsForStream().acknowledge(RedisKeys.DISPATCH_STREAM, RedisKeys.DISPATCH_GROUP, recordId);
        } catch (Exception ex) {
            log.warn("Failed to XACK dispatch record {}", recordId, ex);
        }
    }

    private static void sleepQuietly(long millis) {
        try {
            Thread.sleep(millis);
        } catch (InterruptedException ex) {
            Thread.currentThread().interrupt();
        }
    }
}
