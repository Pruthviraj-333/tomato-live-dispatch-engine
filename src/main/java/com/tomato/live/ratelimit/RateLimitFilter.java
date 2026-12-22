package com.tomato.live.ratelimit;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.tomato.live.auth.AuthenticatedUser;
import com.tomato.live.common.ApiError;
import com.tomato.live.common.RequestIdFilter;
import com.tomato.live.config.AppProperties;
import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.io.IOException;
import java.util.Map;
import java.util.regex.Pattern;
import org.springframework.http.MediaType;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.web.filter.OncePerRequestFilter;

/**
 * Per-tier sliding-window rate-limit filter registered after {@code JwtAuthFilter}.
 * Keys authenticated traffic by {@code user_id} so 100+ simulated riders behind one IP
 * never starve each other, while bypassing health checks, docs, eval hooks, and webhooks.
 */
public class RateLimitFilter extends OncePerRequestFilter {

    private static final long WINDOW_MS = 60_000L;
    private static final Pattern LOCATION_PING_PATH = Pattern.compile("^/api/riders/[^/]+/location$");

    private final RedisLuaRateLimiter limiter;
    private final AppProperties.RateLimit config;
    private final ObjectMapper objectMapper;

    public RateLimitFilter(RedisLuaRateLimiter limiter, AppProperties properties, ObjectMapper objectMapper) {
        this.limiter = limiter;
        this.config = properties.rateLimit();
        this.objectMapper = objectMapper;
    }

    @Override
    protected void doFilterInternal(
            HttpServletRequest request,
            HttpServletResponse response,
            FilterChain filterChain
    ) throws ServletException, IOException {
        if (limiter == null || config == null || !config.enabled() || shouldBypass(request)) {
            filterChain.doFilter(request, response);
            return;
        }

        Tier tier = classifyTier(request);
        String subject = resolveSubjectKey(request);
        String redisKey = "rl:" + tier.name() + ":" + subject;

        RedisLuaRateLimiter.RateLimitDecision decision = limiter.check(redisKey, tier.limitPerMinute(), WINDOW_MS);
        response.setHeader("X-RateLimit-Limit", Integer.toString(decision.limit()));
        response.setHeader("X-RateLimit-Remaining", Long.toString(decision.remaining()));
        response.setHeader("X-RateLimit-Reset", Long.toString(decision.resetEpochSeconds()));

        if (!decision.allowed()) {
            response.setStatus(429);
            response.setHeader("Retry-After", Long.toString(decision.retryAfterSeconds()));
            response.setContentType(MediaType.APPLICATION_JSON_VALUE);
            ApiError error = ApiError.of(
                    "RATE_LIMIT_EXCEEDED",
                    "Too many requests for tier '" + tier.name() + "'; please slow down",
                    Map.of("tier", tier.name(), "retry_after_seconds", decision.retryAfterSeconds()),
                    RequestIdFilter.currentRequestId()
            );
            objectMapper.writeValue(response.getWriter(), error);
            return;
        }

        filterChain.doFilter(request, response);
    }

    boolean shouldBypass(HttpServletRequest request) {
        if ("OPTIONS".equalsIgnoreCase(request.getMethod())) {
            return true;
        }
        String path = request.getRequestURI();
        return path.equals("/health")
                || path.equals("/ready")
                || path.startsWith("/actuator")
                || path.startsWith("/docs")
                || path.startsWith("/swagger-ui")
                || path.startsWith("/openapi.json")
                || path.equals("/favicon.ico")
                || path.equals("/api/eval/actors")
                || path.equals("/api/payments/webhook");
    }

    Tier classifyTier(HttpServletRequest request) {
        String method = request.getMethod();
        String path = request.getRequestURI();
        if ("POST".equalsIgnoreCase(method) && LOCATION_PING_PATH.matcher(path).matches()) {
            return new Tier("location", Math.max(1, config.locationPerMinute()));
        }
        if ("POST".equalsIgnoreCase(method) && (path.equals("/api/auth/login") || path.equals("/api/auth/register"))) {
            return new Tier("auth", Math.max(1, config.authPerMinute()));
        }
        if ("POST".equalsIgnoreCase(method) && path.equals("/api/support/ask")) {
            return new Tier("support", Math.max(1, config.supportPerMinute()));
        }
        if ("POST".equalsIgnoreCase(method) && path.equals("/api/orders")) {
            return new Tier("orders", Math.max(1, config.ordersPerMinute()));
        }
        return new Tier("default", Math.max(1, config.defaultPerMinute()));
    }

    String resolveSubjectKey(HttpServletRequest request) {
        Authentication auth = SecurityContextHolder.getContext().getAuthentication();
        if (auth != null && auth.getPrincipal() instanceof AuthenticatedUser user) {
            return "u:" + user.userId();
        }
        String forwarded = request.getHeader("X-Forwarded-For");
        if (forwarded != null && !forwarded.isBlank()) {
            return "ip:" + forwarded.split(",")[0].trim();
        }
        String remoteAddr = request.getRemoteAddr();
        return "ip:" + (remoteAddr != null ? remoteAddr : "unknown");
    }

    record Tier(String name, int limitPerMinute) {}
}
