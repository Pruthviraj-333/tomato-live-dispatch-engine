package com.tomato.live.location;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import com.tomato.live.config.AppProperties;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.data.geo.Distance;
import org.springframework.data.geo.GeoResult;
import org.springframework.data.geo.GeoResults;
import org.springframework.data.geo.Metrics;
import org.springframework.data.geo.Point;
import org.springframework.data.redis.connection.RedisGeoCommands;
import org.springframework.data.redis.core.GeoOperations;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.ZSetOperations;

class RedisGeoStoreTest {

    private StringRedisTemplate redis;
    private GeoOperations<String, String> geoOps;
    private ZSetOperations<String, String> zSetOps;
    private RedisGeoStore store;

    @SuppressWarnings("unchecked")
    @BeforeEach
    void setUp() {
        redis = mock(StringRedisTemplate.class);
        geoOps = mock(GeoOperations.class);
        zSetOps = mock(ZSetOperations.class);
        when(redis.opsForGeo()).thenReturn(geoOps);
        when(redis.opsForZSet()).thenReturn(zSetOps);

        AppProperties props = new AppProperties(
                new AppProperties.Jwt("0123456789abcdef0123456789abcdef", 3600, "tomato-live"),
                new AppProperties.Eval(false),
                new AppProperties.Payment("whsec_test", 300),
                new AppProperties.Ai("https://api.groq.com/openai/v1", "", "llama-3.3-70b-versatile", 10),
                new AppProperties.Dispatch(true, 30, List.of(3.0, 6.0, 10.0), 500, 2000, 2000),
                new AppProperties.Location(60, 5000, 30000),
                new AppProperties.Tracking(300000, 15000),
                new AppProperties.Surge(false, 30, 2.5),
                new AppProperties.RateLimit(false, 120, 60, 30, 120, 300),
                new AppProperties.Cors(List.of("*"))
        );
        store = new RedisGeoStore(redis, props);
    }

    @Test
    void parseNewlyAdded_handlesBooleanAndLongResults() {
        assertThat(RedisGeoStore.parseNewlyAdded(List.of(1L, Boolean.TRUE))).isTrue();
        assertThat(RedisGeoStore.parseNewlyAdded(List.of(1L, Boolean.FALSE))).isFalse();
        assertThat(RedisGeoStore.parseNewlyAdded(List.of(1L, 1L))).isTrue();
        assertThat(RedisGeoStore.parseNewlyAdded(List.of(1L, 0L))).isFalse();
        assertThat(RedisGeoStore.parseNewlyAdded(List.of(1L))).isFalse();
        assertThat(RedisGeoStore.parseNewlyAdded(null)).isFalse();
    }

    @Test
    void parseActiveOrders_parsesStringsAndBytesAndIgnoresMalformed() {
        UUID order1 = UUID.randomUUID();
        UUID order2 = UUID.randomUUID();
        Set<Object> raw = Set.of(
                order1.toString(),
                order2.toString().getBytes(StandardCharsets.UTF_8),
                "not-a-uuid"
        );

        Set<UUID> parsed = RedisGeoStore.parseActiveOrders(List.of(1L, Boolean.FALSE, raw));
        assertThat(parsed).containsExactlyInAnyOrder(order1, order2);
    }

    @Test
    void parseRiderLocation_marksStaleHeartbeatOffline() {
        UUID riderId = UUID.randomUUID();
        Instant now = Instant.parse("2026-12-21T15:00:00Z");
        Instant freshTs = now.minusSeconds(10);
        Instant staleTs = now.minusSeconds(61);

        Map<Object, Object> entries = Map.of(
                "lat", "12.9716",
                "lng", "77.5946",
                "ts", Long.toString(freshTs.toEpochMilli()),
                "heading", "90.0",
                "speed_kmph", "24.5",
                "geohash", "tdr1y6",
                "online", "1"
        );

        Optional<RedisGeoStore.RiderLocation> fresh = store.parseRiderLocation(
                riderId, entries, (double) freshTs.toEpochMilli(), now);
        assertThat(fresh).isPresent();
        assertThat(fresh.get().online()).isTrue();
        assertThat(fresh.get().heading()).isEqualTo(90.0);
        assertThat(fresh.get().speedKmph()).isEqualTo(24.5);

        Optional<RedisGeoStore.RiderLocation> stale = store.parseRiderLocation(
                riderId, entries, (double) staleTs.toEpochMilli(), now);
        assertThat(stale).isPresent();
        assertThat(stale.get().online()).isFalse();
    }

    @Test
    void findNearbyRiders_filtersOutStaleHeartbeatsAndRespectsLatLngOrder() {
        Instant now = Instant.parse("2026-12-21T15:00:00Z");
        UUID staleRider = UUID.randomUUID();
        UUID liveRider = UUID.randomUUID();

        // Point(lng, lat) matches Redis GEO convention.
        var r1 = new GeoResult<>(
                new RedisGeoCommands.GeoLocation<>(staleRider.toString(), new Point(77.5950, 12.9720)),
                new Distance(0.3, Metrics.KILOMETERS)
        );
        var r2 = new GeoResult<>(
                new RedisGeoCommands.GeoLocation<>(liveRider.toString(), new Point(77.5980, 12.9750)),
                new Distance(0.8, Metrics.KILOMETERS)
        );
        when(geoOps.search(eq("riders:geo"), any(), any(Distance.class), any()))
                .thenReturn(new GeoResults<>(List.of(r1, r2)));
        when(zSetOps.score(eq("riders:heartbeat"), eq(staleRider.toString()), eq(liveRider.toString())))
                .thenReturn(List.of(
                        (double) now.minusSeconds(90).toEpochMilli(),
                        (double) now.minusSeconds(5).toEpochMilli()
                ));

        List<RedisGeoStore.NearbyRider> nearby = store.findNearbyRiders(12.9716, 77.5946, 5.0, 10, now);

        assertThat(nearby).hasSize(1);
        assertThat(nearby.get(0).riderId()).isEqualTo(liveRider);
        assertThat(nearby.get(0).lat()).isEqualTo(12.9750);
        assertThat(nearby.get(0).lng()).isEqualTo(77.5980);
        assertThat(nearby.get(0).distanceKm()).isEqualTo(0.8);
    }
}
