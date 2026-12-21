package com.tomato.live.common;

import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.annotation.JsonProperty;
import java.util.Map;

/**
 * Single consistent error response envelope returned by every API endpoint.
 */
public record ApiError(ErrorBody error) {

    @JsonInclude(JsonInclude.Include.NON_EMPTY)
    public record ErrorBody(
            String code,
            String message,
            Map<String, Object> details,
            @JsonProperty("request_id") String requestId
    ) {}

    public static ApiError of(String code, String message, Map<String, Object> details, String requestId) {
        Map<String, Object> safeDetails = (details == null || details.isEmpty()) ? Map.of() : details;
        return new ApiError(new ErrorBody(code, message, safeDetails, requestId));
    }

    public static ApiError of(String code, String message, String requestId) {
        return of(code, message, Map.of(), requestId);
    }
}
