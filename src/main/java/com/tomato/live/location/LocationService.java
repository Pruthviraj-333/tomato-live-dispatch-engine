package com.tomato.live.location;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.tomato.live.auth.AuthenticatedUser;
import com.tomato.live.auth.UserRole;
import com.tomato.live.common.AppException;
import com.tomato.live.common.GeoUtils;
import java.sql.Timestamp;
import java.time.Clock;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;

@Service
public class LocationService {

    private static final Logger log = LoggerFactory.getLogger(LocationService.class);

    private final RedisGeoStore geoStore;
    private final JdbcClient jdbc;
    private final ObjectMapper objectMapper;
    private final Clock clock;

    public LocationService(RedisGeoStore geoStore, JdbcClient jdbc, ObjectMapper objectMapper, Clock clock) {
        this.geoStore = geoStore;
        this.jdbc = jdbc;
        this.objectMapper = objectMapper;
        this.clock = clock;
    }

    public LocationDtos.LocationResponse ingestPing(
            UUID riderId,
            LocationDtos.LocationPingRequest request,
            AuthenticatedUser actor
    ) {
        authorizeRiderAccess(riderId, actor);
        if (actor.role() == UserRole.ADMIN) {
            ensureRiderExists(riderId);
        }

        // Always use server time for heartbeat scoring so skewed client clocks cannot defeat offline detection.
        Instant now = clock.instant();
        RedisGeoStore.PingResult result = geoStore.recordPing(
                riderId,
                request.lat(),
                request.lng(),
                request.heading(),
                request.speedKmph(),
                now
        );

        // Steady-state 5s pings write ONLY to Redis. Postgres is updated solely on offline -> online transition
        // (and periodically in bulk by LocationHistoryFlusher).
        if (result.newlyOnline()) {
            markRiderOnlineInDb(riderId, request.lat(), request.lng(), now);
        }

        publishActiveOrderUpdates(riderId, request, result, now);

        return new LocationDtos.LocationResponse(
                riderId,
                request.lat(),
                request.lng(),
                request.heading(),
                request.speedKmph(),
                result.geohash(),
                true,
                now
        );
    }

    public LocationDtos.LocationResponse getLocation(UUID riderId, AuthenticatedUser actor) {
        authorizeRiderAccess(riderId, actor);
        Instant now = clock.instant();

        Optional<RedisGeoStore.RiderLocation> live = geoStore.getRiderLocation(riderId, now);
        if (live.isPresent()) {
            RedisGeoStore.RiderLocation loc = live.get();
            return new LocationDtos.LocationResponse(
                    loc.riderId(),
                    loc.lat(),
                    loc.lng(),
                    loc.heading(),
                    loc.speedKmph(),
                    loc.geohash(),
                    loc.online(),
                    loc.recordedAt()
            );
        }

        return findFallbackLocationInDb(riderId, now)
                .orElseThrow(() -> AppException.notFound("LOCATION_NOT_FOUND", "No location recorded for rider"));
    }

    public LocationDtos.NearbyRidersResponse findNearbyRiders(double lat, double lng, double radiusKm, int limit) {
        Instant now = clock.instant();
        List<LocationDtos.NearbyRiderResponse> riders = geoStore.findNearbyRiders(lat, lng, radiusKm, limit, now)
                .stream()
                .map(r -> new LocationDtos.NearbyRiderResponse(r.riderId(), r.lat(), r.lng(), r.distanceKm()))
                .toList();
        return new LocationDtos.NearbyRidersResponse(lat, lng, radiusKm, riders);
    }

    private void authorizeRiderAccess(UUID riderId, AuthenticatedUser actor) {
        if (actor.role() == UserRole.ADMIN) {
            return;
        }
        if (actor.role() == UserRole.RIDER && riderId.equals(actor.actorId())) {
            return;
        }
        throw AppException.forbidden("RIDER_ACCESS_DENIED", "You do not have permission to access this rider's location");
    }

    private void ensureRiderExists(UUID riderId) {
        boolean exists = jdbc.sql("SELECT 1 FROM riders WHERE id = :id")
                .param("id", riderId)
                .query(Integer.class)
                .optional()
                .isPresent();
        if (!exists) {
            throw AppException.notFound("RIDER_NOT_FOUND", "Rider not found");
        }
    }

    private void markRiderOnlineInDb(UUID riderId, double lat, double lng, Instant now) {
        try {
            jdbc.sql("""
                    UPDATE riders
                    SET is_online = TRUE,
                        last_lat = :lat,
                        last_lng = :lng,
                        last_seen_at = :seenAt
                    WHERE id = :id
                    """)
                    .param("lat", lat)
                    .param("lng", lng)
                    .param("seenAt", Timestamp.from(now))
                    .param("id", riderId)
                    .update();
        } catch (Exception ex) {
            // Keep hot-path ping successful; the next periodic flush will persist coordinates.
            log.warn("Failed to mark rider {} online in Postgres", riderId, ex);
        }
    }

    private void publishActiveOrderUpdates(
            UUID riderId,
            LocationDtos.LocationPingRequest request,
            RedisGeoStore.PingResult result,
            Instant now
    ) {
        if (result.activeOrderIds().isEmpty()) {
            return;
        }
        for (UUID orderId : result.activeOrderIds()) {
            try {
                RiderLocationEvent event = RiderLocationEvent.of(
                        orderId,
                        riderId,
                        request.lat(),
                        request.lng(),
                        request.heading(),
                        request.speedKmph(),
                        now
                );
                geoStore.publishOrderLocationEvent(orderId, objectMapper.writeValueAsString(event));
            } catch (JsonProcessingException ex) {
                log.error("Failed to serialize location event for order {}", orderId, ex);
            } catch (Exception ex) {
                log.warn("Failed to publish location event for order {}", orderId, ex);
            }
        }
    }

    private Optional<LocationDtos.LocationResponse> findFallbackLocationInDb(UUID riderId, Instant now) {
        return jdbc.sql("""
                SELECT id, last_lat, last_lng, last_seen_at, is_online
                FROM riders
                WHERE id = :id
                """)
                .param("id", riderId)
                .query((rs, rowNum) -> {
                    Double lat = (Double) rs.getObject("last_lat");
                    Double lng = (Double) rs.getObject("last_lng");
                    Timestamp seenTs = rs.getTimestamp("last_seen_at");
                    boolean dbOnline = rs.getBoolean("is_online");
                    if (lat == null || lng == null || seenTs == null) {
                        return Optional.<LocationDtos.LocationResponse>empty();
                    }
                    Instant seenAt = seenTs.toInstant();
                    boolean online = dbOnline && !seenAt.isBefore(now.minusSeconds(geoStore.getOfflineThresholdSeconds()));
                    String geohash = GeoUtils.encodeGeohash(lat, lng, 6);
                    return Optional.of(new LocationDtos.LocationResponse(
                            riderId, lat, lng, null, null, geohash, online, seenAt
                    ));
                })
                .optional()
                .flatMap(opt -> opt);
    }
}
