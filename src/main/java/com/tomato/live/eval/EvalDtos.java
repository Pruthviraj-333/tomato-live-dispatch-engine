package com.tomato.live.eval;

import com.fasterxml.jackson.annotation.JsonProperty;
import jakarta.validation.Valid;
import jakarta.validation.constraints.DecimalMax;
import jakarta.validation.constraints.DecimalMin;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotNull;
import java.util.List;
import java.util.UUID;

public final class EvalDtos {

    private EvalDtos() {}

    public record GeoPoint(
            @NotNull @DecimalMin("-90.0") @DecimalMax("90.0") Double lat,
            @NotNull @DecimalMin("-180.0") @DecimalMax("180.0") Double lng
    ) {}

    public record CreateActorsRequest(
            @Min(0) @Max(500) Integer riders,
            @Min(0) @Max(100) Integer restaurants,
            @Min(0) @Max(500) Integer customers,
            @NotNull @Valid GeoPoint near,
            @JsonProperty("rider_capacity") @Min(1) @Max(10) Integer riderCapacity
    ) {}

    public record RiderActor(UUID id, String token, int capacity) {}

    public record RestaurantActor(UUID id, String token) {}

    public record CustomerActor(UUID id, String token) {}

    public record CreateActorsResponse(
            List<RiderActor> riders,
            List<RestaurantActor> restaurants,
            List<CustomerActor> customers
    ) {}
}
