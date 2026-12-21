package com.tomato.live.order;

import com.fasterxml.jackson.annotation.JsonProperty;
import jakarta.validation.Valid;
import jakarta.validation.constraints.DecimalMax;
import jakarta.validation.constraints.DecimalMin;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Size;
import java.math.BigDecimal;
import java.time.Instant;
import java.util.List;
import java.util.UUID;

public final class OrderDtos {

    private OrderDtos() {}

    public record GeoPoint(
            @NotNull @DecimalMin("-90.0") @DecimalMax("90.0") Double lat,
            @NotNull @DecimalMin("-180.0") @DecimalMax("180.0") Double lng
    ) {}

    public record OrderItemRequest(
            @NotBlank @Size(max = 150) String name,
            @Min(1) @Max(100) Integer qty,
            @NotNull @DecimalMin("0.01") BigDecimal price
    ) {
        public int effectiveQty() {
            return qty != null ? qty : 1;
        }
    }

    public record CreateOrderRequest(
            @NotNull @JsonProperty("restaurant_id") UUID restaurantId,
            @Valid @Size(max = 50) List<OrderItemRequest> items,
            @DecimalMin("0.01") BigDecimal total,
            @Valid GeoPoint dropoff,
            @JsonProperty("dropoff_lat") @DecimalMin("-90.0") @DecimalMax("90.0") Double dropoffLat,
            @JsonProperty("dropoff_lng") @DecimalMin("-180.0") @DecimalMax("180.0") Double dropoffLng
    ) {}

    public record UpdateOrderStatusRequest(
            @NotNull OrderStatus status,
            @Size(max = 255) String reason
    ) {}

    public record OrderItemResponse(
            String name,
            int qty,
            BigDecimal price
    ) {}

    public record OrderEventResponse(
            long id,
            @JsonProperty("from_status") String fromStatus,
            @JsonProperty("to_status") String toStatus,
            @JsonProperty("actor_id") UUID actorId,
            @JsonProperty("actor_role") String actorRole,
            String note,
            @JsonProperty("created_at") Instant createdAt
    ) {}

    /**
     * Always includes exact required fields: id, status, total.
     */
    public record OrderResponse(
            UUID id,
            OrderStatus status,
            BigDecimal total,
            @JsonProperty("payment_status") PaymentStatus paymentStatus,
            BigDecimal subtotal,
            @JsonProperty("surge_multiplier") BigDecimal surgeMultiplier,
            @JsonProperty("customer_id") UUID customerId,
            @JsonProperty("restaurant_id") UUID restaurantId,
            @JsonProperty("assigned_rider_id") UUID assignedRiderId,
            List<OrderItemResponse> items,
            GeoPoint pickup,
            GeoPoint dropoff,
            @JsonProperty("eta_seconds") Integer etaSeconds,
            @JsonProperty("batch_id") UUID batchId,
            @JsonProperty("cancel_reason") String cancelReason,
            @JsonProperty("placed_at") Instant placedAt,
            @JsonProperty("accepted_at") Instant acceptedAt,
            @JsonProperty("ready_at") Instant readyAt,
            @JsonProperty("picked_up_at") Instant pickedUpAt,
            @JsonProperty("delivered_at") Instant deliveredAt,
            @JsonProperty("cancelled_at") Instant cancelledAt,
            List<OrderEventResponse> events
    ) {}

    public record CreateOrderResult(OrderResponse order, boolean replayed) {}
}
