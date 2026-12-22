package com.tomato.live.support;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.tomato.live.auth.AuthenticatedUser;
import com.tomato.live.common.AppException;
import com.tomato.live.config.AppProperties;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

/**
 * Lightweight Groq OpenAI-compatible tool-calling client built on JDK {@link HttpClient}.
 * Enforces {@code temperature=0}, a strict no-hallucination system prompt, and executes
 * all requested read-only tools through {@link OrderSupportTools}.
 */
@Component
public class GroqToolClient {

    private static final Logger log = LoggerFactory.getLogger(GroqToolClient.class);
    private static final String DEFAULT_BASE_URL = "https://api.groq.com/openai/v1";
    private static final String DEFAULT_MODEL = "llama-3.3-70b-versatile";
    private static final int DEFAULT_TIMEOUT_SECONDS = 12;
    private static final int MAX_TOOL_ROUNDS = 4;

    private static final String SYSTEM_PROMPT = """
            You are Tomato Live's customer support assistant.
            STRICT GROUNDING RULES:
            1. Always call tools before stating any order status, payment status, ETA, rider location, or delay reason.
            2. Never invent, guess, or assume any status, timestamp, ETA, or reason not explicitly returned by a tool.
            3. Keep answers concise (2-4 sentences), clear, and cite the exact order status and delay reason if delayed.
            4. If a tool returns an error or missing data, state that fact plainly instead of speculating.
            """;

    private final String baseUrl;
    private final String apiKey;
    private final String model;
    private final Duration timeout;
    private final HttpClient httpClient;
    private final ObjectMapper objectMapper;

    public GroqToolClient(AppProperties properties, ObjectMapper objectMapper) {
        AppProperties.Ai ai = properties.ai();
        String configuredBase = (ai != null && ai.baseUrl() != null && !ai.baseUrl().isBlank())
                ? ai.baseUrl().trim()
                : DEFAULT_BASE_URL;
        this.baseUrl = configuredBase.endsWith("/")
                ? configuredBase.substring(0, configuredBase.length() - 1)
                : configuredBase;
        this.apiKey = (ai != null && ai.apiKey() != null) ? ai.apiKey().trim() : "";
        this.model = (ai != null && ai.model() != null && !ai.model().isBlank())
                ? ai.model().trim()
                : DEFAULT_MODEL;
        int timeoutSec = (ai != null && ai.timeoutSeconds() > 0) ? ai.timeoutSeconds() : DEFAULT_TIMEOUT_SECONDS;
        this.timeout = Duration.ofSeconds(timeoutSec);
        this.httpClient = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5)).build();
        this.objectMapper = objectMapper;
    }

    public boolean isConfigured() {
        return !apiKey.isEmpty();
    }

    public String getModel() {
        return model;
    }

    public GroqCompletion runWithTools(
            UUID resolvedOrderId,
            String question,
            AuthenticatedUser actor,
            OrderSupportTools tools
    ) throws Exception {
        List<Map<String, Object>> messages = new ArrayList<>();
        messages.add(Map.of("role", "system", "content", SYSTEM_PROMPT));
        String userPrompt = "Order ID: " + resolvedOrderId + "\nCustomer question: " + question;
        messages.add(Map.of("role", "user", "content", userPrompt));

        List<SupportDtos.ToolCallRecord> executedTools = new ArrayList<>();

        for (int round = 0; round < MAX_TOOL_ROUNDS; round++) {
            Map<String, Object> body = new LinkedHashMap<>();
            body.put("model", model);
            body.put("temperature", 0.0);
            body.put("messages", messages);
            body.put("tools", buildToolDefinitions());
            body.put("tool_choice", "auto");

            String responseJson = postChatCompletion(body);
            JsonNode root = objectMapper.readTree(responseJson);
            JsonNode choiceMessage = root.path("choices").path(0).path("message");
            if (choiceMessage.isMissingNode() || choiceMessage.isNull()) {
                throw new IllegalStateException("Groq returned empty choices payload");
            }

            JsonNode toolCalls = choiceMessage.path("tool_calls");
            if (!toolCalls.isArray() || toolCalls.isEmpty()) {
                String content = choiceMessage.path("content").asText("").trim();
                if (content.isEmpty()) {
                    throw new IllegalStateException("Groq returned empty assistant content");
                }
                return new GroqCompletion(content, executedTools);
            }

            // Echo the assistant tool_calls message back before appending each tool role response.
            Map<String, Object> assistantMsg = new LinkedHashMap<>();
            assistantMsg.put("role", "assistant");
            assistantMsg.put("content", choiceMessage.hasNonNull("content") ? choiceMessage.get("content").asText() : null);
            assistantMsg.put("tool_calls", objectMapper.convertValue(toolCalls, List.class));
            messages.add(assistantMsg);

            for (JsonNode call : toolCalls) {
                String callId = call.path("id").asText("call_" + executedTools.size());
                String toolName = call.path("function").path("name").asText("");
                String rawArgs = call.path("function").path("arguments").asText("{}");

                UUID targetOrderId = parseOrderIdArg(rawArgs, resolvedOrderId);
                Map<String, Object> toolArgs = Map.of("order_id", targetOrderId.toString());
                Map<String, Object> toolResult = executeSafely(tools, toolName, targetOrderId, actor);

                executedTools.add(new SupportDtos.ToolCallRecord(toolName, toolArgs, toolResult));
                messages.add(Map.of(
                        "role", "tool",
                        "tool_call_id", callId,
                        "content", objectMapper.writeValueAsString(toolResult)
                ));
            }
        }
        throw new IllegalStateException("Groq exceeded maximum tool call rounds (" + MAX_TOOL_ROUNDS + ")");
    }

    private Map<String, Object> executeSafely(
            OrderSupportTools tools,
            String toolName,
            UUID targetOrderId,
            AuthenticatedUser actor
    ) {
        try {
            return tools.executeTool(toolName, targetOrderId, actor);
        } catch (AppException ex) {
            log.debug("Tool {} returned controlled error {} for order {}", toolName, ex.getCode(), targetOrderId);
            return Map.of("error", ex.getCode(), "message", ex.getMessage());
        }
    }

    private UUID parseOrderIdArg(String rawArgs, UUID fallbackOrderId) {
        if (rawArgs == null || rawArgs.isBlank()) {
            return fallbackOrderId;
        }
        try {
            JsonNode argsNode = objectMapper.readTree(rawArgs);
            String candidate = argsNode.path("order_id").asText(null);
            if (candidate != null && !candidate.isBlank()) {
                return UUID.fromString(candidate.trim());
            }
        } catch (Exception ignored) {
            // Fall back to already-authorized resolved order ID.
        }
        return fallbackOrderId;
    }

    private String postChatCompletion(Map<String, Object> payload) throws Exception {
        String json = objectMapper.writeValueAsString(payload);
        HttpRequest request = HttpRequest.newBuilder()
                .uri(URI.create(baseUrl + "/chat/completions"))
                .timeout(timeout)
                .header("Authorization", "Bearer " + apiKey)
                .header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(json))
                .build();

        HttpResponse<String> response = httpClient.send(request, HttpResponse.BodyHandlers.ofString());
        if (response.statusCode() < 200 || response.statusCode() >= 300) {
            throw new IllegalStateException("Groq API returned HTTP " + response.statusCode());
        }
        return response.body();
    }

    static List<Map<String, Object>> buildToolDefinitions() {
        return List.of(
                toolDef(OrderSupportTools.TOOL_GET_ORDER_STATUS,
                        "Fetch the authoritative order status, payment status, total, rider assignment, and timestamps."),
                toolDef(OrderSupportTools.TOOL_GET_ORDER_TIMELINE,
                        "Fetch the chronological order status event log and dispatch offer timeout/rejection counts."),
                toolDef(OrderSupportTools.TOOL_GET_RIDER_ETA,
                        "Fetch the current live ETA in seconds, remaining distance in km, and rider online location."),
                toolDef(OrderSupportTools.TOOL_CLASSIFY_DELAY,
                        "Classify the root delay reason(s) using real order timestamps, offer history, and rider status.")
        );
    }

    private static Map<String, Object> toolDef(String name, String description) {
        return Map.of(
                "type", "function",
                "function", Map.of(
                        "name", name,
                        "description", description,
                        "parameters", Map.of(
                                "type", "object",
                                "properties", Map.of(
                                        "order_id", Map.of(
                                                "type", "string",
                                                "description", "UUID of the order to inspect"
                                        )
                                ),
                                "required", List.of("order_id")
                        )
                )
        );
    }

    public record GroqCompletion(String answer, List<SupportDtos.ToolCallRecord> toolCalls) {}
}
