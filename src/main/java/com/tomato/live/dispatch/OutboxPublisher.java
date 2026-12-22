package com.tomato.live.dispatch;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.tomato.live.ops.SurgeCalculator;
import com.tomato.live.order.OrderService;
import java.sql.Timestamp;
import java.time.Duration;
import java.time.Instant;
import java.util.Comparator;
import java.util.List;
import java.util.UUID;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * Relays committed rows from {@code outbox_events} to Redis Streams using
 * {@code FOR UPDATE SKIP LOCKED} so multiple app instances safely claim disjoint batches.
 */
@Component
public class OutboxPublisher {

    private static final Logger log = LoggerFactory.getLogger(OutboxPublisher.class);
    private static final int BATCH_SIZE = 100;

    private final JdbcClient jdbc;
    private final TransactionTemplate txTemplate;
    private final DispatchQueueSupport queueSupport;
    private final ObjectMapper objectMapper;

    public OutboxPublisher(
            JdbcClient jdbc,
            TransactionTemplate txTemplate,
            DispatchQueueSupport queueSupport,
            ObjectMapper objectMapper
    ) {
        this.jdbc = jdbc;
        this.txTemplate = txTemplate;
        this.queueSupport = queueSupport;
        this.objectMapper = objectMapper;
    }

    @Scheduled(fixedDelayString = "${app.dispatch.outbox-interval-ms:500}")
    public void runScheduledPublish() {
        try {
            publishPendingBatch();
        } catch (Exception ex) {
            log.warn("Outbox publish cycle failed", ex);
        }
    }

    public int publishPendingBatch() {
        Integer published = txTemplate.execute(txStatus -> {
            List<OutboxRow> rows = jdbc.sql("""
                    SELECT id, topic, aggregate_id, payload::text AS payload, attempts, created_at
                    FROM outbox_events
                    WHERE published_at IS NULL
                    ORDER BY id ASC
                    LIMIT :limit
                    FOR UPDATE SKIP LOCKED
                    """)
                    .param("limit", BATCH_SIZE)
                    .query((rs, rowNum) -> {
                        Timestamp ts = rs.getTimestamp("created_at");
                        return new OutboxRow(
                                rs.getLong("id"),
                                rs.getString("topic"),
                                rs.getObject("aggregate_id", UUID.class),
                                rs.getString("payload"),
                                rs.getInt("attempts"),
                                ts != null ? ts.toInstant() : Instant.now()
                        );
                    })
                    .list();

            Instant now = Instant.now();
            // Dispatch surging zones first while aging older normal orders so nothing starves.
            List<OutboxRow> prioritized = rows.stream()
                    .sorted(Comparator.comparingDouble((OutboxRow row) -> {
                        double surge = extractSurgeMultiplier(row.payload());
                        long ageSeconds = Math.max(0L, Duration.between(row.createdAt(), now).getSeconds());
                        return SurgeCalculator.dispatchPriority(surge, ageSeconds);
                    }).reversed().thenComparingLong(OutboxRow::id))
                    .toList();

            int count = 0;
            for (OutboxRow row : prioritized) {
                try {
                    if (OrderService.TOPIC_DISPATCH_ORDER.equals(row.topic())) {
                        int attempt = extractAttempt(row.payload());
                        queueSupport.enqueueDispatchJob(row.aggregateId(), row.id(), attempt);
                    }
                    jdbc.sql("""
                            UPDATE outbox_events
                            SET published_at = NOW(), attempts = attempts + 1
                            WHERE id = :id
                            """)
                            .param("id", row.id())
                            .update();
                    count++;
                } catch (Exception ex) {
                    jdbc.sql("UPDATE outbox_events SET attempts = attempts + 1 WHERE id = :id")
                            .param("id", row.id())
                            .update();
                    log.warn("Failed to publish outbox event id={} topic={}", row.id(), row.topic(), ex);
                }
            }
            return count;
        });
        return published != null ? published : 0;
    }

    private int extractAttempt(String payloadJson) {
        if (payloadJson == null || payloadJson.isBlank()) {
            return 1;
        }
        try {
            JsonNode node = objectMapper.readTree(payloadJson);
            return node.has("attempt") ? Math.max(1, node.get("attempt").asInt(1)) : 1;
        } catch (Exception ex) {
            return 1;
        }
    }

    private double extractSurgeMultiplier(String payloadJson) {
        if (payloadJson == null || payloadJson.isBlank()) {
            return 1.0;
        }
        try {
            JsonNode node = objectMapper.readTree(payloadJson);
            return node.has("surge_multiplier") ? Math.max(1.0, node.get("surge_multiplier").asDouble(1.0)) : 1.0;
        } catch (Exception ex) {
            return 1.0;
        }
    }

    private record OutboxRow(long id, String topic, UUID aggregateId, String payload, int attempts, Instant createdAt) {}
}
