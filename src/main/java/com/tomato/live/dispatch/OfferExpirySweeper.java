package com.tomato.live.dispatch;

import com.tomato.live.location.OfflineRiderListener;
import java.sql.Timestamp;
import java.time.Clock;
import java.time.Instant;
import java.util.List;
import java.util.UUID;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * Expires timed-out dispatch offers (default 30s), immediately re-dispatches orders whose
 * offered rider goes offline (60s silence), and promotes due retry-ZSET orders back to the outbox.
 */
@Component
public class OfferExpirySweeper implements OfflineRiderListener {

    private static final Logger log = LoggerFactory.getLogger(OfferExpirySweeper.class);
    private static final int BATCH_SIZE = 200;

    private final JdbcClient jdbc;
    private final TransactionTemplate txTemplate;
    private final DispatchService dispatchService;
    private final DispatchQueueSupport queueSupport;
    private final Clock clock;

    public OfferExpirySweeper(
            JdbcClient jdbc,
            TransactionTemplate txTemplate,
            DispatchService dispatchService,
            DispatchQueueSupport queueSupport,
            Clock clock
    ) {
        this.jdbc = jdbc;
        this.txTemplate = txTemplate;
        this.dispatchService = dispatchService;
        this.queueSupport = queueSupport;
        this.clock = clock;
    }

    @Scheduled(fixedDelayString = "${app.dispatch.expiry-sweep-ms:2000}")
    public void runScheduledSweep() {
        try {
            expireOverdueOffers();
        } catch (Exception ex) {
            log.warn("Offer expiry sweep failed", ex);
        }
        try {
            promoteDueRetries();
        } catch (Exception ex) {
            log.warn("Dispatch retry promotion failed", ex);
        }
    }

    public int expireOverdueOffers() {
        Instant now = clock.instant();
        Integer expiredCount = txTemplate.execute(txStatus -> {
            List<ExpiredOfferRow> overdue = jdbc.sql("""
                    SELECT id, order_id, attempt_no
                    FROM dispatch_offers
                    WHERE status = 'OFFERED'
                      AND expires_at <= :now
                    ORDER BY expires_at ASC
                    LIMIT :limit
                    FOR UPDATE SKIP LOCKED
                    """)
                    .param("now", Timestamp.from(now))
                    .param("limit", BATCH_SIZE)
                    .query((rs, rowNum) -> new ExpiredOfferRow(
                            rs.getObject("id", UUID.class),
                            rs.getObject("order_id", UUID.class),
                            rs.getInt("attempt_no")
                    ))
                    .list();

            for (ExpiredOfferRow offer : overdue) {
                jdbc.sql("""
                        UPDATE dispatch_offers
                        SET status = 'EXPIRED', responded_at = :now
                        WHERE id = :id AND status = 'OFFERED'
                        """)
                        .param("now", Timestamp.from(now))
                        .param("id", offer.id())
                        .update();

                enqueueIfStillUnassigned(offer.orderId(), offer.attemptNo() + 1);
            }
            return overdue.size();
        });

        int count = expiredCount != null ? expiredCount : 0;
        if (count > 0) {
            log.info("Expired {} timed-out dispatch offer(s) and queued re-dispatch", count);
        }
        return count;
    }

    public int promoteDueRetries() {
        List<UUID> dueOrders = queueSupport.popDueRetries(clock.instant(), BATCH_SIZE);
        if (dueOrders.isEmpty()) {
            return 0;
        }
        Integer promoted = txTemplate.execute(txStatus -> {
            int count = 0;
            for (UUID orderId : dueOrders) {
                if (enqueueIfStillUnassigned(orderId, 1)) {
                    count++;
                }
            }
            return count;
        });
        return promoted != null ? promoted : 0;
    }

    @Override
    public void onRidersOffline(List<UUID> riderIds) {
        if (riderIds == null || riderIds.isEmpty()) {
            return;
        }
        Instant now = clock.instant();
        Integer expired = txTemplate.execute(txStatus -> {
            List<ExpiredOfferRow> openOffers = jdbc.sql("""
                    SELECT id, order_id, attempt_no
                    FROM dispatch_offers
                    WHERE rider_id IN (:riderIds)
                      AND status = 'OFFERED'
                    FOR UPDATE SKIP LOCKED
                    """)
                    .param("riderIds", riderIds)
                    .query((rs, rowNum) -> new ExpiredOfferRow(
                            rs.getObject("id", UUID.class),
                            rs.getObject("order_id", UUID.class),
                            rs.getInt("attempt_no")
                    ))
                    .list();

            for (ExpiredOfferRow offer : openOffers) {
                jdbc.sql("""
                        UPDATE dispatch_offers
                        SET status = 'EXPIRED', responded_at = :now
                        WHERE id = :id AND status = 'OFFERED'
                        """)
                        .param("now", Timestamp.from(now))
                        .param("id", offer.id())
                        .update();

                enqueueIfStillUnassigned(offer.orderId(), offer.attemptNo() + 1);
            }
            return openOffers.size();
        });
        if (expired != null && expired > 0) {
            log.info("Expired {} open offer(s) due to offline rider(s) and queued re-dispatch", expired);
        }
    }

    private boolean enqueueIfStillUnassigned(UUID orderId, int attempt) {
        boolean readyAndUnassigned = jdbc.sql("""
                SELECT 1
                FROM orders
                WHERE id = :orderId
                  AND status = 'READY'
                  AND assigned_rider_id IS NULL
                """)
                .param("orderId", orderId)
                .query(Integer.class)
                .optional()
                .isPresent();
        if (readyAndUnassigned) {
            dispatchService.enqueueRedispatch(orderId, attempt);
            return true;
        }
        return false;
    }

    private record ExpiredOfferRow(UUID id, UUID orderId, int attemptNo) {}
}
