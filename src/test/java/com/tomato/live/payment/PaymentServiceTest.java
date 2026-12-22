package com.tomato.live.payment;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verifyNoInteractions;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.tomato.live.common.AppException;
import com.tomato.live.location.RedisGeoStore;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.transaction.support.TransactionTemplate;

class PaymentServiceTest {

    @SuppressWarnings("unchecked")
    private PaymentService serviceWith(WebhookSignatureVerifier verifier, JdbcClient jdbc) {
        ObjectProvider<RedisGeoStore> geoProvider = mock(ObjectProvider.class);
        return new PaymentService(
                verifier,
                jdbc,
                mock(TransactionTemplate.class),
                new ObjectMapper(),
                geoProvider,
                Clock.fixed(Instant.parse("2026-12-22T14:00:00Z"), ZoneOffset.UTC)
        );
    }

    @Test
    void handleWebhook_verifiesSignatureBeforeTouchingJsonOrDatabase() {
        WebhookSignatureVerifier verifier = mock(WebhookSignatureVerifier.class);
        JdbcClient jdbc = mock(JdbcClient.class);
        doThrow(AppException.unauthorized("INVALID_WEBHOOK_SIGNATURE", "bad sig"))
                .when(verifier).verify(any(), any());

        PaymentService service = serviceWith(verifier, jdbc);
        assertThatThrownBy(() -> service.handleWebhook("bad", "not-json".getBytes(StandardCharsets.UTF_8)))
                .isInstanceOf(AppException.class)
                .extracting("code").isEqualTo("INVALID_WEBHOOK_SIGNATURE");

        verifyNoInteractions(jdbc);
    }

    @Test
    void handleWebhook_rejectsMissingOrderIdAndNegativeAmountAfterSignatureCheck() {
        WebhookSignatureVerifier verifier = mock(WebhookSignatureVerifier.class);
        JdbcClient jdbc = mock(JdbcClient.class);
        PaymentService service = serviceWith(verifier, jdbc);

        byte[] missingOrderId = "{\"id\":\"evt_1\",\"type\":\"payment.succeeded\",\"data\":{\"amount\":100}}"
                .getBytes(StandardCharsets.UTF_8);
        assertThatThrownBy(() -> service.handleWebhook("sig", missingOrderId))
                .isInstanceOf(AppException.class)
                .extracting("code").isEqualTo("INVALID_WEBHOOK_PAYLOAD");

        byte[] negativeAmount = ("{\"id\":\"evt_2\",\"type\":\"payment.succeeded\",\"data\":{\"order_id\":\""
                + UUID.randomUUID() + "\",\"amount\":-5}}").getBytes(StandardCharsets.UTF_8);
        assertThatThrownBy(() -> service.handleWebhook("sig", negativeAmount))
                .isInstanceOf(AppException.class)
                .extracting("code").isEqualTo("INVALID_WEBHOOK_PAYLOAD");

        verifyNoInteractions(jdbc);
    }

    @Test
    void parseAndValidatePayload_rejectsEmptyMalformedAndMissingFields() {
        PaymentService service = serviceWith(mock(WebhookSignatureVerifier.class), mock(JdbcClient.class));

        assertThatThrownBy(() -> service.parseAndValidatePayload(new byte[0]))
                .isInstanceOf(AppException.class)
                .extracting("code").isEqualTo("INVALID_WEBHOOK_PAYLOAD");

        assertThatThrownBy(() -> service.parseAndValidatePayload("{bad".getBytes(StandardCharsets.UTF_8)))
                .isInstanceOf(AppException.class)
                .extracting("code").isEqualTo("INVALID_WEBHOOK_PAYLOAD");

        assertThatThrownBy(() -> service.parseAndValidatePayload("{\"type\":\"payment.succeeded\"}".getBytes(StandardCharsets.UTF_8)))
                .isInstanceOf(AppException.class)
                .extracting("code").isEqualTo("INVALID_WEBHOOK_PAYLOAD");

        PaymentDtos.WebhookEventPayload valid = service.parseAndValidatePayload(
                "{\"id\":\"evt_ok\",\"type\":\"payment.succeeded\",\"data\":{\"order_id\":\"11111111-1111-1111-1111-111111111111\",\"amount\":250.50}}"
                        .getBytes(StandardCharsets.UTF_8)
        );
        assertThat(valid.id()).isEqualTo("evt_ok");
        assertThat(valid.type()).isEqualTo("payment.succeeded");
        assertThat(valid.data().amount()).isEqualByComparingTo("250.50");
    }
}
