package com.tomato.live.location;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.tomato.live.auth.AuthenticatedUser;
import com.tomato.live.auth.JwtService;
import com.tomato.live.auth.UserRole;
import com.tomato.live.common.GlobalExceptionHandler;
import com.tomato.live.config.AppProperties;
import com.tomato.live.config.SecurityConfig;
import java.time.Instant;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.boot.test.autoconfigure.web.servlet.WebMvcTest;
import org.springframework.context.annotation.Import;
import org.springframework.http.MediaType;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;

@WebMvcTest(controllers = LocationController.class)
@Import({SecurityConfig.class, GlobalExceptionHandler.class, JwtService.class})
@EnableConfigurationProperties(AppProperties.class)
@ActiveProfiles("test")
class LocationControllerTest {

    @Autowired
    private MockMvc mockMvc;

    @Autowired
    private JwtService jwtService;

    @MockitoBean
    private LocationService locationService;

    private String tokenFor(UserRole role, UUID actorId) {
        return jwtService.issueToken(new AuthenticatedUser(UUID.randomUUID(), role.toJson() + "@test.local", role, actorId));
    }

    @Test
    void updateLocation_requiresAuthentication() throws Exception {
        mockMvc.perform(post("/api/riders/" + UUID.randomUUID() + "/location")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"lat\":12.97,\"lng\":77.59}"))
                .andExpect(status().isUnauthorized())
                .andExpect(jsonPath("$.error.code").value("UNAUTHORIZED"));
    }

    @Test
    void updateLocation_returnsLocationPayloadForValidPing() throws Exception {
        UUID riderId = UUID.randomUUID();
        when(locationService.ingestPing(eq(riderId), any(), any()))
                .thenReturn(new LocationDtos.LocationResponse(
                        riderId, 12.9716, 77.5946, 120.0, 22.0, "tdr1y6", true, Instant.parse("2026-12-21T15:30:00Z")
                ));

        mockMvc.perform(post("/api/riders/" + riderId + "/location")
                        .header("Authorization", "Bearer " + tokenFor(UserRole.RIDER, riderId))
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"lat\":12.9716,\"lng\":77.5946,\"heading\":120.0,\"speed_kmph\":22.0}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.rider_id").value(riderId.toString()))
                .andExpect(jsonPath("$.lat").value(12.9716))
                .andExpect(jsonPath("$.lng").value(77.5946))
                .andExpect(jsonPath("$.online").value(true));
    }

    @Test
    void updateLocation_rejectsOutOfRangeLatitude() throws Exception {
        UUID riderId = UUID.randomUUID();
        mockMvc.perform(post("/api/riders/" + riderId + "/location")
                        .header("Authorization", "Bearer " + tokenFor(UserRole.RIDER, riderId))
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"lat\":95.0,\"lng\":77.5946}"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.error.code").value("VALIDATION_ERROR"));
    }

    @Test
    void findNearby_requiresAdminRole() throws Exception {
        mockMvc.perform(get("/api/riders/nearby")
                        .param("lat", "12.97")
                        .param("lng", "77.59")
                        .header("Authorization", "Bearer " + tokenFor(UserRole.RIDER, UUID.randomUUID())))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.error.code").value("FORBIDDEN"));
    }

    @Test
    void findNearby_returnsNearbyRidersForAdmin() throws Exception {
        UUID riderId = UUID.randomUUID();
        when(locationService.findNearbyRiders(12.97, 77.59, 3.0, 10))
                .thenReturn(new LocationDtos.NearbyRidersResponse(
                        12.97, 77.59, 3.0,
                        List.of(new LocationDtos.NearbyRiderResponse(riderId, 12.971, 77.591, 0.25))
                ));

        mockMvc.perform(get("/api/riders/nearby")
                        .param("lat", "12.97")
                        .param("lng", "77.59")
                        .param("radius_km", "3.0")
                        .param("limit", "10")
                        .header("Authorization", "Bearer " + tokenFor(UserRole.ADMIN, UUID.randomUUID())))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.riders[0].rider_id").value(riderId.toString()))
                .andExpect(jsonPath("$.riders[0].distance_km").value(0.25));
    }
}
