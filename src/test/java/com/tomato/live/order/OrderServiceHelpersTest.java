package com.tomato.live.order;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.tomato.live.common.AppException;
import java.math.BigDecimal;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.Test;

class OrderServiceHelpersTest {

    @Test
    void validateIdempotencyKey_rejectsBlankAndTooLong() {
        assertThatThrownBy(() -> OrderService.validateIdempotencyKey("  "))
                .isInstanceOf(AppException.class)
                .extracting("code").isEqualTo("MISSING_IDEMPOTENCY_KEY");

        assertThatThrownBy(() -> OrderService.validateIdempotencyKey("x".repeat(256)))
                .isInstanceOf(AppException.class)
                .extracting("code").isEqualTo("INVALID_IDEMPOTENCY_KEY");

        assertThat(OrderService.validateIdempotencyKey("  key-123  ")).isEqualTo("key-123");
    }

    @Test
    void computeSubtotal_prefersItemsAndFallsBackToExplicitTotal() {
        List<OrderDtos.OrderItemResponse> items = OrderService.normalizeItems(List.of(
                new OrderDtos.OrderItemRequest("Biryani", 2, new BigDecimal("250")),
                new OrderDtos.OrderItemRequest("Lassi", null, new BigDecimal("80.5"))
        ));
        assertThat(OrderService.computeSubtotal(items, null)).isEqualByComparingTo("580.50");
        assertThat(OrderService.computeSubtotal(List.of(), new BigDecimal("199"))).isEqualByComparingTo("199.00");

        assertThatThrownBy(() -> OrderService.computeSubtotal(List.of(), null))
                .isInstanceOf(AppException.class)
                .extracting("code").isEqualTo("VALIDATION_ERROR");
    }

    @Test
    void resolveDropoffInput_rejectsHalfCoordinates() {
        OrderDtos.CreateOrderRequest bad = new OrderDtos.CreateOrderRequest(
                UUID.randomUUID(), List.of(), new BigDecimal("100"), null, 12.97, null
        );
        assertThatThrownBy(() -> OrderService.resolveDropoffInput(bad))
                .isInstanceOf(AppException.class)
                .extracting("code").isEqualTo("VALIDATION_ERROR");
    }

    @Test
    void computeRequestHash_isDeterministicAcrossItemOrder() {
        UUID restaurantId = UUID.randomUUID();
        var itemA = new OrderDtos.OrderItemResponse("Naan", 2, new BigDecimal("40.00"));
        var itemB = new OrderDtos.OrderItemResponse("Paneer", 1, new BigDecimal("220.00"));
        var dropoff = new OrderService.ResolvedDropoff(12.97, 77.59);

        String h1 = OrderService.computeRequestHash(restaurantId, List.of(itemA, itemB), new BigDecimal("300.00"), dropoff);
        String h2 = OrderService.computeRequestHash(restaurantId, List.of(itemB, itemA), new BigDecimal("300.00"), dropoff);
        String h3 = OrderService.computeRequestHash(restaurantId, List.of(itemA), new BigDecimal("80.00"), dropoff);

        assertThat(h1).isEqualTo(h2).hasSize(64);
        assertThat(h1).isNotEqualTo(h3);
    }
}
