package com.tomato.live.auth;

import com.tomato.live.common.AppException;
import com.tomato.live.config.AppProperties;
import io.jsonwebtoken.Claims;
import io.jsonwebtoken.JwtException;
import io.jsonwebtoken.Jwts;
import io.jsonwebtoken.security.Keys;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.Date;
import java.util.UUID;
import javax.crypto.SecretKey;
import org.springframework.stereotype.Service;

@Service
public class JwtService {

    private static final String CLAIM_ROLE = "role";
    private static final String CLAIM_EMAIL = "email";
    private static final String CLAIM_ACTOR_ID = "actor_id";

    private final SecretKey signingKey;
    private final long ttlSeconds;
    private final String issuer;

    public JwtService(AppProperties properties) {
        String secret = properties.jwt().secret();
        if (secret == null || secret.getBytes(StandardCharsets.UTF_8).length < 32) {
            throw new IllegalStateException("JWT_SECRET must be at least 32 bytes for HS256 signing");
        }
        this.signingKey = Keys.hmacShaKeyFor(secret.getBytes(StandardCharsets.UTF_8));
        this.ttlSeconds = properties.jwt().ttlSeconds() > 0 ? properties.jwt().ttlSeconds() : 86400;
        this.issuer = properties.jwt().issuer() != null ? properties.jwt().issuer() : "tomato-live";
    }

    public String issueToken(AuthenticatedUser user) {
        Instant now = Instant.now();
        Instant expiry = now.plusSeconds(ttlSeconds);

        return Jwts.builder()
                .issuer(issuer)
                .subject(user.userId().toString())
                .claim(CLAIM_ROLE, user.role().name())
                .claim(CLAIM_EMAIL, user.email())
                .claim(CLAIM_ACTOR_ID, user.actorId().toString())
                .issuedAt(Date.from(now))
                .expiration(Date.from(expiry))
                .signWith(signingKey, Jwts.SIG.HS256)
                .compact();
    }

    public AuthenticatedUser parseToken(String token) {
        try {
            Claims claims = Jwts.parser()
                    .verifyWith(signingKey)
                    .requireIssuer(issuer)
                    .build()
                    .parseSignedClaims(token)
                    .getPayload();

            UUID userId = UUID.fromString(claims.getSubject());
            UserRole role = UserRole.valueOf(claims.get(CLAIM_ROLE, String.class));
            String email = claims.get(CLAIM_EMAIL, String.class);
            String actorIdRaw = claims.get(CLAIM_ACTOR_ID, String.class);
            UUID actorId = actorIdRaw != null ? UUID.fromString(actorIdRaw) : userId;

            return new AuthenticatedUser(userId, email, role, actorId);
        } catch (JwtException | IllegalArgumentException ex) {
            throw AppException.unauthorized("INVALID_TOKEN", "Invalid or expired authentication token");
        }
    }

    public long getTtlSeconds() {
        return ttlSeconds;
    }
}
