package com.tomato.live.ratelimit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.tomato.live.auth.AuthenticatedUser;
import com.tomato.live.auth.UserRole;
import com.tomato.live.config.AppProperties;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.RedisScript;
import org.springframework.mock.web.MockFilterChain;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.context.SecurityContextHolder;

class RateLimitTest {

    private static AppProperties propsWithRateLimit(boolean enabled) {
        return new AppProperties(
                new AppProperties.Jwt("0123456789abcdef0123456789abcdef", 3600, "tomato-live"),
                new AppProperties.Eval(false),
                new AppProperties.Payment("whsec_test", 300),
                new AppProperties.Ai("https://api.groq.com/openai/v1", "", "llama-3.3-70b-versatile", 10),
                new AppProperties.Dispatch(true, 30, List.of(3.0, 6.0, 10.0), 500, 2000, 2000),
                new AppProperties.Location(60, 5000, 30000),
                new AppProperties.Tracking(300000, 15000),
                new AppProperties.Surge(true, 30, 2.5),
                new AppProperties.RateLimit(enabled, 120, 60, 30, 120, 300),
                new AppProperties.Cors(List.of("*"))
        );
    }

    @AfterEach
    void tearDown() {
        SecurityContextHolder.clearContext();
    }

    @Test
    void filter_bypassesHealthDocsEvalHooksAndWebhooks() throws Exception {
        RedisLuaRateLimiter limiter = mock(RedisLuaRateLimiter.class);
        RateLimitFilter filter = new RateLimitFilter(limiter, propsWithRateLimit(true), new ObjectMapper());

        for (String path : List.of("/health", "/ready", "/docs", "/openapi.json", "/api/eval/actors", "/api/payments/webhook")) {
            MockHttpServletRequest req = new MockHttpServletRequest("POST", path);
            MockHttpServletResponse res = new MockHttpServletResponse();
            filter.doFilter(req, res, new MockFilterChain());
            assertThat(res.getStatus()).isEqualTo(200);
        }
        verifyNoInteractions(limiter);
    }

    @Test
    void filter_keysAuthenticatedRidersByUserIdAndSetsHeaders() throws Exception {
        RedisLuaRateLimiter limiter = mock(RedisLuaRateLimiter.class);
        UUID userId = UUID.randomUUID();
        UUID riderId = UUID.randomUUID();
        AuthenticatedUser user = new AuthenticatedUser(userId, "r@test.local", UserRole.RIDER, riderId);
        SecurityContextHolder.getContext().setAuthentication(
                new UsernamePasswordAuthenticationToken(user, null, List.of())
        );

        when(limiter.check(eq("rl:location:u:" + userId), eq(120), eq(60_000L)))
                .thenReturn(new RedisLuaRateLimiter.RateLimitDecision(true, 120, 119, 1766415660L, 0L));

        RateLimitFilter filter = new RateLimitFilter(limiter, propsWithRateLimit(true), new ObjectMapper());
        MockHttpServletRequest req = new MockHttpServletRequest("POST", "/api/riders/" + riderId + "/location");
        req.setRemoteAddr("10.0.0.1");
        MockHttpServletResponse res = new MockHttpServletResponse();
        MockFilterChain chain = new MockFilterChain();

        filter.doFilter(req, res, chain);

        assertThat(res.getStatus()).isEqualTo(200);
        assertThat(res.getHeader("X-RateLimit-Limit")).isEqualTo("120");
        assertThat(res.getHeader("X-RateLimit-Remaining")).isEqualTo("119");
        assertThat(chain.getRequest()).isNotNull();
        verify(limiter).check("rl:location:u:" + userId, 120, 60_000L);
    }

    @Test
    void filter_returns429WithUnifiedErrorBodyWhenLimitExceeded() throws Exception {
        RedisLuaRateLimiter limiter = mock(RedisLuaRateLimiter.class);
        when(limiter.check(any(), anyInt(), anyLong()))
                .thenReturn(new RedisLuaRateLimiter.RateLimitDecision(false, 30, 0, 1766415660L, 42L));

        RateLimitFilter filter = new RateLimitFilter(limiter, propsWithRateLimit(true), new ObjectMapper());
        MockHttpServletRequest req = new MockHttpServletRequest("POST", "/api/support/ask");
        MockHttpServletResponse res = new MockHttpServletResponse();
        MockFilterChain chain = new MockFilterChain();

        filter.doFilter(req, res, chain);

        assertThat(res.getStatus()).isEqualTo(429);
        assertThat(res.getHeader("Retry-After")).isEqualTo("42");
        assertThat(res.getContentAsString()).contains("RATE_LIMIT_EXCEEDED").contains("\"tier\":\"support\"");
        assertThat(chain.getRequest()).isNull();
    }

    @SuppressWarnings("unchecked")
    @Test
    void luaRateLimiter_failsOpenWhenRedisThrows() {
        StringRedisTemplate redis = mock(StringRedisTemplate.class);
        when(redis.execute(any(RedisScript.class), any(List.class), any(), any(), any(), any()))
                .thenThrow(new RuntimeException("redis timeout"));

        RedisLuaRateLimiter limiter = new RedisLuaRateLimiter(
                redis, Clock.fixed(Instant.parse("2026-12-22T15:00:00Z"), ZoneOffset.UTC));
        RedisLuaRateLimiter.RateLimitDecision decision = limiter.check("rl:default:ip:1.2.3.4", 100, 60_000L);

        assertThat(decision.allowed()).isTrue();
        assertThat(decision.limit()).isEqualTo(100);
    }
}
