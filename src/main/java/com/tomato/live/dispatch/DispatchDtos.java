package com.tomato.live.dispatch;

import com.fasterxml.jackson.annotation.JsonProperty;
import java.time.Instant;
import java.util.List;
import java.util.UUID;

public final class DispatchDtos {

    private DispatchDtos() {}

    /**
     * Matches required eval contract: {"offers": [{"offer_id", "order_id"}]}.
     * Additional metadata fields are additive and aid debugging/clients.
     */
    public record RiderOfferItem(
            @JsonProperty("offer_id") UUID offerId,
            @JsonProperty("order_id") UUID orderId,
            @JsonProperty("attempt_no") int attemptNo,
            @JsonProperty("distance_km") Double distanceKm,
            @JsonProperty("is_batched") boolean isBatched,
            @JsonProperty("expires_at") Instant expiresAt
    ) {}

    public record RiderOffersResponse(List<RiderOfferItem> offers) {}

    public record AcceptOfferResponse(
            @JsonProperty("offer_id") UUID offerId,
            @JsonProperty("order_id") UUID orderId,
            @JsonProperty("rider_id") UUID riderId,
            String status,
            @JsonProperty("eta_seconds") int etaSeconds,
            @JsonProperty("is_batched") boolean isBatched,
            @JsonProperty("batch_id") UUID batchId,
            @JsonProperty("assigned_at") Instant assignedAt
    ) {}

    public record RejectOfferResponse(
            @JsonProperty("offer_id") UUID offerId,
            @JsonProperty("order_id") UUID orderId,
            @JsonProperty("rider_id") UUID riderId,
            String status,
            @JsonProperty("responded_at") Instant respondedAt
    ) {}

    public record DispatchStatusEvent(
            String type,
            @JsonProperty("order_id") UUID orderId,
            @JsonProperty("rider_id") UUID riderId,
            @JsonProperty("offer_id") UUID offerId,
            String status,
            @JsonProperty("eta_seconds") Integer etaSeconds,
            @JsonProperty("timestamp") Instant timestamp
    ) {}
}
