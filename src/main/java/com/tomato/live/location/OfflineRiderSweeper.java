package com.tomato.live.location;

import java.sql.Timestamp;
import java.time.Clock;
import java.time.Instant;
import java.util.List;
import java.util.UUID;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

/**
 * Periodically evicts riders whose last Redis heartbeat is older than the offline threshold (default 60s),
 * mirrors offline state to PostgreSQL (guarded against concurrent fresh pings), and notifies listeners.
 */
@Component
public class OfflineRiderSweeper {

    private static final Logger log = LoggerFactory.getLogger(OfflineRiderSweeper.class);
    private static final int BATCH_SIZE = 500;

    private final RedisGeoStore geoStore;
    private final JdbcTemplate jdbcTemplate;
    private final List<OfflineRiderListener> listeners;
    private final Clock clock;

    public OfflineRiderSweeper(
            RedisGeoStore geoStore,
            JdbcTemplate jdbcTemplate,
            List<OfflineRiderListener> listeners,
            Clock clock
    ) {
        this.geoStore = geoStore;
        this.jdbcTemplate = jdbcTemplate;
        this.listeners = listeners != null ? listeners : List.of();
        this.clock = clock;
    }

    @Scheduled(fixedDelayString = "${app.location.sweep-interval-ms:5000}")
    public void runScheduledSweep() {
        try {
            sweepOnce();
        } catch (Exception ex) {
            log.warn("Offline rider sweep failed", ex);
        }
    }

    public List<UUID> sweepOnce() {
        Instant cutoff = clock.instant().minusSeconds(geoStore.getOfflineThresholdSeconds());
        List<UUID> evicted = geoStore.evictOfflineRiders(cutoff, BATCH_SIZE);
        if (evicted.isEmpty()) {
            return List.of();
        }

        Timestamp cutoffTs = Timestamp.from(cutoff);
        // Guard against a fresh ping that flipped is_online = TRUE between Redis eviction and this DB write.
        jdbcTemplate.batchUpdate(
                """
                UPDATE riders
                SET is_online = FALSE
                WHERE id = ?
                  AND (last_seen_at IS NULL OR last_seen_at <= ?)
                """,
                evicted,
                evicted.size(),
                (ps, riderId) -> {
                    ps.setObject(1, riderId);
                    ps.setTimestamp(2, cutoffTs);
                }
        );

        log.info("Marked {} silent rider(s) offline (cutoff={})", evicted.size(), cutoff);

        for (OfflineRiderListener listener : listeners) {
            try {
                listener.onRidersOffline(evicted);
            } catch (Exception ex) {
                log.warn("OfflineRiderListener {} failed", listener.getClass().getSimpleName(), ex);
            }
        }
        return evicted;
    }
}
