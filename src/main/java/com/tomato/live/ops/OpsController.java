package com.tomato.live.ops;

import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.security.SecurityRequirement;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.validation.constraints.DecimalMax;
import jakarta.validation.constraints.DecimalMin;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.validation.annotation.Validated;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

@RestController
@Validated
@SecurityRequirement(name = "bearerAuth")
@Tag(name = "Ops & Surge", description = "Geohash surge pricing visibility and dispatch demand/supply balance")
public class OpsController {

    private final SurgeService surgeService;

    public OpsController(SurgeService surgeService) {
        this.surgeService = surgeService;
    }

    @GetMapping("/api/ops/surge")
    @PreAuthorize("hasRole('ADMIN')")
    @Operation(summary = "List live demand, rider supply, and surge multipliers by geohash zone (admin)")
    public SurgeService.OpsSurgeResponse getAllSurgeZones() {
        return surgeService.getAllZones();
    }

    @GetMapping("/api/surge")
    @Operation(summary = "Check current surge multiplier for a coordinate")
    public SurgeService.ZoneSurge getSurgeAtLocation(
            @RequestParam @DecimalMin("-90.0") @DecimalMax("90.0") double lat,
            @RequestParam @DecimalMin("-180.0") @DecimalMax("180.0") double lng
    ) {
        return surgeService.getSnapshotForLocation(lat, lng);
    }
}
