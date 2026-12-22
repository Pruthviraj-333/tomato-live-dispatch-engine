package com.tomato.live.dispatch;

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
import com.tomato.live.common.AppException;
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
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;

@WebMvcTest(controllers = DispatchController.class)
@Import({SecurityConfig.class, GlobalExceptionHandler.class, JwtService.class})
@EnableConfigurationProperties(AppProperties.class)
@ActiveProfiles("test")
class DispatchControllerTest {

    @Autowired
    private MockMvc mockMvc;

    @Autowired
    private JwtService jwtService;

    @MockitoBean
    private DispatchService dispatchService;

    private String tokenFor(UserRole role, UUID actorId) {
        return jwtService.issueToken(new AuthenticatedUser(UUID.randomUUID(), role.toJson() + "@test.local", role, actorId));
    }

    @Test
    void getOffers_requiresAuthentication() throws Exception {
        mockMvc.perform(get("/api/riders/" + UUID.randomUUID() + "/offers"))
                .andExpect(status().isUnauthorized())
                .andExpect(jsonPath("$.error.code").value("UNAUTHORIZED"));
    }

    @Test
    void getOffers_returnsExactOfferIdAndOrderIdContract() throws Exception {
        UUID riderId = UUID.randomUUID();
        UUID offerId = UUID.randomUUID();
        UUID orderId = UUID.randomUUID();
        Instant expiresAt = Instant.parse("2026-12-22T12:00:30Z");

        when(dispatchService.getRiderOffers(eq(riderId), any()))
                .thenReturn(new DispatchDtos.RiderOffersResponse(List.of(
                        new DispatchDtos.RiderOfferItem(offerId, orderId, 1, 0.42, false, expiresAt)
                )));

        mockMvc.perform(get("/api/riders/" + riderId + "/offers")
                        .header("Authorization", "Bearer " + tokenFor(UserRole.RIDER, riderId)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.offers[0].offer_id").value(offerId.toString()))
                .andExpect(jsonPath("$.offers[0].order_id").value(orderId.toString()))
                .andExpect(jsonPath("$.offers[0].attempt_no").value(1));
    }

    @Test
    void acceptOffer_returns200WhenAccepted() throws Exception {
        UUID riderId = UUID.randomUUID();
        UUID offerId = UUID.randomUUID();
        UUID orderId = UUID.randomUUID();

        when(dispatchService.acceptOffer(eq(riderId), eq(offerId), any()))
                .thenReturn(new DispatchDtos.AcceptOfferResponse(
                        offerId, orderId, riderId, "ACCEPTED", 600, false, null, Instant.parse("2026-12-22T12:00:05Z")
                ));

        mockMvc.perform(post("/api/riders/" + riderId + "/offers/" + offerId + "/accept")
                        .header("Authorization", "Bearer " + tokenFor(UserRole.RIDER, riderId)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.offer_id").value(offerId.toString()))
                .andExpect(jsonPath("$.order_id").value(orderId.toString()))
                .andExpect(jsonPath("$.rider_id").value(riderId.toString()))
                .andExpect(jsonPath("$.status").value("ACCEPTED"))
                .andExpect(jsonPath("$.eta_seconds").value(600));
    }

    @Test
    void acceptOffer_returns409WhenExpiredAfterTimeout() throws Exception {
        UUID riderId = UUID.randomUUID();
        UUID offerId = UUID.randomUUID();

        when(dispatchService.acceptOffer(eq(riderId), eq(offerId), any()))
                .thenThrow(AppException.conflict("OFFER_EXPIRED", "Offer expired before acceptance"));

        mockMvc.perform(post("/api/riders/" + riderId + "/offers/" + offerId + "/accept")
                        .header("Authorization", "Bearer " + tokenFor(UserRole.RIDER, riderId)))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.error.code").value("OFFER_EXPIRED"))
                .andExpect(jsonPath("$.error.request_id").exists());
    }

    @Test
    void rejectOffer_returns200WhenRejected() throws Exception {
        UUID riderId = UUID.randomUUID();
        UUID offerId = UUID.randomUUID();
        UUID orderId = UUID.randomUUID();

        when(dispatchService.rejectOffer(eq(riderId), eq(offerId), any()))
                .thenReturn(new DispatchDtos.RejectOfferResponse(
                        offerId, orderId, riderId, "REJECTED", Instant.parse("2026-12-22T12:00:05Z")
                ));

        mockMvc.perform(post("/api/riders/" + riderId + "/offers/" + offerId + "/reject")
                        .header("Authorization", "Bearer " + tokenFor(UserRole.RIDER, riderId)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("REJECTED"));
    }
}
