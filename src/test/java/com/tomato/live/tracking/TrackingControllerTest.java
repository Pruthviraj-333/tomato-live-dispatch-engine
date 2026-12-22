package com.tomato.live.tracking;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.tomato.live.auth.AuthenticatedUser;
import com.tomato.live.auth.JwtService;
import com.tomato.live.auth.UserRole;
import com.tomato.live.common.GlobalExceptionHandler;
import com.tomato.live.config.AppProperties;
import com.tomato.live.config.SecurityConfig;
import java.time.Instant;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.boot.test.autoconfigure.web.servlet.WebMvcTest;
import org.springframework.context.annotation.Import;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

@WebMvcTest(controllers = TrackingController.class)
@Import({SecurityConfig.class, GlobalExceptionHandler.class, JwtService.class})
@EnableConfigurationProperties(AppProperties.class)
@ActiveProfiles("test")
class TrackingControllerTest {

    @Autowired
    private MockMvc mockMvc;

    @Autowired
    private JwtService jwtService;

    @MockitoBean
    private TrackingService trackingService;

    private String customerToken() {
        UUID id = UUID.randomUUID();
        return jwtService.issueToken(new AuthenticatedUser(id, "c@test.local", UserRole.CUSTOMER, id));
    }

    @Test
    void trackOrder_requiresAuthentication() throws Exception {
        mockMvc.perform(get("/api/orders/" + UUID.randomUUID() + "/track"))
                .andExpect(status().isUnauthorized())
                .andExpect(jsonPath("$.error.code").value("UNAUTHORIZED"));
    }

    @Test
    void trackOrder_acceptsQueryTokenAndSetsNoBufferingHeaders() throws Exception {
        UUID orderId = UUID.randomUUID();
        SseEmitter emitter = new SseEmitter(10_000L);
        when(trackingService.subscribe(eq(orderId), any())).thenReturn(emitter);

        mockMvc.perform(get("/api/orders/" + orderId + "/track")
                        .param("token", customerToken()))
                .andExpect(status().isOk())
                .andExpect(header().string("X-Accel-Buffering", "no"))
                .andExpect(header().string("Cache-Control", "no-cache"));

        emitter.complete();
    }

    @Test
    void getTrackingSnapshot_returnsEtaAndLocation() throws Exception {
        UUID orderId = UUID.randomUUID();
        UUID riderId = UUID.randomUUID();
        when(trackingService.getSnapshot(eq(orderId), any())).thenReturn(new TrackingDtos.TrackingEvent(
                "snapshot",
                orderId,
                "PICKED_UP",
                riderId,
                null,
                new TrackingDtos.LocationPoint(12.98, 77.60, 45.0, 24.0, Instant.parse("2026-12-22T13:30:00Z")),
                420,
                2.8,
                "to_dropoff",
                Instant.parse("2026-12-22T13:30:00Z")
        ));

        mockMvc.perform(get("/api/orders/" + orderId + "/tracking")
                        .header("Authorization", "Bearer " + customerToken()))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.order_id").value(orderId.toString()))
                .andExpect(jsonPath("$.status").value("PICKED_UP"))
                .andExpect(jsonPath("$.eta_seconds").value(420))
                .andExpect(jsonPath("$.remaining_km").value(2.8))
                .andExpect(jsonPath("$.eta_phase").value("to_dropoff"))
                .andExpect(jsonPath("$.location.lat").value(12.98));
    }
}
