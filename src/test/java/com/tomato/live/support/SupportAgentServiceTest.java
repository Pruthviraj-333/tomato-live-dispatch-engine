package com.tomato.live.support;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.tomato.live.auth.AuthenticatedUser;
import com.tomato.live.auth.UserRole;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

class SupportAgentServiceTest {

    private OrderSupportTools tools;
    private GroqToolClient groqClient;
    private SupportAgentService service;
    private AuthenticatedUser customer;

    @BeforeEach
    void setUp() {
        tools = mock(OrderSupportTools.class);
        groqClient = mock(GroqToolClient.class);
        service = new SupportAgentService(tools, groqClient);
        UUID userId = UUID.randomUUID();
        customer = new AuthenticatedUser(userId, "c@test.local", UserRole.CUSTOMER, userId);
    }

    @Test
    void ask_usesDeterministicFallbackWithAllToolCallsWhenGroqUnconfigured() {
        UUID orderId = UUID.randomUUID();
        when(groqClient.isConfigured()).thenReturn(false);
        when(tools.getOrderStatus(orderId, customer)).thenReturn(Map.of(
                "order_id", orderId.toString(),
                "status", "READY",
                "payment_status", "PAID"
        ));
        when(tools.getOrderTimeline(orderId, customer)).thenReturn(Map.of(
                "order_id", orderId.toString(),
                "expired_offer_count", 2
        ));
        when(tools.getRiderEta(orderId, customer)).thenReturn(Map.of(
                "order_id", orderId.toString(),
                "eta_seconds", 420,
                "remaining_km", 2.4,
                "rider_assigned", false
        ));
        when(tools.classifyDelayReason(orderId, customer)).thenReturn(Map.of(
                "primary_reason", "RIDER_OFFER_TIMEOUT",
                "reasons", List.of("RIDER_OFFER_TIMEOUT", "NO_RIDER_AVAILABLE"),
                "summary", "2 expired rider offers caused re-dispatch."
        ));

        SupportDtos.AskResponse res = service.ask(
                new SupportDtos.AskRequest(null, "Why is my order " + orderId + " late?"),
                customer
        );

        assertThat(res.orderId()).isEqualTo(orderId);
        assertThat(res.status()).isEqualTo("READY");
        assertThat(res.etaSeconds()).isEqualTo(420);
        assertThat(res.delayReason()).isEqualTo("RIDER_OFFER_TIMEOUT");
        assertThat(res.provider()).isEqualTo("deterministic_fallback");
        assertThat(res.toolCalls()).hasSize(4);
        assertThat(res.answer()).contains("READY").contains("RIDER_OFFER_TIMEOUT").contains("7 min");
    }

    @Test
    void ask_fallsBackIfGroqReturnsAnswerWithoutCallingTools() throws Exception {
        UUID orderId = UUID.randomUUID();
        when(groqClient.isConfigured()).thenReturn(true);
        when(groqClient.runWithTools(eq(orderId), any(), eq(customer), eq(tools)))
                .thenReturn(new GroqToolClient.GroqCompletion("Your food is definitely delivered!", List.of()));
        when(tools.getOrderStatus(orderId, customer)).thenReturn(Map.of(
                "order_id", orderId.toString(), "status", "PLACED", "payment_status", "PENDING"));
        when(tools.getOrderTimeline(orderId, customer)).thenReturn(Map.of("events", List.of()));
        when(tools.getRiderEta(orderId, customer)).thenReturn(Map.of("eta_seconds", 900, "rider_assigned", false));
        when(tools.classifyDelayReason(orderId, customer)).thenReturn(Map.of(
                "primary_reason", "PAYMENT_PENDING", "reasons", List.of("PAYMENT_PENDING"), "summary", "Waiting on payment."));

        SupportDtos.AskResponse res = service.ask(
                new SupportDtos.AskRequest(orderId, "Where is my order?"), customer);

        // Refuses the ungrounded LLM reply and returns tool-grounded status instead.
        assertThat(res.provider()).isEqualTo("deterministic_fallback");
        assertThat(res.status()).isEqualTo("PLACED");
        assertThat(res.answer()).contains("PLACED").doesNotContain("definitely delivered");
    }

    @Test
    void ask_usesGroqAnswerWhenToolsWereCalledAndAttachesAuthoritativeFields() throws Exception {
        UUID orderId = UUID.randomUUID();
        var call = new SupportDtos.ToolCallRecord(
                "get_order_status", Map.of("order_id", orderId.toString()), Map.of("status", "PICKED_UP"));

        when(groqClient.isConfigured()).thenReturn(true);
        when(groqClient.getModel()).thenReturn("llama-3.3-70b-versatile");
        when(groqClient.runWithTools(eq(orderId), any(), eq(customer), eq(tools)))
                .thenReturn(new GroqToolClient.GroqCompletion("Your order is PICKED_UP and ~6 minutes away.", List.of(call)));
        when(tools.getOrderStatus(orderId, customer)).thenReturn(Map.of("status", "PICKED_UP", "payment_status", "PAID"));
        when(tools.getRiderEta(orderId, customer)).thenReturn(Map.of("eta_seconds", 360));
        when(tools.classifyDelayReason(orderId, customer)).thenReturn(Map.of(
                "primary_reason", "ON_TIME", "reasons", List.of("ON_TIME"), "summary", "On schedule."));

        SupportDtos.AskResponse res = service.ask(
                new SupportDtos.AskRequest(orderId, "Where is my order?"), customer);

        assertThat(res.provider()).isEqualTo("groq");
        assertThat(res.model()).isEqualTo("llama-3.3-70b-versatile");
        assertThat(res.status()).isEqualTo("PICKED_UP");
        assertThat(res.etaSeconds()).isEqualTo(360);
        assertThat(res.delayReason()).isEqualTo("ON_TIME");
        assertThat(res.toolCalls()).hasSize(1);
    }

    @Test
    void ask_handlesMissingOrderWithoutInventingStatus() {
        when(tools.findLatestCustomerOrderId(customer)).thenReturn(Optional.empty());

        SupportDtos.AskResponse res = service.ask(
                new SupportDtos.AskRequest(null, "Where is my order?"), customer);

        assertThat(res.orderId()).isNull();
        assertThat(res.status()).isNull();
        assertThat(res.answer()).contains("order_id");
        verify(tools).findLatestCustomerOrderId(customer);
    }
}
