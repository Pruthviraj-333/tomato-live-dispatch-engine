package com.tomato.live.tracking;

import static org.assertj.core.api.Assertions.assertThat;

import com.tomato.live.config.AppProperties;
import com.tomato.live.order.OrderStatus;
import java.time.Instant;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

class SseHubTest {

    private SseHub newHub() {
        AppProperties props = new AppProperties(
                new AppProperties.Jwt("0123456789abcdef0123456789abcdef", 3600, "tomato-live"),
                new AppProperties.Eval(false),
                new AppProperties.Payment("whsec_test", 300),
                new AppProperties.Ai("https://api.groq.com/openai/v1", "", "llama-3.3-70b-versatile", 10),
                new AppProperties.Dispatch(true, 30, List.of(3.0, 6.0, 10.0), 500, 2000, 2000),
                new AppProperties.Location(60, 5000, 30000),
                new AppProperties.Tracking(60000, 15000),
                new AppProperties.Surge(false, 30, 2.5),
                new AppProperties.RateLimit(false, 120, 60, 30, 120, 300),
                new AppProperties.Cors(List.of("*"))
        );
        return new SseHub(props);
    }

    @Test
    void registerBroadcastAndCompleteOrder_manageSubscribersAndContextCleanly() {
        SseHub hub = newHub();
        UUID orderId = UUID.randomUUID();
        OrderRouteContext context = new OrderRouteContext(
                orderId, OrderStatus.READY, null, 12.97, 77.59, 12.99, 77.61, 600);
        TrackingDtos.TrackingEvent snapshot = new TrackingDtos.TrackingEvent(
                "snapshot", orderId, "READY", null, null, null, 600, 3.1, "pending_assignment", Instant.now());

        SseEmitter emitter1 = hub.register(orderId, context, snapshot);
        SseEmitter emitter2 = hub.register(orderId, context, snapshot);

        assertThat(emitter1).isNotNull();
        assertThat(emitter2).isNotNull();
        assertThat(hub.hasSubscribers(orderId)).isTrue();
        assertThat(hub.activeOrderCount()).isEqualTo(1);
        assertThat(hub.activeConnectionCount()).isEqualTo(2);
        assertThat(hub.getContext(orderId).status()).isEqualTo(OrderStatus.READY);

        int delivered = hub.broadcast(orderId, "location", snapshot);
        assertThat(delivered).isEqualTo(2);

        hub.completeOrder(orderId);
        assertThat(hub.hasSubscribers(orderId)).isFalse();
        assertThat(hub.activeOrderCount()).isZero();
        assertThat(hub.activeConnectionCount()).isZero();
        assertThat(hub.getContext(orderId)).isNull();
    }
}
