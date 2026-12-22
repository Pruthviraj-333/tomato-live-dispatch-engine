package com.tomato.live.dispatch;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.datatype.jsr310.JavaTimeModule;
import com.tomato.live.auth.AuthenticatedUser;
import com.tomato.live.auth.UserRole;
import com.tomato.live.common.AppException;
import com.tomato.live.config.AppProperties;
import com.tomato.live.location.RedisGeoStore;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.transaction.support.TransactionTemplate;

class DispatchServiceGuardsTest {

    private static final Instant FIXED_NOW = Instant.parse("2026-12-22T12:00:00Z");

    private DispatchService buildService(
            JdbcClient jdbc,
            TransactionTemplate txTemplate,
            RedisGeoStore geoStore,
            DispatchQueueSupport queueSupport
    ) {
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
        ObjectMapper mapper = new ObjectMapper().registerModule(new JavaTimeModule());
        return new DispatchService(
                jdbc, txTemplate, geoStore, queueSupport, mapper, props, Clock.fixed(FIXED_NOW, ZoneOffset.UTC)
        );
    }

    @Test
    void dispatchOrder_skipsWhenAnotherWorkerHoldsLease() {
        JdbcClient jdbc = mock(JdbcClient.class);
        TransactionTemplate tx = mock(TransactionTemplate.class);
        RedisGeoStore geoStore = mock(RedisGeoStore.class);
        DispatchQueueSupport queueSupport = mock(DispatchQueueSupport.class);

        UUID orderId = UUID.randomUUID();
        when(queueSupport.acquireOrderLease(orderId, Duration.ofSeconds(5))).thenReturn(Optional.empty());

        DispatchService service = buildService(jdbc, tx, geoStore, queueSupport);
        assertThat(service.dispatchOrder(orderId)).isEqualTo(DispatchService.DispatchOutcome.LOCKED_BY_OTHER);
        verify(queueSupport, never()).releaseOrderLease(any(), any());
    }

    @Test
    void getRiderOffers_forbidsOtherRiderAndCustomer() {
        DispatchService service = buildService(
                mock(JdbcClient.class),
                mock(TransactionTemplate.class),
                mock(RedisGeoStore.class),
                mock(DispatchQueueSupport.class)
        );

        UUID targetRider = UUID.randomUUID();
        AuthenticatedUser otherRider = new AuthenticatedUser(UUID.randomUUID(), "r2@test.local", UserRole.RIDER, UUID.randomUUID());
        AuthenticatedUser customer = new AuthenticatedUser(UUID.randomUUID(), "c@test.local", UserRole.CUSTOMER, UUID.randomUUID());

        assertThatThrownBy(() -> service.getRiderOffers(targetRider, otherRider))
                .isInstanceOf(AppException.class)
                .extracting("code").isEqualTo("RIDER_ACCESS_DENIED");

        assertThatThrownBy(() -> service.getRiderOffers(targetRider, customer))
                .isInstanceOf(AppException.class)
                .extracting("code").isEqualTo("RIDER_ACCESS_DENIED");
    }

    @Test
    void acceptOffer_forbidsOtherRiderBeforeTouchingDatabase() {
        DispatchService service = buildService(
                mock(JdbcClient.class),
                mock(TransactionTemplate.class),
                mock(RedisGeoStore.class),
                mock(DispatchQueueSupport.class)
        );

        UUID riderId = UUID.randomUUID();
        UUID offerId = UUID.randomUUID();
        AuthenticatedUser otherRider = new AuthenticatedUser(UUID.randomUUID(), "r2@test.local", UserRole.RIDER, UUID.randomUUID());

        assertThatThrownBy(() -> service.acceptOffer(riderId, offerId, otherRider))
                .isInstanceOf(AppException.class)
                .extracting("code").isEqualTo("RIDER_ACCESS_DENIED");
    }
}
