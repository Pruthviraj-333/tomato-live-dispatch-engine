package com.tomato.live.auth;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.tomato.live.common.AppException;
import com.tomato.live.config.AppProperties;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.Test;

class JwtServiceTest {

    private JwtService serviceWith(String secret, long ttlSeconds) {
        AppProperties props = new AppProperties(
                new AppProperties.Jwt(secret, ttlSeconds, "tomato-live"),
                new AppProperties.Eval(false),
                new AppProperties.Payment("whsec_test", 300),
                new AppProperties.Ai("https://api.groq.com/openai/v1", "", "llama-3.3-70b-versatile", 10),
                new AppProperties.Dispatch(true, 30, List.of(3.0, 6.0, 10.0), 500, 2000, 2000),
                new AppProperties.Location(60, 5000, 30000),
                new AppProperties.Tracking(300000, 15000),
                new AppProperties.Surge(false, 30, 2.5),
                new AppProperties.RateLimit(false, 120, 60, 30, 120, 300),
                new AppProperties.Cors(List.of("*"))
        );
        return new JwtService(props);
    }

    @Test
    void issueAndParse_roundTripsAllClaims() {
        JwtService jwtService = serviceWith("0123456789abcdef0123456789abcdef", 3600);
        UUID userId = UUID.randomUUID();
        UUID actorId = UUID.randomUUID();
        AuthenticatedUser original = new AuthenticatedUser(userId, "rider1@example.com", UserRole.RIDER, actorId);

        String token = jwtService.issueToken(original);
        AuthenticatedUser parsed = jwtService.parseToken(token);

        assertThat(parsed.userId()).isEqualTo(userId);
        assertThat(parsed.actorId()).isEqualTo(actorId);
        assertThat(parsed.email()).isEqualTo("rider1@example.com");
        assertThat(parsed.role()).isEqualTo(UserRole.RIDER);
    }

    @Test
    void parseToken_rejectsTamperedToken() {
        JwtService jwtService = serviceWith("0123456789abcdef0123456789abcdef", 3600);
        String token = jwtService.issueToken(
                new AuthenticatedUser(UUID.randomUUID(), "c@example.com", UserRole.CUSTOMER, UUID.randomUUID())
        );
        String tampered = token.substring(0, token.length() - 2) + "xx";

        assertThatThrownBy(() -> jwtService.parseToken(tampered))
                .isInstanceOf(AppException.class)
                .hasMessageContaining("Invalid or expired");
    }

    @Test
    void constructor_rejectsShortSecret() {
        assertThatThrownBy(() -> serviceWith("too-short", 3600))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("32 bytes");
    }
}
