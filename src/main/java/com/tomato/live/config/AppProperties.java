package com.tomato.live.config;

import java.util.List;
import org.springframework.boot.context.properties.ConfigurationProperties;

@ConfigurationProperties(prefix = "app")
public record AppProperties(
        Jwt jwt,
        Eval eval,
        Payment payment,
        Ai ai,
        Dispatch dispatch,
        Location location,
        Tracking tracking,
        Surge surge,
        RateLimit rateLimit,
        Cors cors
) {
    public record Jwt(String secret, long ttlSeconds, String issuer) {}

    public record Eval(boolean enabled) {}

    public record Payment(String webhookSecret, long toleranceSeconds) {}

    public record Ai(String baseUrl, String apiKey, String model, int timeoutSeconds) {}

    public record Dispatch(
            boolean runWorkerInProcess,
            int offerTtlSeconds,
            List<Double> searchRadiiKm,
            long outboxIntervalMs,
            long expirySweepMs,
            long retryDelayMs
    ) {}

    public record Location(int offlineThresholdSeconds, long sweepIntervalMs, long flushIntervalMs) {}

    public record Tracking(long sseTimeoutMs, long heartbeatIntervalMs) {}

    public record Surge(boolean enabled, int windowMinutes, double maxMultiplier) {}

    public record RateLimit(
            boolean enabled,
            int locationPerMinute,
            int authPerMinute,
            int supportPerMinute,
            int ordersPerMinute,
            int defaultPerMinute
    ) {}

    public record Cors(List<String> allowedOrigins) {}
}
