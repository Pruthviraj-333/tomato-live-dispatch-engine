package com.tomato.live.auth;

import com.fasterxml.jackson.annotation.JsonProperty;
import jakarta.validation.constraints.DecimalMax;
import jakarta.validation.constraints.DecimalMin;
import jakarta.validation.constraints.Email;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Size;
import java.util.UUID;

public final class AuthDtos {

    private AuthDtos() {}

    public record RegisterRequest(
            @NotBlank @Email @Size(max = 255) String email,
            @NotBlank @Size(min = 8, max = 100) String password,
            @NotBlank @Size(min = 1, max = 150) String name,
            @NotNull UserRole role,
            @JsonProperty("rider_capacity") @Min(1) @Max(10) Integer riderCapacity,
            @DecimalMin("-90.0") @DecimalMax("90.0") Double lat,
            @DecimalMin("-180.0") @DecimalMax("180.0") Double lng
    ) {}

    public record LoginRequest(
            @NotBlank @Email String email,
            @NotBlank String password
    ) {}

    public record AuthResponse(
            String token,
            @JsonProperty("expires_in") long expiresIn,
            @JsonProperty("user_id") UUID userId,
            @JsonProperty("actor_id") UUID actorId,
            UserRole role,
            String email,
            String name
    ) {}

    public record UserProfileResponse(
            @JsonProperty("user_id") UUID userId,
            @JsonProperty("actor_id") UUID actorId,
            String email,
            String name,
            UserRole role
    ) {}
}
