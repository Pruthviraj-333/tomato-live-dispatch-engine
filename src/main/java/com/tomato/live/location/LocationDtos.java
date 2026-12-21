package com.tomato.live.location;

import com.fasterxml.jackson.annotation.JsonProperty;
import jakarta.validation.constraints.DecimalMax;
import jakarta.validation.constraints.DecimalMin;
import jakarta.validation.constraints.NotNull;
import java.time.Instant;
import java.util.List;
import java.util.UUID;

public final class LocationDtos {

    private LocationDtos() {}

    public record LocationPingRequest(
            @NotNull @DecimalMin("-90.0") @DecimalMax("90.0") Double lat,
            @NotNull @DecimalMin("-180.0") @DecimalMax("180.0") Double lng,
            @DecimalMin("0.0") @DecimalMax("360.0") Double heading,
            @JsonProperty("speed_kmph") @DecimalMin("0.0") @DecimalMax("150.0") Double speedKmph
    ) {}

    public record LocationResponse(
            @JsonProperty("rider_id") UUID riderId,
            double lat,
            double lng,
            Double heading,
            @JsonProperty("speed_kmph") Double speedKmph,
            String geohash,
            boolean online,
            @JsonProperty("recorded_at") Instant recordedAt
    ) {}

    public record NearbyRiderResponse(
            @JsonProperty("rider_id") UUID riderId,
            double lat,
            double lng,
            @JsonProperty("distance_km") double distanceKm
    ) {}

    public record NearbyRidersResponse(
            double lat,
            double lng,
            @JsonProperty("radius_km") double radiusKm,
            List<NearbyRiderResponse> riders
    ) {}
}
