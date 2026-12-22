package com.tomato.live.tracking;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.datatype.jsr310.JavaTimeModule;
import com.tomato.live.location.RedisGeoStore;
import com.tomato.live.order.OrderStatus;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.Optional;
import java.util.UUID;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.jdbc.core.simple.JdbcClient;

class TrackingServiceTest {

    private static final Instant FIXED_NOW = Instant.parse("2026-12-22T13:30:00Z");

    private JdbcClient jdbc;
    private RedisGeoStore geoStore;
    private SseHub sseHub;
    private TrackingService service;

    @BeforeEach
    void setUp() {
        jdbc = mock(JdbcClient.class);
        geoStore = mock(RedisGeoStore.class);
        sseHub = mock(SseHub.class);
        ObjectMapper mapper = new ObjectMapper().registerModule(new JavaTimeModule());
        service = new TrackingService(jdbc, geoStore, sseHub, mapper, Clock.fixed(FIXED_NOW, ZoneOffset.UTC));
    }

    @Test
    void extractOrderId_parsesValidChannelsAndRejectsInvalid() {
        UUID orderId = UUID.randomUUID();
        assertThat(RedisTrackingConfig.extractOrderId("track:order:" + orderId)).isEqualTo(orderId);
        assertThat(RedisTrackingConfig.extractOrderId("track:order:not-a-uuid")).isNull();
        assertThat(RedisTrackingConfig.extractOrderId("other:channel:" + orderId)).isNull();
        assertThat(RedisTrackingConfig.extractOrderId(null)).isNull();
    }

    @Test
    void handleLocationEvent_recomputesEtaWithoutTouchingPostgres() {
        UUID orderId = UUID.randomUUID();
        UUID riderId = UUID.randomUUID();
        OrderRouteContext context = new OrderRouteContext(
                orderId, OrderStatus.PICKED_UP, riderId, 12.97, 77.59, 13.02, 77.59, 900);

        when(sseHub.hasSubscribers(orderId)).thenReturn(true);
        when(sseHub.getContext(orderId)).thenReturn(context);

        String payload = """
                {"type":"location","order_id":"%s","rider_id":"%s","lat":13.00,"lng":77.59,"speed_kmph":24.0,"recorded_at":"2026-12-22T13:30:00Z"}
                """.formatted(orderId, riderId);

        service.handlePubSubMessage(orderId, payload);

        verifyNoInteractions(jdbc);
        ArgumentCaptor<TrackingDtos.TrackingEvent> eventCaptor = ArgumentCaptor.forClass(TrackingDtos.TrackingEvent.class);
        verify(sseHub).broadcast(eq(orderId), eq("location"), eventCaptor.capture());

        TrackingDtos.TrackingEvent event = eventCaptor.getValue();
        assertThat(event.type()).isEqualTo("location");
        assertThat(event.status()).isEqualTo("PICKED_UP");
        assertThat(event.etaPhase()).isEqualTo("to_dropoff");
        assertThat(event.etaSeconds()).isLessThan(900);
        assertThat(event.remainingKm()).isGreaterThan(0.0);
        assertThat(event.location().lat()).isEqualTo(13.00);
    }

    @Test
    void handleRiderAssignedEvent_preservesReadyOrderStatusInsteadOfOfferAccepted() {
        UUID orderId = UUID.randomUUID();
        UUID riderId = UUID.randomUUID();
        UUID offerId = UUID.randomUUID();
        OrderRouteContext context = new OrderRouteContext(
                orderId, OrderStatus.READY, null, 12.97, 77.59, 13.00, 77.59, null);

        when(sseHub.hasSubscribers(orderId)).thenReturn(true);
        when(sseHub.getContext(orderId)).thenReturn(context);
        when(geoStore.getRiderLocation(eq(riderId), any())).thenReturn(Optional.of(
                new RedisGeoStore.RiderLocation(riderId, 12.96, 77.59, 0.0, 22.0, "tdr1y6", true, FIXED_NOW)
        ));

        String payload = """
                {"type":"rider_assigned","order_id":"%s","rider_id":"%s","offer_id":"%s","status":"ACCEPTED","eta_seconds":700,"timestamp":"2026-12-22T13:30:00Z"}
                """.formatted(orderId, riderId, offerId);

        service.handlePubSubMessage(orderId, payload);

        ArgumentCaptor<OrderRouteContext> ctxCaptor = ArgumentCaptor.forClass(OrderRouteContext.class);
        verify(sseHub).putContext(eq(orderId), ctxCaptor.capture());
        assertThat(ctxCaptor.getValue().status()).isEqualTo(OrderStatus.READY);
        assertThat(ctxCaptor.getValue().assignedRiderId()).isEqualTo(riderId);

        ArgumentCaptor<TrackingDtos.TrackingEvent> eventCaptor = ArgumentCaptor.forClass(TrackingDtos.TrackingEvent.class);
        verify(sseHub).broadcast(eq(orderId), eq("rider_assigned"), eventCaptor.capture());
        assertThat(eventCaptor.getValue().status()).isEqualTo("READY");
        assertThat(eventCaptor.getValue().offerId()).isEqualTo(offerId);
        assertThat(eventCaptor.getValue().etaPhase()).isEqualTo("to_pickup");
    }

    @Test
    void handleStatusEvent_deliveredBroadcastsZeroEtaAndCompletesStream() {
        UUID orderId = UUID.randomUUID();
        UUID riderId = UUID.randomUUID();
        OrderRouteContext context = new OrderRouteContext(
                orderId, OrderStatus.PICKED_UP, riderId, 12.97, 77.59, 13.00, 77.59, 120);

        when(sseHub.hasSubscribers(orderId)).thenReturn(true);
        when(sseHub.getContext(orderId)).thenReturn(context);
        when(geoStore.getRiderLocation(eq(riderId), any())).thenReturn(Optional.empty());

        String payload = """
                {"type":"status","order_id":"%s","rider_id":"%s","status":"DELIVERED","timestamp":"2026-12-22T13:30:00Z"}
                """.formatted(orderId, riderId);

        service.handlePubSubMessage(orderId, payload);

        ArgumentCaptor<TrackingDtos.TrackingEvent> eventCaptor = ArgumentCaptor.forClass(TrackingDtos.TrackingEvent.class);
        verify(sseHub).broadcast(eq(orderId), eq("status"), eventCaptor.capture());
        assertThat(eventCaptor.getValue().status()).isEqualTo("DELIVERED");
        assertThat(eventCaptor.getValue().etaSeconds()).isEqualTo(0);
        verify(sseHub).completeOrder(orderId);
    }
}
