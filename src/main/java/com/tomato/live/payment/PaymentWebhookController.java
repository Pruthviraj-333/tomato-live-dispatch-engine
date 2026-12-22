package com.tomato.live.payment;

import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.Parameter;
import io.swagger.v3.oas.annotations.tags.Tag;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequestMapping("/api/payments")
@Tag(name = "Payments", description = "Signed payment provider webhooks with replay protection and idempotency")
public class PaymentWebhookController {

    private final PaymentService paymentService;

    public PaymentWebhookController(PaymentService paymentService) {
        this.paymentService = paymentService;
    }

    @PostMapping("/webhook")
    @Operation(summary = "Receive and verify HMAC-SHA256 signed payment webhook events")
    public PaymentDtos.WebhookResponse handleWebhook(
            @Parameter(description = "HMAC signature header: t=<unix>,v1=<hex HMAC-SHA256(secret, '<t>.<raw body>')>")
            @RequestHeader(value = WebhookSignatureVerifier.SIGNATURE_HEADER, required = false) String signatureHeader,
            @RequestBody(required = false) byte[] rawBody
    ) {
        return paymentService.handleWebhook(signatureHeader, rawBody);
    }
}
