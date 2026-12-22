package com.tomato.live.ops;

import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.tomato.live.auth.AuthenticatedUser;
import com.tomato.live.auth.JwtService;
import com.tomato.live.auth.UserRole;
import com.tomato.live.common.GlobalExceptionHandler;
import com.tomato.live.config.AppProperties;
import com.tomato.live.config.SecurityConfig;
import java.math.BigDecimal;
import java.time.Instant;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.boot.test.autoconfigure.web.servlet.WebMvcTest;
import org.springframework.context.annotation.Import;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;

@WebMvcTest(controllers = OpsController.class)
@Import({SecurityConfig.class, GlobalExceptionHandler.class, JwtService.class})
@EnableConfigurationProperties(AppProperties.class)
@ActiveProfiles("test")
class OpsControllerTest {

    @Autowired
    private MockMvc mockMvc;

    @Autowired
    private JwtService jwtService;

    @MockitoBean
    private SurgeService surgeService;

    private String tokenFor(UserRole role) {
        UUID id = UUID.randomUUID();
        return jwtService.issueToken(new AuthenticatedUser(id, role.toJson() + "@test.local", role, id));
    }

    @Test
    void getAllSurgeZones_requiresAdminRole() throws Exception {
        mockMvc.perform(get("/api/ops/surge")
                        .header("Authorization", "Bearer " + tokenFor(UserRole.CUSTOMER)))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.error.code").value("FORBIDDEN"));
    }

    @Test
    void getAllSurgeZones_returnsZonesForAdmin() throws Exception {
        when(surgeService.getAllZones()).thenReturn(new SurgeService.OpsSurgeResponse(
                true, 30, 2.5, Instant.parse("2026-12-22T15:00:00Z"),
                List.of(new SurgeService.ZoneSurge("tdr1y6", 12, 4, 3.0, new BigDecimal("1.50")))
        ));

        mockMvc.perform(get("/api/ops/surge")
                        .header("Authorization", "Bearer " + tokenFor(UserRole.ADMIN)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.enabled").value(true))
                .andExpect(jsonPath("$.zones[0].geohash").value("tdr1y6"))
                .andExpect(jsonPath("$.zones[0].surge_multiplier").value(1.50));
    }

    @Test
    void getSurgeAtLocation_returnsZoneForAuthenticatedCustomer() throws Exception {
        when(surgeService.getSnapshotForLocation(12.97, 77.59))
                .thenReturn(new SurgeService.ZoneSurge("tdr1y6", 6, 3, 2.0, new BigDecimal("1.25")));

        mockMvc.perform(get("/api/surge")
                        .param("lat", "12.97")
                        .param("lng", "77.59")
                        .header("Authorization", "Bearer " + tokenFor(UserRole.CUSTOMER)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.geohash").value("tdr1y6"))
                .andExpect(jsonPath("$.surge_multiplier").value(1.25));
    }
}
