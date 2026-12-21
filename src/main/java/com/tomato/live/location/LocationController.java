package com.tomato.live.location;

import com.tomato.live.auth.AuthenticatedUser;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.security.SecurityRequirement;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.validation.Valid;
import jakarta.validation.constraints.DecimalMax;
import jakarta.validation.constraints.DecimalMin;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import java.util.UUID;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.validation.annotation.Validated;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequestMapping("/api/riders")
@Validated
@SecurityRequirement(name = "bearerAuth")
@Tag(name = "Rider Locations", description = "High-frequency Redis GEO location pings and nearest-rider search")
public class LocationController {

    private final LocationService locationService;

    public LocationController(LocationService locationService) {
        this.locationService = locationService;
    }

    @PostMapping("/{id}/location")
    @Operation(summary = "Ingest a rider GPS ping into Redis GEO (intended every 5 seconds)")
    public LocationDtos.LocationResponse updateLocation(
            @PathVariable UUID id,
            @Valid @RequestBody LocationDtos.LocationPingRequest request,
            @AuthenticationPrincipal AuthenticatedUser user
    ) {
        return locationService.ingestPing(id, request, user);
    }

    @GetMapping("/{id}/location")
    @Operation(summary = "Fetch a rider's latest known location and online status")
    public LocationDtos.LocationResponse getLocation(
            @PathVariable UUID id,
            @AuthenticationPrincipal AuthenticatedUser user
    ) {
        return locationService.getLocation(id, user);
    }

    @GetMapping("/nearby")
    @PreAuthorize("hasRole('ADMIN')")
    @Operation(summary = "Query live online riders near a coordinate using Redis GEOSEARCH (admin)")
    public LocationDtos.NearbyRidersResponse findNearby(
            @RequestParam @DecimalMin("-90.0") @DecimalMax("90.0") double lat,
            @RequestParam @DecimalMin("-180.0") @DecimalMax("180.0") double lng,
            @RequestParam(name = "radius_km", defaultValue = "5.0") @DecimalMin("0.1") @DecimalMax("50.0") double radiusKm,
            @RequestParam(defaultValue = "20") @Min(1) @Max(100) int limit
    ) {
        return locationService.findNearbyRiders(lat, lng, radiusKm, limit);
    }
}
