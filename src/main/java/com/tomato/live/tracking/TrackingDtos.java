package com.tomato.live.tracking;

import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.annotation.JsonProperty;
import java.time.Instant;
import java.util.UUID;

public final class TrackingDtos {

    private TrackingDtos() {}

    @JsonInclude(JsonInclude.Include.NON_NULL)
    public record LocationPoint(
            double lat,
            double lng,
            Double heading,
            @JsonProperty("speed_kmph") Double speedKmph,
            @JsonProperty("recorded_at") Instant recordedAt
    ) {}

    @JsonInclude(JsonInclude.Include.NON_NULL)
    public record TrackingEvent(
            String type,
            @JsonProperty("order_id") UUID orderId,
            String status,
            @JsonProperty("rider_id") UUID riderId,
            @JsonProperty("offer_id") UUID offerId,
            LocationPoint location,
            @JsonProperty("eta_seconds") Integer etaSeconds,
            @JsonProperty("remaining_km") Double remainingKm,
            @JsonProperty("eta_phase") String etaPhase,
            Instant timestamp
    ) {}
}
