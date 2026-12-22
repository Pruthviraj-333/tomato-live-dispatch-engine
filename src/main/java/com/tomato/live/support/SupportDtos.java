package com.tomato.live.support;

import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.annotation.JsonProperty;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Size;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.UUID;

public final class SupportDtos {

    private SupportDtos() {}

    public record AskRequest(
            @JsonProperty("order_id") UUID orderId,
            @NotBlank @Size(max = 1000) String question
    ) {}

    public record ToolCallRecord(
            String tool,
            Map<String, Object> arguments,
            Map<String, Object> result
    ) {}

    @JsonInclude(JsonInclude.Include.NON_NULL)
    public record AskResponse(
            String answer,
            @JsonProperty("order_id") UUID orderId,
            String status,
            @JsonProperty("eta_seconds") Integer etaSeconds,
            @JsonProperty("delay_reason") String delayReason,
            @JsonProperty("delay_reasons") List<String> delayReasons,
            String provider,
            String model,
            @JsonProperty("tool_calls") List<ToolCallRecord> toolCalls
    ) {}

    public record OrderDelayItem(
            @JsonProperty("order_id") UUID orderId,
            String status,
            @JsonProperty("primary_reason") String primaryReason,
            List<String> reasons,
            @JsonProperty("delay_minutes") long delayMinutes,
            String summary,
            @JsonProperty("placed_at") Instant placedAt
    ) {}

    public record OpsDelaysResponse(
            @JsonProperty("analyzed_orders") int analyzedOrders,
            @JsonProperty("delayed_orders") int delayedOrders,
            @JsonProperty("counts_by_reason") Map<String, Long> countsByReason,
            List<OrderDelayItem> orders
    ) {}
}
