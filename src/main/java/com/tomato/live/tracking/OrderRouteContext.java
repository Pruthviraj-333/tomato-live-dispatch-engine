package com.tomato.live.tracking;

import com.tomato.live.order.OrderStatus;
import java.util.UUID;

/**
 * Lightweight immutable order route snapshot cached while an SSE subscriber is connected,
 * allowing 5s rider location pings to recompute ETA with zero Postgres queries.
 */
public record OrderRouteContext(
        UUID orderId,
        OrderStatus status,
        UUID assignedRiderId,
        double pickupLat,
        double pickupLng,
        double dropoffLat,
        double dropoffLng,
        Integer lastEtaSeconds
) {
    public OrderRouteContext withStatus(OrderStatus nextStatus, Integer etaSeconds) {
        return new OrderRouteContext(
                orderId, nextStatus, assignedRiderId, pickupLat, pickupLng, dropoffLat, dropoffLng,
                etaSeconds != null ? etaSeconds : lastEtaSeconds
        );
    }

    public OrderRouteContext withAssignedRider(UUID riderId, Integer etaSeconds) {
        return new OrderRouteContext(
                orderId, status, riderId, pickupLat, pickupLng, dropoffLat, dropoffLng,
                etaSeconds != null ? etaSeconds : lastEtaSeconds
        );
    }

    public OrderRouteContext withEta(Integer etaSeconds) {
        return new OrderRouteContext(
                orderId, status, assignedRiderId, pickupLat, pickupLng, dropoffLat, dropoffLng,
                etaSeconds != null ? etaSeconds : lastEtaSeconds
        );
    }
}
