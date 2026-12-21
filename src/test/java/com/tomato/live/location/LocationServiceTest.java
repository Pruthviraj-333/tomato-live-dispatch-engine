package com.tomato.live.location;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyDouble;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.datatype.jsr310.JavaTimeModule;
import com.tomato.live.auth.AuthenticatedUser;
import com.tomato.live.auth.UserRole;
import com.tomato.live.common.AppException;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.Set;
import java.util.UUID;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.jdbc.core.simple.JdbcClient;

class LocationServiceTest {

    private static final Instant FIXED_NOW = Instant.parse("2026-12-21T15:30:00Z");

    private RedisGeoStore geoStore;
    private JdbcClient jdbc;
    private LocationService service;

    @BeforeEach
    void setUp() {
        geoStore = mock(RedisGeoStore.class);
        jdbc = mock(JdbcClient.class);
        ObjectMapper mapper = new ObjectMapper().registerModule(new JavaTimeModule());
        service = new LocationService(geoStore, jdbc, mapper, Clock.fixed(FIXED_NOW, ZoneOffset.UTC));
    }

    @Test
    void ingestPing_steadyStateSkipsPostgresAndPublishesActiveOrderEvent() {
        UUID riderId = UUID.randomUUID();
        UUID orderId = UUID.randomUUID();
        AuthenticatedUser rider = new AuthenticatedUser(UUID.randomUUID(), "r@test.local", UserRole.RIDER, riderId);
        var req = new LocationDtos.LocationPingRequest(12.9716, 77.5946, 180.0, 26.0);

        when(geoStore.recordPing(eq(riderId), eq(12.9716), eq(77.5946), eq(180.0), eq(26.0), eq(FIXED_NOW)))
                .thenReturn(new RedisGeoStore.PingResult(false, Set.of(orderId), "tdr1y6", FIXED_NOW));

        LocationDtos.LocationResponse res = service.ingestPing(riderId, req, rider);

        assertThat(res.riderId()).isEqualTo(riderId);
        assertThat(res.online()).isTrue();
        assertThat(res.recordedAt()).isEqualTo(FIXED_NOW);
        verifyNoInteractions(jdbc);

        ArgumentCaptor<String> payloadCaptor = ArgumentCaptor.forClass(String.class);
        verify(geoStore).publishOrderLocationEvent(eq(orderId), payloadCaptor.capture());
        assertThat(payloadCaptor.getValue())
                .contains("\"type\":\"location\"")
                .contains(orderId.toString())
                .contains(riderId.toString());
    }

    @Test
    void ingestPing_newlyOnlineUpdatesPostgresOnce() {
        UUID riderId = UUID.randomUUID();
        AuthenticatedUser rider = new AuthenticatedUser(UUID.randomUUID(), "r@test.local", UserRole.RIDER, riderId);
        var req = new LocationDtos.LocationPingRequest(12.9716, 77.5946, null, null);

        JdbcClient.StatementSpec spec = mock(JdbcClient.StatementSpec.class);
        when(jdbc.sql(any())).thenReturn(spec);
        when(spec.param(any(String.class), any())).thenReturn(spec);
        when(spec.update()).thenReturn(1);

        when(geoStore.recordPing(eq(riderId), anyDouble(), anyDouble(), eq(null), eq(null), eq(FIXED_NOW)))
                .thenReturn(new RedisGeoStore.PingResult(true, Set.of(), "tdr1y6", FIXED_NOW));

        service.ingestPing(riderId, req, rider);

        verify(spec).update();
        verify(geoStore, never()).publishOrderLocationEvent(any(), any());
    }

    @Test
    void ingestPing_forbidsAnotherRiderAndCustomer() {
        UUID targetRider = UUID.randomUUID();
        var req = new LocationDtos.LocationPingRequest(12.97, 77.59, null, null);

        AuthenticatedUser otherRider = new AuthenticatedUser(UUID.randomUUID(), "r2@test.local", UserRole.RIDER, UUID.randomUUID());
        assertThatThrownBy(() -> service.ingestPing(targetRider, req, otherRider))
                .isInstanceOf(AppException.class)
                .extracting("code").isEqualTo("RIDER_ACCESS_DENIED");

        AuthenticatedUser customer = new AuthenticatedUser(UUID.randomUUID(), "c@test.local", UserRole.CUSTOMER, UUID.randomUUID());
        assertThatThrownBy(() -> service.ingestPing(targetRider, req, customer))
                .isInstanceOf(AppException.class)
                .extracting("code").isEqualTo("RIDER_ACCESS_DENIED");

        verifyNoInteractions(geoStore);
    }
}
