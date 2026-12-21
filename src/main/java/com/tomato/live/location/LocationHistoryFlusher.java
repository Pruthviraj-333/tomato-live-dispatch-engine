package com.tomato.live.location;

import java.sql.Timestamp;
import java.time.Clock;
import java.util.List;
import java.util.UUID;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

/**
 * Cold-path batch writer that flushes dirty rider locations from Redis into PostgreSQL
 * every 30s, keeping the 5s ingestion path free of per-ping database writes.
 */
@Component
public class LocationHistoryFlusher {

    private static final Logger log = LoggerFactory.getLogger(LocationHistoryFlusher.class);
    private static final int BATCH_SIZE = 500;

    private final RedisGeoStore geoStore;
    private final JdbcTemplate jdbcTemplate;
    private final Clock clock;

    public LocationHistoryFlusher(RedisGeoStore geoStore, JdbcTemplate jdbcTemplate, Clock clock) {
        this.geoStore = geoStore;
        this.jdbcTemplate = jdbcTemplate;
        this.clock = clock;
    }

    @Scheduled(fixedDelayString = "${app.location.flush-interval-ms:30000}")
    public void runScheduledFlush() {
        try {
            flushOnce();
        } catch (Exception ex) {
            log.warn("Location history flush failed", ex);
        }
    }

    public int flushOnce() {
        List<RedisGeoStore.RiderLocation> batch = geoStore.drainDirtyLocations(BATCH_SIZE, clock.instant());
        if (batch.isEmpty()) {
            return 0;
        }

        try {
            // Update coordinates only (never touch is_online here to avoid racing OfflineRiderSweeper).
            jdbcTemplate.batchUpdate(
                    """
                    UPDATE riders
                    SET last_lat = ?,
                        last_lng = ?,
                        last_seen_at = ?
                    WHERE id = ?
                      AND (last_seen_at IS NULL OR last_seen_at <= ?)
                    """,
                    batch,
                    batch.size(),
                    (ps, loc) -> {
                        Timestamp ts = Timestamp.from(loc.recordedAt());
                        ps.setDouble(1, loc.lat());
                        ps.setDouble(2, loc.lng());
                        ps.setTimestamp(3, ts);
                        ps.setObject(4, loc.riderId());
                        ps.setTimestamp(5, ts);
                    }
            );

            jdbcTemplate.batchUpdate(
                    """
                    INSERT INTO rider_location_history (rider_id, lat, lng, recorded_at)
                    SELECT r.id, ?, ?, ?
                    FROM riders r
                    WHERE r.id = ?
                    """,
                    batch,
                    batch.size(),
                    (ps, loc) -> {
                        ps.setDouble(1, loc.lat());
                        ps.setDouble(2, loc.lng());
                        ps.setTimestamp(3, Timestamp.from(loc.recordedAt()));
                        ps.setObject(4, loc.riderId());
                    }
            );

            log.debug("Flushed {} rider location snapshot(s) to Postgres", batch.size());
            return batch.size();
        } catch (Exception ex) {
            List<UUID> riderIds = batch.stream().map(RedisGeoStore.RiderLocation::riderId).toList();
            geoStore.requeueDirtyRiderIds(riderIds);
            log.warn("Re-queued {} dirty rider IDs after DB flush error", riderIds.size(), ex);
            throw ex;
        }
    }
}
