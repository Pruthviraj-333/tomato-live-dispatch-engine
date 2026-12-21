package com.tomato.live.location;

import com.fasterxml.jackson.annotation.JsonProperty;
import java.time.Instant;
import java.util.UUID;

/**
 * Pub/Sub payload emitted to {@code track:order:<orderId>} whenever a rider carrying
 * an active order sends a location ping. Consumed by the SSE tracking gateway.
 */
public record RiderLocationEvent(
        String type,
        @JsonProperty("order_id") UUID orderId,
        @JsonProperty("rider_id") UUID riderId,
        double lat,
        double lng,
        Double heading,
        @JsonProperty("speed_kmph") Double speedKmph,
        @JsonProperty("recorded_at") Instant recordedAt
) {
    public static final String TYPE_LOCATION = "location";

    public static RiderLocationEvent of(
            UUID orderId,
            UUID riderId,
            double lat,
            double lng,
            Double heading,
            Double speedKmph,
            Instant recordedAt
    ) {
        return new RiderLocationEvent(TYPE_LOCATION, orderId, riderId, lat, lng, heading, speedKmph, recordedAt);
    }
}
