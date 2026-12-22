package com.tomato.live.payment;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.tomato.live.common.AppException;
import com.tomato.live.location.RedisGeoStore;
import com.tomato.live.order.OrderStatus;
import com.tomato.live.order.PaymentStatus;
import java.math.BigDecimal;
import java.time.Clock;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.UUID;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * Processes verified payment provider webhooks idempotently:
 *   - Deduplicates event IDs via {@code webhook_events} primary key inside the order-lock transaction
 *   - Advances {@code PLACED -> ACCEPTED} strictly after {@code payment.succeeded}
 *   - Never resurrects cancelled orders or regresses orders past {@code ACCEPTED}
 */
@Service
public class PaymentService {

    private static final Logger log = LoggerFactory.getLogger(PaymentService.class);
    public static final String EVENT_PAYMENT_SUCCEEDED = "payment.succeeded";
    public static final String EVENT_PAYMENT_FAILED = "payment.failed";

    private final WebhookSignatureVerifier signatureVerifier;
    private final JdbcClient jdbc;
    private final TransactionTemplate txTemplate;
    private final ObjectMapper objectMapper;
    private final ObjectProvider<RedisGeoStore> geoStoreProvider;
    private final Clock clock;

    public PaymentService(
            WebhookSignatureVerifier signatureVerifier,
            JdbcClient jdbc,
            TransactionTemplate txTemplate,
            ObjectMapper objectMapper,
            ObjectProvider<RedisGeoStore> geoStoreProvider,
            Clock clock
    ) {
        this.signatureVerifier = signatureVerifier;
        this.jdbc = jdbc;
        this.txTemplate = txTemplate;
        this.objectMapper = objectMapper;
        this.geoStoreProvider = geoStoreProvider;
        this.clock = clock;
    }

    public PaymentDtos.WebhookResponse handleWebhook(String signatureHeader, byte[] rawBody) {
        // Always verify raw bytes and timestamp window BEFORE parsing JSON.
        signatureVerifier.verify(signatureHeader, rawBody);

        PaymentDtos.WebhookEventPayload event = parseAndValidatePayload(rawBody);
        String eventId = event.id().trim();
        String eventType = event.type().trim();

        if (!EVENT_PAYMENT_SUCCEEDED.equals(eventType) && !EVENT_PAYMENT_FAILED.equals(eventType)) {
            return handleUnsupportedEvent(eventId, eventType, event.data());
        }

        if (event.data() == null || event.data().orderId() == null) {
            throw AppException.badRequest("INVALID_WEBHOOK_PAYLOAD", "Webhook data.order_id is required");
        }
        BigDecimal webhookAmount = event.data().amount();
        if (webhookAmount != null && webhookAmount.signum() < 0) {
            throw AppException.badRequest("INVALID_WEBHOOK_PAYLOAD", "Webhook data.amount must be non-negative");
        }

        UUID orderId = event.data().orderId();
        return txTemplate.execute(txStatus -> processPaymentEventTx(eventId, eventType, orderId, webhookAmount));
    }

    private PaymentDtos.WebhookResponse processPaymentEventTx(
            String eventId,
            String eventType,
            UUID orderId,
            BigDecimal webhookAmount
    ) {
        // Lock the order row first to avoid foreign-key races and serialize concurrent duplicate deliveries.
        OrderLockRow order = jdbc.sql("""
                SELECT id, status, payment_status, total, assigned_rider_id
                FROM orders
                WHERE id = :orderId
                FOR UPDATE
                """)
                .param("orderId", orderId)
                .query((rs, rowNum) -> new OrderLockRow(
                        rs.getObject("id", UUID.class),
                        OrderStatus.valueOf(rs.getString("status")),
                        PaymentStatus.valueOf(rs.getString("payment_status")),
                        rs.getBigDecimal("total"),
                        rs.getObject("assigned_rider_id", UUID.class)
                ))
                .optional()
                .orElseThrow(() -> AppException.notFound("ORDER_NOT_FOUND", "Order referenced by webhook not found"));

        int inserted = jdbc.sql("""
                INSERT INTO webhook_events (event_id, event_type, order_id)
                VALUES (:eventId, :eventType, :orderId)
                ON CONFLICT (event_id) DO NOTHING
                """)
                .param("eventId", eventId)
                .param("eventType", eventType)
                .param("orderId", orderId)
                .update();

        if (inserted == 0) {
            log.info("Ignoring duplicate payment webhook event_id={} order_id={}", eventId, orderId);
            return new PaymentDtos.WebhookResponse(
                    true, true, null, eventId, orderId, order.status().name(), order.paymentStatus().name()
            );
        }

        if (EVENT_PAYMENT_SUCCEEDED.equals(eventType)) {
            return applyPaymentSucceeded(eventId, order, webhookAmount);
        }
        return applyPaymentFailed(eventId, order, webhookAmount);
    }

    private PaymentDtos.WebhookResponse applyPaymentSucceeded(
            String eventId,
            OrderLockRow order,
            BigDecimal webhookAmount
    ) {
        boolean amountMatches = webhookAmount == null || webhookAmount.compareTo(order.total()) == 0;
        if (!amountMatches) {
            log.warn("Payment webhook amount mismatch for order {}: webhook={} order_total={}",
                    order.id(), webhookAmount, order.total());
        }

        Map<String, Object> metadata = new LinkedHashMap<>();
        metadata.put("event_id", eventId);
        metadata.put("event_type", EVENT_PAYMENT_SUCCEEDED);
        metadata.put("order_total", order.total().toPlainString());
        if (webhookAmount != null) {
            metadata.put("webhook_amount", webhookAmount.toPlainString());
            metadata.put("amount_matches", amountMatches);
        }

        if (order.status() == OrderStatus.PLACED) {
            jdbc.sql("""
                    UPDATE orders
                    SET payment_status = 'PAID',
                        status = 'ACCEPTED',
                        accepted_at = NOW(),
                        updated_at = NOW()
                    WHERE id = :id
                    """)
                    .param("id", order.id())
                    .update();

            insertEvent(order.id(), OrderStatus.PLACED, OrderStatus.ACCEPTED,
                    "Payment verified; order accepted", metadata);
            publishStatusAfterCommit(order.id(), OrderStatus.ACCEPTED, order.assignedRiderId());

            return new PaymentDtos.WebhookResponse(
                    true, false, null, eventId, order.id(),
                    OrderStatus.ACCEPTED.name(), PaymentStatus.PAID.name()
            );
        }

        if (order.status() == OrderStatus.CANCELLED) {
            jdbc.sql("""
                    UPDATE orders
                    SET payment_status = 'REFUNDED',
                        updated_at = NOW()
                    WHERE id = :id
                    """)
                    .param("id", order.id())
                    .update();

            insertEvent(order.id(), OrderStatus.CANCELLED, OrderStatus.CANCELLED,
                    "Payment succeeded after cancellation; marked REFUNDED", metadata);

            return new PaymentDtos.WebhookResponse(
                    true, false, null, eventId, order.id(),
                    OrderStatus.CANCELLED.name(), PaymentStatus.REFUNDED.name()
            );
        }

        if (order.paymentStatus() != PaymentStatus.PAID) {
            jdbc.sql("""
                    UPDATE orders
                    SET payment_status = 'PAID',
                        updated_at = NOW()
                    WHERE id = :id
                    """)
                    .param("id", order.id())
                    .update();
        }
        insertEvent(order.id(), order.status(), order.status(),
                "Payment verified for already-progressed order", metadata);

        return new PaymentDtos.WebhookResponse(
                true, false, null, eventId, order.id(),
                order.status().name(), PaymentStatus.PAID.name()
        );
    }

    private PaymentDtos.WebhookResponse applyPaymentFailed(
            String eventId,
            OrderLockRow order,
            BigDecimal webhookAmount
    ) {
        Map<String, Object> metadata = new LinkedHashMap<>();
        metadata.put("event_id", eventId);
        metadata.put("event_type", EVENT_PAYMENT_FAILED);
        if (webhookAmount != null) {
            metadata.put("webhook_amount", webhookAmount.toPlainString());
        }

        PaymentStatus nextPayment = order.paymentStatus();
        if (order.status() == OrderStatus.PLACED && order.paymentStatus() == PaymentStatus.PENDING) {
            nextPayment = PaymentStatus.FAILED;
            jdbc.sql("""
                    UPDATE orders
                    SET payment_status = 'FAILED',
                        updated_at = NOW()
                    WHERE id = :id
                    """)
                    .param("id", order.id())
                    .update();
        }

        insertEvent(order.id(), order.status(), order.status(), "Payment failed webhook received", metadata);

        return new PaymentDtos.WebhookResponse(
                true, false, null, eventId, order.id(), order.status().name(), nextPayment.name()
        );
    }

    private PaymentDtos.WebhookResponse handleUnsupportedEvent(
            String eventId,
            String eventType,
            PaymentDtos.WebhookEventData data
    ) {
        UUID orderId = data != null ? data.orderId() : null;
        int inserted = jdbc.sql("""
                INSERT INTO webhook_events (event_id, event_type, order_id)
                VALUES (:eventId, :eventType, NULL)
                ON CONFLICT (event_id) DO NOTHING
                """)
                .param("eventId", eventId)
                .param("eventType", eventType)
                .update();

        return new PaymentDtos.WebhookResponse(
                true, inserted == 0, true, eventId, orderId, null, null
        );
    }

    PaymentDtos.WebhookEventPayload parseAndValidatePayload(byte[] rawBody) {
        if (rawBody == null || rawBody.length == 0) {
            throw AppException.badRequest("INVALID_WEBHOOK_PAYLOAD", "Webhook body must not be empty");
        }
        PaymentDtos.WebhookEventPayload payload;
        try {
            payload = objectMapper.readValue(rawBody, PaymentDtos.WebhookEventPayload.class);
        } catch (Exception ex) {
            throw AppException.badRequest("INVALID_WEBHOOK_PAYLOAD", "Webhook body is malformed JSON");
        }
        if (payload == null || payload.id() == null || payload.id().isBlank() || payload.id().trim().length() > 255) {
            throw AppException.badRequest("INVALID_WEBHOOK_PAYLOAD", "Webhook id is required (max 255 chars)");
        }
        if (payload.type() == null || payload.type().isBlank() || payload.type().trim().length() > 100) {
            throw AppException.badRequest("INVALID_WEBHOOK_PAYLOAD", "Webhook type is required");
        }
        return payload;
    }

    private void insertEvent(
            UUID orderId,
            OrderStatus fromStatus,
            OrderStatus toStatus,
            String note,
            Map<String, Object> metadata
    ) {
        jdbc.sql("""
                INSERT INTO order_events (order_id, from_status, to_status, actor_id, actor_role, note, metadata)
                VALUES (:orderId, :fromStatus, :toStatus, NULL, 'payment_webhook', :note, CAST(:metadata AS jsonb))
                """)
                .param("orderId", orderId)
                .param("fromStatus", fromStatus.name())
                .param("toStatus", toStatus.name())
                .param("note", note)
                .param("metadata", writeJson(metadata))
                .update();
    }

    private void publishStatusAfterCommit(UUID orderId, OrderStatus status, UUID riderId) {
        RedisGeoStore geoStore = geoStoreProvider.getIfAvailable();
        if (geoStore == null) {
            return;
        }
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("type", "status");
        payload.put("order_id", orderId.toString());
        payload.put("status", status.name());
        if (riderId != null) {
            payload.put("rider_id", riderId.toString());
        }
        payload.put("timestamp", clock.instant().toString());
        String json = writeJson(payload);

        Runnable publish = () -> {
            try {
                geoStore.publishOrderEvent(orderId, json);
            } catch (Exception ex) {
                log.warn("Failed to publish payment-triggered status event for order {}", orderId, ex);
            }
        };
        if (TransactionSynchronizationManager.isSynchronizationActive()) {
            TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
                @Override
                public void afterCommit() {
                    publish.run();
                }
            });
        } else {
            publish.run();
        }
    }

    private String writeJson(Object value) {
        try {
            return objectMapper.writeValueAsString(value);
        } catch (JsonProcessingException ex) {
            throw new IllegalStateException("Failed to serialize JSON", ex);
        }
    }

    private record OrderLockRow(
            UUID id,
            OrderStatus status,
            PaymentStatus paymentStatus,
            BigDecimal total,
            UUID assignedRiderId
    ) {}
}
