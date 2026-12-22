package com.tomato.live.payment;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.tomato.live.auth.JwtService;
import com.tomato.live.common.AppException;
import com.tomato.live.common.GlobalExceptionHandler;
import com.tomato.live.config.AppProperties;
import com.tomato.live.config.SecurityConfig;
import java.nio.charset.StandardCharsets;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.boot.test.autoconfigure.web.servlet.WebMvcTest;
import org.springframework.context.annotation.Import;
import org.springframework.http.MediaType;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;

@WebMvcTest(controllers = PaymentWebhookController.class)
@Import({SecurityConfig.class, GlobalExceptionHandler.class, JwtService.class})
@EnableConfigurationProperties(AppProperties.class)
@ActiveProfiles("test")
class PaymentWebhookControllerTest {

    @Autowired
    private MockMvc mockMvc;

    @MockitoBean
    private PaymentService paymentService;

    @Test
    void webhook_isPublicAndPassesExactRawBytesAndSignatureHeader() throws Exception {
        UUID orderId = UUID.randomUUID();
        String rawPayload = "{  \"id\" : \"evt_raw_1\" , \"type\" : \"payment.succeeded\" , \"data\" : {\"order_id\":\""
                + orderId + "\",\"amount\":250.0} }";
        String sigHeader = "t=1766412000,v1=" + "ab".repeat(32);

        when(paymentService.handleWebhook(eq(sigHeader), any()))
                .thenReturn(new PaymentDtos.WebhookResponse(
                        true, false, null, "evt_raw_1", orderId, "ACCEPTED", "PAID"
                ));

        mockMvc.perform(post("/api/payments/webhook")
                        .header(WebhookSignatureVerifier.SIGNATURE_HEADER, sigHeader)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(rawPayload))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.received").value(true))
                .andExpect(jsonPath("$.duplicate").value(false))
                .andExpect(jsonPath("$.event_id").value("evt_raw_1"))
                .andExpect(jsonPath("$.order_status").value("ACCEPTED"))
                .andExpect(jsonPath("$.payment_status").value("PAID"));

        ArgumentCaptor<byte[]> bodyCaptor = ArgumentCaptor.forClass(byte[].class);
        verify(paymentService).handleWebhook(eq(sigHeader), bodyCaptor.capture());
        assertThat(new String(bodyCaptor.getValue(), StandardCharsets.UTF_8)).isEqualTo(rawPayload);
    }

    @Test
    void webhook_returns200DuplicateTrueOnReplayOfProcessedEvent() throws Exception {
        UUID orderId = UUID.randomUUID();
        when(paymentService.handleWebhook(any(), any()))
                .thenReturn(new PaymentDtos.WebhookResponse(
                        true, true, null, "evt_dup", orderId, "ACCEPTED", "PAID"
                ));

        mockMvc.perform(post("/api/payments/webhook")
                        .header(WebhookSignatureVerifier.SIGNATURE_HEADER, "t=1,v1=" + "cd".repeat(32))
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"id\":\"evt_dup\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.received").value(true))
                .andExpect(jsonPath("$.duplicate").value(true));
    }

    @Test
    void webhook_returns401OnForgedOrReplayedSignature() throws Exception {
        when(paymentService.handleWebhook(any(), any()))
                .thenThrow(AppException.unauthorized("INVALID_WEBHOOK_SIGNATURE", "Invalid webhook signature"));

        mockMvc.perform(post("/api/payments/webhook")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"id\":\"evt_forged\"}"))
                .andExpect(status().isUnauthorized())
                .andExpect(jsonPath("$.error.code").value("INVALID_WEBHOOK_SIGNATURE"))
                .andExpect(jsonPath("$.error.request_id").exists());
    }
}
