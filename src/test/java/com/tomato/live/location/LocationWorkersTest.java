package com.tomato.live.location;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.ParameterizedPreparedStatementSetter;

class LocationWorkersTest {

    private static final Instant FIXED_NOW = Instant.parse("2026-12-21T16:00:00Z");

    @SuppressWarnings("unchecked")
    @Test
    void offlineSweeper_evictsUsing60sCutoffUpdatesDbAndNotifiesListeners() {
        RedisGeoStore geoStore = mock(RedisGeoStore.class);
        JdbcTemplate jdbcTemplate = mock(JdbcTemplate.class);
        OfflineRiderListener failingListener = ids -> {
            throw new RuntimeException("boom");
        };
        OfflineRiderListener recordingListener = mock(OfflineRiderListener.class);

        UUID r1 = UUID.randomUUID();
        when(geoStore.getOfflineThresholdSeconds()).thenReturn(60);
        when(geoStore.evictOfflineRiders(eq(FIXED_NOW.minusSeconds(60)), anyInt())).thenReturn(List.of(r1));

        OfflineRiderSweeper sweeper = new OfflineRiderSweeper(
                geoStore,
                jdbcTemplate,
                List.of(failingListener, recordingListener),
                Clock.fixed(FIXED_NOW, ZoneOffset.UTC)
        );

        List<UUID> evicted = sweeper.sweepOnce();

        assertThat(evicted).containsExactly(r1);
        verify(jdbcTemplate).batchUpdate(
                anyString(),
                eq(List.of(r1)),
                eq(1),
                any(ParameterizedPreparedStatementSetter.class)
        );
        verify(recordingListener).onRidersOffline(List.of(r1));
    }

    @Test
    void offlineSweeper_skipsDbWhenNoRidersAreSilent() {
        RedisGeoStore geoStore = mock(RedisGeoStore.class);
        JdbcTemplate jdbcTemplate = mock(JdbcTemplate.class);
        when(geoStore.getOfflineThresholdSeconds()).thenReturn(60);
        when(geoStore.evictOfflineRiders(any(), anyInt())).thenReturn(List.of());

        OfflineRiderSweeper sweeper = new OfflineRiderSweeper(
                geoStore, jdbcTemplate, List.of(), Clock.fixed(FIXED_NOW, ZoneOffset.UTC));

        assertThat(sweeper.sweepOnce()).isEmpty();
        verifyNoInteractions(jdbcTemplate);
    }

    @SuppressWarnings("unchecked")
    @Test
    void historyFlusher_requeuesDirtyRiderIdsWhenDbFails() {
        RedisGeoStore geoStore = mock(RedisGeoStore.class);
        JdbcTemplate jdbcTemplate = mock(JdbcTemplate.class);
        UUID r1 = UUID.randomUUID();
        var loc = new RedisGeoStore.RiderLocation(r1, 12.97, 77.59, 90.0, 20.0, "tdr1y6", true, FIXED_NOW);

        when(geoStore.drainDirtyLocations(anyInt(), eq(FIXED_NOW))).thenReturn(List.of(loc));
        when(jdbcTemplate.batchUpdate(
                anyString(),
                eq(List.of(loc)),
                eq(1),
                any(ParameterizedPreparedStatementSetter.class)
        )).thenThrow(new RuntimeException("db unavailable"));

        LocationHistoryFlusher flusher = new LocationHistoryFlusher(
                geoStore, jdbcTemplate, Clock.fixed(FIXED_NOW, ZoneOffset.UTC));

        assertThatThrownBy(flusher::flushOnce).hasMessageContaining("db unavailable");
        verify(geoStore).requeueDirtyRiderIds(List.of(r1));
    }
}
