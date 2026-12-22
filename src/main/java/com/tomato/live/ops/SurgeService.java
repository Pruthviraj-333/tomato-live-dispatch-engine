package com.tomato.live.ops;

import com.fasterxml.jackson.annotation.JsonProperty;
import com.tomato.live.common.GeoUtils;
import com.tomato.live.common.RedisKeys;
import com.tomato.live.config.AppProperties;
import java.math.BigDecimal;
import java.math.RoundingMode;
import java.sql.Timestamp;
import java.time.Clock;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;

/**
 * Computes real-time per-geohash surge multipliers from PostgreSQL active demand
 * and Redis live online rider supply (falling back gracefully to Postgres online counts).
 */
@Service
public class SurgeService {

    private static final Logger log = LoggerFactory.getLogger(SurgeService.class);
    private static final int GEOHASH_PRECISION = 6;
    private static final int DEFAULT_WINDOW_MINUTES = 30;
    private static final double DEFAULT_MAX_MULTIPLIER = 2.5;
    private static final int DEFAULT_OFFLINE_SECONDS = 60;

    private final JdbcClient jdbc;
    private final StringRedisTemplate redis;
    private final Clock clock;
    private final boolean enabled;
    private final int windowMinutes;
    private final double maxMultiplier;
    private final int offlineThresholdSeconds;

    public SurgeService(JdbcClient jdbc, StringRedisTemplate redis, AppProperties properties, Clock clock) {
        this.jdbc = jdbc;
        this.redis = redis;
        this.clock = clock;

        AppProperties.Surge surge = properties.surge();
        this.enabled = surge != null && surge.enabled();
        this.windowMinutes = (surge != null && surge.windowMinutes() > 0) ? surge.windowMinutes() : DEFAULT_WINDOW_MINUTES;
        this.maxMultiplier = (surge != null && surge.maxMultiplier() >= 1.0) ? surge.maxMultiplier() : DEFAULT_MAX_MULTIPLIER;
        this.offlineThresholdSeconds = (properties.location() != null && properties.location().offlineThresholdSeconds() > 0)
                ? properties.location().offlineThresholdSeconds()
                : DEFAULT_OFFLINE_SECONDS;
    }

    public boolean isEnabled() {
        return enabled;
    }

    public BigDecimal getMultiplierForZone(String geohash) {
        if (!enabled || geohash == null || geohash.isBlank()) {
            return BigDecimal.ONE.setScale(2, RoundingMode.HALF_UP);
        }
        return getZoneSnapshot(geohash).surgeMultiplier();
    }

    public ZoneSurge getZoneSnapshot(String geohash) {
        Instant now = clock.instant();
        Instant cutoff = now.minusSeconds(windowMinutes * 60L);
        Integer demand = jdbc.sql("""
                SELECT COUNT(*)
                FROM orders
                WHERE pickup_geohash = :geohash
                  AND status IN ('PLACED', 'ACCEPTED', 'READY')
                  AND placed_at >= :cutoff
                """)
                .param("geohash", geohash)
                .param("cutoff", Timestamp.from(cutoff))
                .query(Integer.class)
                .single();
        int activeDemand = demand != null ? demand : 0;
        int supply = loadSupplyByZone(now).getOrDefault(geohash, 0);

        BigDecimal multiplier = enabled
                ? SurgeCalculator.computeMultiplier(activeDemand, supply, maxMultiplier)
                : BigDecimal.ONE.setScale(2, RoundingMode.HALF_UP);
        double ratio = SurgeCalculator.demandSupplyRatio(activeDemand, supply);
        return new ZoneSurge(geohash, activeDemand, supply, ratio, multiplier);
    }

    public ZoneSurge getSnapshotForLocation(double lat, double lng) {
        String geohash = GeoUtils.encodeGeohash(lat, lng, GEOHASH_PRECISION);
        return getZoneSnapshot(geohash);
    }

    public OpsSurgeResponse getAllZones() {
        Instant now = clock.instant();
        Instant cutoff = now.minusSeconds(windowMinutes * 60L);

        Map<String, Integer> demandByZone = new HashMap<>();
        jdbc.sql("""
                SELECT pickup_geohash, COUNT(*) AS cnt
                FROM orders
                WHERE status IN ('PLACED', 'ACCEPTED', 'READY')
                  AND placed_at >= :cutoff
                GROUP BY pickup_geohash
                """)
                .param("cutoff", Timestamp.from(cutoff))
                .query((rs, rowNum) -> {
                    demandByZone.put(rs.getString("pickup_geohash"), rs.getInt("cnt"));
                    return 1;
                })
                .list();

        Map<String, Integer> supplyByZone = loadSupplyByZone(now);
        Map<String, ZoneSurge> merged = new HashMap<>();
        for (Map.Entry<String, Integer> entry : demandByZone.entrySet()) {
            String zone = entry.getKey();
            int demand = entry.getValue();
            int supply = supplyByZone.getOrDefault(zone, 0);
            merged.put(zone, new ZoneSurge(
                    zone,
                    demand,
                    supply,
                    SurgeCalculator.demandSupplyRatio(demand, supply),
                    enabled ? SurgeCalculator.computeMultiplier(demand, supply, maxMultiplier) : BigDecimal.ONE.setScale(2, RoundingMode.HALF_UP)
            ));
        }
        for (Map.Entry<String, Integer> entry : supplyByZone.entrySet()) {
            merged.computeIfAbsent(entry.getKey(), zone -> new ZoneSurge(
                    zone, 0, entry.getValue(), 0.0, BigDecimal.ONE.setScale(2, RoundingMode.HALF_UP)
            ));
        }

        List<ZoneSurge> zones = new ArrayList<>(merged.values());
        zones.sort(Comparator.comparing(ZoneSurge::surgeMultiplier).reversed()
                .thenComparing(Comparator.comparingInt(ZoneSurge::activeDemand).reversed())
                .thenComparing(ZoneSurge::geohash));

        return new OpsSurgeResponse(enabled, windowMinutes, maxMultiplier, now, zones);
    }

    private Map<String, Integer> loadSupplyByZone(Instant now) {
        try {
            double cutoffMs = now.minusSeconds(offlineThresholdSeconds).toEpochMilli();
            Set<String> liveIds = redis.opsForZSet().rangeByScore(
                    RedisKeys.RIDERS_HEARTBEAT, cutoffMs, Double.POSITIVE_INFINITY
            );
            if (liveIds == null || liveIds.isEmpty()) {
                return Map.of();
            }
            Map<String, Integer> counts = new HashMap<>();
            for (String riderId : liveIds) {
                Object geohash = redis.opsForHash().get("rider:state:" + riderId, "geohash");
                if (geohash != null && !geohash.toString().isBlank()) {
                    counts.merge(geohash.toString(), 1, Integer::sum);
                }
            }
            return counts;
        } catch (Exception ex) {
            log.debug("Redis unavailable during surge supply lookup; falling back to Postgres", ex);
            return loadSupplyFromDbFallback();
        }
    }

    private Map<String, Integer> loadSupplyFromDbFallback() {
        Map<String, Integer> counts = new HashMap<>();
        jdbc.sql("""
                SELECT last_lat, last_lng
                FROM riders
                WHERE is_online = TRUE AND last_lat IS NOT NULL AND last_lng IS NOT NULL
                """)
                .query((rs, rowNum) -> {
                    String geohash = GeoUtils.encodeGeohash(rs.getDouble("last_lat"), rs.getDouble("last_lng"), GEOHASH_PRECISION);
                    counts.merge(geohash, 1, Integer::sum);
                    return 1;
                })
                .list();
        return counts;
    }

    public record ZoneSurge(
            String geohash,
            @JsonProperty("active_demand") int activeDemand,
            @JsonProperty("available_supply") int availableSupply,
            @JsonProperty("demand_supply_ratio") double demandSupplyRatio,
            @JsonProperty("surge_multiplier") BigDecimal surgeMultiplier
    ) {}

    public record OpsSurgeResponse(
            boolean enabled,
            @JsonProperty("window_minutes") int windowMinutes,
            @JsonProperty("max_multiplier") double maxMultiplier,
            @JsonProperty("computed_at") Instant computedAt,
            List<ZoneSurge> zones
    ) {}
}
