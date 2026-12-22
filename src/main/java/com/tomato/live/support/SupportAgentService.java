package com.tomato.live.support;

import com.tomato.live.auth.AuthenticatedUser;
import com.tomato.live.common.AppException;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;

/**
 * Orchestrates grounded order-support Q&amp;A.
 * Uses Groq tool-calling when configured and available, and transparently falls back to a
 * deterministic template built from the exact same read-only tool calls if Groq is unconfigured,
 * rate-limited, times out, or returns an ungrounded response without calling tools.
 */
@Service
public class SupportAgentService {

    private static final Logger log = LoggerFactory.getLogger(SupportAgentService.class);
    private static final Pattern UUID_PATTERN = Pattern.compile(
            "[0-9a-fA-F]{8}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{12}"
    );

    private final OrderSupportTools tools;
    private final GroqToolClient groqClient;

    public SupportAgentService(OrderSupportTools tools, GroqToolClient groqClient) {
        this.tools = tools;
        this.groqClient = groqClient;
    }

    public SupportDtos.AskResponse ask(SupportDtos.AskRequest request, AuthenticatedUser actor) {
        Optional<UUID> resolvedId = resolveOrderId(request, actor);
        if (resolvedId.isEmpty()) {
            return new SupportDtos.AskResponse(
                    "Please provide an order_id (no recent order was found for your account), so I can check live data.",
                    null, null, null, null, List.of(), "deterministic_fallback", "none", List.of()
            );
        }

        UUID orderId = resolvedId.get();
        // Verify access up front so unauthorized callers always receive 403/404 immediately.
        Map<String, Object> statusResult = tools.getOrderStatus(orderId, actor);

        if (groqClient.isConfigured()) {
            try {
                GroqToolClient.GroqCompletion completion =
                        groqClient.runWithTools(orderId, request.question().trim(), actor, tools);
                if (!completion.toolCalls().isEmpty()) {
                    // Always populate structured fields directly from authoritative tool outputs.
                    Map<String, Object> etaResult = tools.getRiderEta(orderId, actor);
                    Map<String, Object> delayResult = tools.classifyDelayReason(orderId, actor);
                    return buildResponse(
                            completion.answer(),
                            orderId,
                            statusResult,
                            etaResult,
                            delayResult,
                            "groq",
                            groqClient.getModel(),
                            completion.toolCalls()
                    );
                }
                log.warn("Groq answered without executing any tool calls; switching to deterministic fallback");
            } catch (Exception ex) {
                log.warn("Groq tool-calling failed for order {}; falling back to deterministic answer: {}",
                        orderId, ex.getMessage());
            }
        }

        return buildDeterministicResponse(orderId, request.question(), actor, statusResult);
    }

    public SupportDtos.OpsDelaysResponse getOpsDelays(int limit) {
        return tools.analyzeRecentDelays(limit);
    }

    private SupportDtos.AskResponse buildDeterministicResponse(
            UUID orderId,
            String question,
            AuthenticatedUser actor,
            Map<String, Object> statusResult
    ) {
        Map<String, Object> args = Map.of("order_id", orderId.toString());
        Map<String, Object> timelineResult = tools.getOrderTimeline(orderId, actor);
        Map<String, Object> etaResult = tools.getRiderEta(orderId, actor);
        Map<String, Object> delayResult = tools.classifyDelayReason(orderId, actor);

        List<SupportDtos.ToolCallRecord> records = List.of(
                new SupportDtos.ToolCallRecord(OrderSupportTools.TOOL_GET_ORDER_STATUS, args, statusResult),
                new SupportDtos.ToolCallRecord(OrderSupportTools.TOOL_GET_ORDER_TIMELINE, args, timelineResult),
                new SupportDtos.ToolCallRecord(OrderSupportTools.TOOL_GET_RIDER_ETA, args, etaResult),
                new SupportDtos.ToolCallRecord(OrderSupportTools.TOOL_CLASSIFY_DELAY, args, delayResult)
        );

        String answer = formatGroundedAnswer(orderId, statusResult, etaResult, delayResult, question);
        return buildResponse(
                answer, orderId, statusResult, etaResult, delayResult,
                "deterministic_fallback", "rule-based-v1", records
        );
    }

    private SupportDtos.AskResponse buildResponse(
            String answer,
            UUID orderId,
            Map<String, Object> statusResult,
            Map<String, Object> etaResult,
            Map<String, Object> delayResult,
            String provider,
            String model,
            List<SupportDtos.ToolCallRecord> toolCalls
    ) {
        String status = asString(statusResult.get("status"));
        Integer etaSeconds = etaResult.get("eta_seconds") instanceof Number n ? n.intValue() : null;
        String primaryDelay = asString(delayResult.get("primary_reason"));
        List<String> reasons = extractStringList(delayResult.get("reasons"));

        return new SupportDtos.AskResponse(
                answer, orderId, status, etaSeconds, primaryDelay, reasons, provider, model, toolCalls
        );
    }

    static String formatGroundedAnswer(
            UUID orderId,
            Map<String, Object> statusResult,
            Map<String, Object> etaResult,
            Map<String, Object> delayResult,
            String question
    ) {
        String status = asString(statusResult.get("status"));
        String paymentStatus = asString(statusResult.get("payment_status"));
        String primaryDelay = asString(delayResult.get("primary_reason"));
        String delaySummary = asString(delayResult.get("summary"));
        Integer etaSeconds = etaResult.get("eta_seconds") instanceof Number n ? n.intValue() : null;
        Double remainingKm = etaResult.get("remaining_km") instanceof Number n ? n.doubleValue() : null;
        boolean riderAssigned = Boolean.TRUE.equals(etaResult.get("rider_assigned"));

        StringBuilder sb = new StringBuilder();
        sb.append("Order ").append(orderId)
                .append(" is currently ").append(status)
                .append(" (payment: ").append(paymentStatus).append(").");

        if (riderAssigned) {
            sb.append(" A rider is assigned.");
        }
        if (etaSeconds != null && etaSeconds > 0) {
            int etaMinutes = Math.max(1, (int) Math.ceil(etaSeconds / 60.0));
            sb.append(" Estimated arrival is about ").append(etaMinutes).append(" min");
            if (remainingKm != null && remainingKm > 0) {
                sb.append(" (").append(String.format("%.2f", remainingKm)).append(" km remaining)");
            }
            sb.append(".");
        } else if ("DELIVERED".equals(status)) {
            sb.append(" It has already been delivered.");
        }

        if (DelayClassifier.isDelayedReason(primaryDelay)) {
            sb.append(" Delay reason: ").append(primaryDelay);
            if (delaySummary != null && !delaySummary.isBlank()) {
                sb.append(" — ").append(delaySummary);
            } else {
                sb.append(".");
            }
        } else if (question != null && question.toLowerCase().contains("late")) {
            sb.append(" Status check: ").append(delaySummary != null ? delaySummary : "Order is progressing on schedule.");
        }

        return sb.toString();
    }

    private Optional<UUID> resolveOrderId(SupportDtos.AskRequest request, AuthenticatedUser actor) {
        if (request.orderId() != null) {
            return Optional.of(request.orderId());
        }
        Matcher matcher = UUID_PATTERN.matcher(request.question());
        if (matcher.find()) {
            try {
                return Optional.of(UUID.fromString(matcher.group()));
            } catch (IllegalArgumentException ignored) {
                throw AppException.badRequest("INVALID_ORDER_ID", "Order ID in question is invalid");
            }
        }
        return tools.findLatestCustomerOrderId(actor);
    }

    private static String asString(Object value) {
        return value != null ? String.valueOf(value) : null;
    }

    private static List<String> extractStringList(Object value) {
        if (!(value instanceof List<?> raw)) {
            return List.of();
        }
        List<String> out = new ArrayList<>(raw.size());
        for (Object item : raw) {
            if (item != null) {
                out.add(String.valueOf(item));
            }
        }
        return out;
    }
}
