package com.tomato.live.payment;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.annotation.JsonProperty;
import java.math.BigDecimal;
import java.util.UUID;

public final class PaymentDtos {

    private PaymentDtos() {}

    @JsonIgnoreProperties(ignoreUnknown = true)
    public record WebhookEventPayload(
            String id,
            String type,
            WebhookEventData data
    ) {}

    @JsonIgnoreProperties(ignoreUnknown = true)
    public record WebhookEventData(
            @JsonProperty("order_id") UUID orderId,
            BigDecimal amount
    ) {}

    @JsonInclude(JsonInclude.Include.NON_NULL)
    public record WebhookResponse(
            boolean received,
            boolean duplicate,
            Boolean ignored,
            @JsonProperty("event_id") String eventId,
            @JsonProperty("order_id") UUID orderId,
            @JsonProperty("order_status") String orderStatus,
            @JsonProperty("payment_status") String paymentStatus
    ) {}
}
