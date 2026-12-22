package com.tomato.live.location;

import com.tomato.live.common.GeoUtils;
import com.tomato.live.common.RedisKeys;
import com.tomato.live.config.AppProperties;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.data.geo.Distance;
import org.springframework.data.geo.GeoResult;
import org.springframework.data.geo.GeoResults;
import org.springframework.data.geo.Metrics;
import org.springframework.data.geo.Point;
import org.springframework.data.redis.connection.RedisGeoCommands;
import org.springframework.data.redis.core.RedisCallback;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.DefaultRedisScript;
import org.springframework.data.redis.domain.geo.GeoReference;
import org.springframework.stereotype.Component;

/**
 * High-throughput Redis geospatial store for live rider locations.
 * Steady-state 5s pings execute in a single pipelined Redis round-trip (zero Postgres writes):
 *   GEOADD riders:geo lng lat riderId
 *   ZADD   riders:heartbeat epochMs riderId
 *   HMSET  rider:state:<id> lat lng ts geohash online [heading] [speed_kmph]
 *   EXPIRE rider:state:<id> <stateTtl>
 *   SADD   riders:dirty riderId
 *   SMEMBERS rider:active_orders:<id>
 */
@Component
public class RedisGeoStore {

    private static final Logger log = LoggerFactory.getLogger(RedisGeoStore.class);
    private static final int GEOHASH_PRECISION = 6;
    private static final int DEFAULT_OFFLINE_THRESHOLD_SECONDS = 60;
    private static final long MIN_STATE_TTL_SECONDS = 600L;

    /**
     * Atomically evicts a rider only if their heartbeat is still at or below cutoffMs.
     * Prevents a live ping arriving mid-sweep from being mistakenly evicted offline.
     */
    private static final DefaultRedisScript<Long> EVICT_IF_STALE_SCRIPT = new DefaultRedisScript<>(
            """
            local score = redis.call('ZSCORE', KEYS[1], ARGV[1])
            if not score or tonumber(score) > tonumber(ARGV[2]) then
              return 0
            end
            redis.call('ZREM', KEYS[1], ARGV[1])
            redis.call('ZREM', KEYS[2], ARGV[1])
            if redis.call('EXISTS', KEYS[3]) == 1 then
              redis.call('HSET', KEYS[3], 'online', '0')
              redis.call('EXPIRE', KEYS[3], tonumber(ARGV[3]))
            end
            return 1
            """,
            Long.class
    );

    private final StringRedisTemplate redis;
    private final int offlineThresholdSeconds;
    private final long stateTtlSeconds;

    public RedisGeoStore(StringRedisTemplate redis, AppProperties properties) {
        this.redis = redis;
        int configured = (properties.location() != null && properties.location().offlineThresholdSeconds() > 0)
                ? properties.location().offlineThresholdSeconds()
                : DEFAULT_OFFLINE_THRESHOLD_SECONDS;
        this.offlineThresholdSeconds = configured;
        this.stateTtlSeconds = Math.max(MIN_STATE_TTL_SECONDS, configured * 10L);
    }

    public PingResult recordPing(
            UUID riderId,
            double lat,
            double lng,
            Double heading,
            Double speedKmph,
            Instant recordedAt
    ) {
        String geohash = GeoUtils.encodeGeohash(lat, lng, GEOHASH_PRECISION);
        long epochMs = recordedAt.toEpochMilli();

        byte[] geoKey = utf8(RedisKeys.RIDERS_GEO);
        byte[] heartbeatKey = utf8(RedisKeys.RIDERS_HEARTBEAT);
        byte[] stateKey = utf8(RedisKeys.riderState(riderId));
        byte[] dirtyKey = utf8(RedisKeys.RIDERS_DIRTY);
        byte[] activeOrdersKey = utf8(RedisKeys.riderActiveOrders(riderId));
        byte[] riderBytes = utf8(riderId.toString());

        Map<byte[], byte[]> fields = new LinkedHashMap<>();
        fields.put(utf8("lat"), utf8(Double.toString(lat)));
        fields.put(utf8("lng"), utf8(Double.toString(lng)));
        fields.put(utf8("ts"), utf8(Long.toString(epochMs)));
        fields.put(utf8("geohash"), utf8(geohash));
        fields.put(utf8("online"), utf8("1"));
        if (heading != null) {
            fields.put(utf8("heading"), utf8(Double.toString(heading)));
        }
        if (speedKmph != null) {
            fields.put(utf8("speed_kmph"), utf8(Double.toString(speedKmph)));
        }

        List<Object> results = redis.executePipelined((RedisCallback<Object>) connection -> {
            // Redis GEO expects (longitude, latitude) = (x, y).
            connection.geoCommands().geoAdd(geoKey, new Point(lng, lat), riderBytes);
            connection.zSetCommands().zAdd(heartbeatKey, epochMs, riderBytes);
            connection.hashCommands().hMSet(stateKey, fields);
            connection.keyCommands().expire(stateKey, stateTtlSeconds);
            connection.setCommands().sAdd(dirtyKey, riderBytes);
            connection.setCommands().sMembers(activeOrdersKey);
            return null;
        });

        boolean newlyOnline = parseNewlyAdded(results);
        Set<UUID> activeOrders = parseActiveOrders(results);
        return new PingResult(newlyOnline, activeOrders, geohash, recordedAt);
    }

    public Optional<RiderLocation> getRiderLocation(UUID riderId, Instant now) {
        Map<Object, Object> entries = redis.opsForHash().entries(RedisKeys.riderState(riderId));
        if (entries == null || entries.isEmpty()) {
            return Optional.empty();
        }
        Double heartbeatScore = redis.opsForZSet().score(RedisKeys.RIDERS_HEARTBEAT, riderId.toString());
        return parseRiderLocation(riderId, entries, heartbeatScore, now);
    }

    public List<NearbyRider> findNearbyRiders(double lat, double lng, double radiusKm, int limit, Instant now) {
        int boundedLimit = Math.max(1, Math.min(limit, 100));
        // Over-fetch slightly so riders awaiting the next offline sweep do not hide live riders.
        int fetchLimit = Math.min(boundedLimit * 2, 200);
        double cutoffMs = now.minusSeconds(offlineThresholdSeconds).toEpochMilli();

        RedisGeoCommands.GeoSearchCommandArgs args = RedisGeoCommands.GeoSearchCommandArgs
                .newGeoSearchArgs()
                .includeDistance()
                .includeCoordinates()
                .sortAscending()
                .limit(fetchLimit);

        GeoResults<RedisGeoCommands.GeoLocation<String>> geoResults = redis.opsForGeo().search(
                RedisKeys.RIDERS_GEO,
                GeoReference.fromCoordinate(lng, lat),
                new Distance(radiusKm, Metrics.KILOMETERS),
                args
        );
        if (geoResults == null || geoResults.getContent().isEmpty()) {
            return List.of();
        }

        List<GeoResult<RedisGeoCommands.GeoLocation<String>>> content = geoResults.getContent();
        Object[] members = content.stream()
                .map(r -> r.getContent().getName())
                .toArray();
        List<Double> scores = redis.opsForZSet().score(RedisKeys.RIDERS_HEARTBEAT, members);

        List<NearbyRider> liveRiders = new ArrayList<>(Math.min(boundedLimit, content.size()));
        for (int i = 0; i < content.size() && liveRiders.size() < boundedLimit; i++) {
            Double score = (scores != null && i < scores.size()) ? scores.get(i) : null;
            if (score == null || score < cutoffMs) {
                continue;
            }
            GeoResult<RedisGeoCommands.GeoLocation<String>> result = content.get(i);
            UUID riderId = parseUuid(result.getContent().getName());
            Point point = result.getContent().getPoint();
            if (riderId == null || point == null) {
                continue;
            }
            double distKm = result.getDistance() != null ? result.getDistance().getValue() : 0.0;
            liveRiders.add(new NearbyRider(riderId, point.getY(), point.getX(), distKm));
        }
        return liveRiders;
    }

    public List<UUID> evictOfflineRiders(Instant cutoff, int batchSize) {
        int boundedBatch = Math.max(1, Math.min(batchSize, 1000));
        double cutoffMs = cutoff.toEpochMilli();
        Set<String> staleCandidates = redis.opsForZSet().rangeByScore(
                RedisKeys.RIDERS_HEARTBEAT,
                Double.NEGATIVE_INFINITY,
                cutoffMs,
                0,
                boundedBatch
        );
        if (staleCandidates == null || staleCandidates.isEmpty()) {
            return List.of();
        }

        String cutoffArg = Long.toString(cutoff.toEpochMilli());
        String ttlArg = Long.toString(stateTtlSeconds);
        List<UUID> evicted = new ArrayList<>();
        for (String member : staleCandidates) {
            UUID riderId = parseUuid(member);
            if (riderId == null) {
                continue;
            }
            Long removed = redis.execute(
                    EVICT_IF_STALE_SCRIPT,
                    List.of(RedisKeys.RIDERS_HEARTBEAT, RedisKeys.RIDERS_GEO, RedisKeys.riderState(riderId)),
                    member,
                    cutoffArg,
                    ttlArg
            );
            if (Long.valueOf(1L).equals(removed)) {
                evicted.add(riderId);
            }
        }
        return evicted;
    }

    public List<RiderLocation> drainDirtyLocations(int batchSize, Instant now) {
        int boundedBatch = Math.max(1, Math.min(batchSize, 1000));
        List<String> popped = redis.opsForSet().pop(RedisKeys.RIDERS_DIRTY, boundedBatch);
        if (popped == null || popped.isEmpty()) {
            return List.of();
        }

        List<RiderLocation> locations = new ArrayList<>(popped.size());
        for (String member : popped) {
            UUID riderId = parseUuid(member);
            if (riderId == null) {
                continue;
            }
            Map<Object, Object> entries = redis.opsForHash().entries(RedisKeys.riderState(riderId));
            if (entries == null || entries.isEmpty()) {
                continue;
            }
            parseRiderLocation(riderId, entries, null, now).ifPresent(locations::add);
        }
        return locations;
    }

    public void requeueDirtyRiderIds(List<UUID> riderIds) {
        if (riderIds == null || riderIds.isEmpty()) {
            return;
        }
        String[] members = riderIds.stream().map(UUID::toString).toArray(String[]::new);
        redis.opsForSet().add(RedisKeys.RIDERS_DIRTY, members);
    }

    public void publishOrderLocationEvent(UUID orderId, String jsonPayload) {
        redis.convertAndSend(RedisKeys.trackOrderChannel(orderId), jsonPayload);
    }

    public void publishOrderEvent(UUID orderId, String jsonPayload) {
        redis.convertAndSend(RedisKeys.trackOrderChannel(orderId), jsonPayload);
    }

    public void addActiveOrder(UUID riderId, UUID orderId) {
        redis.opsForSet().add(RedisKeys.riderActiveOrders(riderId), orderId.toString());
    }

    public void removeActiveOrder(UUID riderId, UUID orderId) {
        redis.opsForSet().remove(RedisKeys.riderActiveOrders(riderId), orderId.toString());
    }

    public int getOfflineThresholdSeconds() {
        return offlineThresholdSeconds;
    }

    Optional<RiderLocation> parseRiderLocation(
            UUID riderId,
            Map<Object, Object> entries,
            Double heartbeatScore,
            Instant now
    ) {
        Double lat = parseDouble(entries.get("lat"));
        Double lng = parseDouble(entries.get("lng"));
        Long ts = parseLong(entries.get("ts"));
        if (lat == null || lng == null || ts == null) {
            return Optional.empty();
        }
        Double heading = parseDouble(entries.get("heading"));
        Double speedKmph = parseDouble(entries.get("speed_kmph"));
        String geohash = entries.get("geohash") != null ? entries.get("geohash").toString() : "";
        boolean onlineFlag = "1".equals(String.valueOf(entries.get("online")));
        long cutoffMs = now.minusSeconds(offlineThresholdSeconds).toEpochMilli();
        boolean online = onlineFlag && (heartbeatScore == null ? ts >= cutoffMs : heartbeatScore >= cutoffMs);
        return Optional.of(new RiderLocation(
                riderId, lat, lng, heading, speedKmph, geohash, online, Instant.ofEpochMilli(ts)
        ));
    }

    static boolean parseNewlyAdded(List<Object> pipelineResults) {
        if (pipelineResults == null || pipelineResults.size() < 2) {
            return false;
        }
        Object zAddResult = pipelineResults.get(1);
        return Boolean.TRUE.equals(zAddResult) || Long.valueOf(1L).equals(zAddResult);
    }

    static Set<UUID> parseActiveOrders(List<Object> pipelineResults) {
        if (pipelineResults == null || pipelineResults.isEmpty()) {
            return Set.of();
        }
        Object last = pipelineResults.get(pipelineResults.size() - 1);
        if (!(last instanceof Collection<?> items) || items.isEmpty()) {
            return Set.of();
        }
        Set<UUID> orderIds = new HashSet<>(items.size());
        for (Object item : items) {
            String text = (item instanceof byte[] raw)
                    ? new String(raw, StandardCharsets.UTF_8)
                    : String.valueOf(item);
            UUID id = parseUuid(text);
            if (id != null) {
                orderIds.add(id);
            }
        }
        return orderIds;
    }

    private static byte[] utf8(String value) {
        return value.getBytes(StandardCharsets.UTF_8);
    }

    private static UUID parseUuid(String value) {
        if (value == null || value.isBlank()) {
            return null;
        }
        try {
            return UUID.fromString(value.trim());
        } catch (IllegalArgumentException ex) {
            log.debug("Ignoring malformed UUID in Redis store: {}", value);
            return null;
        }
    }

    private static Double parseDouble(Object value) {
        if (value == null) {
            return null;
        }
        String text = value.toString().trim();
        if (text.isEmpty()) {
            return null;
        }
        try {
            return Double.parseDouble(text);
        } catch (NumberFormatException ex) {
            return null;
        }
    }

    private static Long parseLong(Object value) {
        if (value == null) {
            return null;
        }
        String text = value.toString().trim();
        if (text.isEmpty()) {
            return null;
        }
        try {
            return Long.parseLong(text);
        } catch (NumberFormatException ex) {
            return null;
        }
    }

    public record PingResult(
            boolean newlyOnline,
            Set<UUID> activeOrderIds,
            String geohash,
            Instant recordedAt
    ) {}

    public record RiderLocation(
            UUID riderId,
            double lat,
            double lng,
            Double heading,
            Double speedKmph,
            String geohash,
            boolean online,
            Instant recordedAt
    ) {}

    public record NearbyRider(
            UUID riderId,
            double lat,
            double lng,
            double distanceKm
    ) {}
}
