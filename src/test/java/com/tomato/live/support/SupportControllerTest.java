package com.tomato.live.support;

import static org.mockito.ArgumentMatchers.any;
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
import java.util.Map;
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

@WebMvcTest(controllers = SupportController.class)
@Import({SecurityConfig.class, GlobalExceptionHandler.class, JwtService.class})
@EnableConfigurationProperties(AppProperties.class)
@ActiveProfiles("test")
class SupportControllerTest {

    @Autowired
    private MockMvc mockMvc;

    @Autowired
    private JwtService jwtService;

    @MockitoBean
    private SupportAgentService supportAgentService;

    private String tokenFor(UserRole role) {
        UUID id = UUID.randomUUID();
        return jwtService.issueToken(new AuthenticatedUser(id, role.toJson() + "@test.local", role, id));
    }

    @Test
    void ask_requiresAuthentication() throws Exception {
        mockMvc.perform(post("/api/support/ask")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"question\":\"where is my order?\"}"))
                .andExpect(status().isUnauthorized())
                .andExpect(jsonPath("$.error.code").value("UNAUTHORIZED"));
    }

    @Test
    void ask_returnsGroundedResponseWithToolCalls() throws Exception {
        UUID orderId = UUID.randomUUID();
        when(supportAgentService.ask(any(), any())).thenReturn(new SupportDtos.AskResponse(
                "Order is READY.",
                orderId,
                "READY",
                360,
                "RIDER_OFFER_TIMEOUT",
                List.of("RIDER_OFFER_TIMEOUT"),
                "groq",
                "llama-3.3-70b-versatile",
                List.of(new SupportDtos.ToolCallRecord(
                        "get_order_status", Map.of("order_id", orderId.toString()), Map.of("status", "READY")))
        ));

        mockMvc.perform(post("/api/support/ask")
                        .header("Authorization", "Bearer " + tokenFor(UserRole.CUSTOMER))
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"order_id\":\"" + orderId + "\",\"question\":\"why is it late?\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.order_id").value(orderId.toString()))
                .andExpect(jsonPath("$.status").value("READY"))
                .andExpect(jsonPath("$.delay_reason").value("RIDER_OFFER_TIMEOUT"))
                .andExpect(jsonPath("$.provider").value("groq"))
                .andExpect(jsonPath("$.tool_calls[0].tool").value("get_order_status"));
    }

    @Test
    void ask_rejectsBlankQuestion() throws Exception {
        mockMvc.perform(post("/api/support/ask")
                        .header("Authorization", "Bearer " + tokenFor(UserRole.CUSTOMER))
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"question\":\"   \"}"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.error.code").value("VALIDATION_ERROR"));
    }

    @Test
    void getOpsDelays_requiresAdminRole() throws Exception {
        mockMvc.perform(get("/api/ops/delays")
                        .header("Authorization", "Bearer " + tokenFor(UserRole.CUSTOMER)))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.error.code").value("FORBIDDEN"));
    }

    @Test
    void getOpsDelays_returnsClassifiedDelaysForAdmin() throws Exception {
        UUID orderId = UUID.randomUUID();
        when(supportAgentService.getOpsDelays(50)).thenReturn(new SupportDtos.OpsDelaysResponse(
                10,
                1,
                Map.of("ON_TIME", 9L, "RIDER_OFFER_TIMEOUT", 1L),
                List.of(new SupportDtos.OrderDelayItem(
                        orderId, "READY", "RIDER_OFFER_TIMEOUT", List.of("RIDER_OFFER_TIMEOUT"),
                        4, "2 expired rider offers.", Instant.parse("2026-12-22T14:00:00Z")
                ))
        ));

        mockMvc.perform(get("/api/ops/delays")
                        .header("Authorization", "Bearer " + tokenFor(UserRole.ADMIN)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.analyzed_orders").value(10))
                .andExpect(jsonPath("$.delayed_orders").value(1))
                .andExpect(jsonPath("$.orders[0].primary_reason").value("RIDER_OFFER_TIMEOUT"));
    }
}
