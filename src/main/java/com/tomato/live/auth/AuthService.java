package com.tomato.live.auth;

import com.tomato.live.common.AppException;
import com.tomato.live.common.GeoUtils;
import java.util.Locale;
import java.util.UUID;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

@Service
public class AuthService {

    private static final double DEFAULT_CITY_LAT = 12.9716;
    private static final double DEFAULT_CITY_LNG = 77.5946;
    private static final String EVAL_PASSWORD_SENTINEL = "!EVAL_NO_PASSWORD";

    private final JdbcClient jdbc;
    private final PasswordEncoder passwordEncoder;
    private final JwtService jwtService;

    public AuthService(JdbcClient jdbc, PasswordEncoder passwordEncoder, JwtService jwtService) {
        this.jdbc = jdbc;
        this.passwordEncoder = passwordEncoder;
        this.jwtService = jwtService;
    }

    @Transactional
    public AuthDtos.AuthResponse register(AuthDtos.RegisterRequest request) {
        if (request.role() == UserRole.ADMIN) {
            throw AppException.forbidden("ADMIN_SIGNUP_DISABLED", "Admin accounts cannot be self-registered");
        }
        String normalizedEmail = request.email().trim().toLowerCase(Locale.ROOT);
        UUID userId = UUID.randomUUID();
        String passwordHash = passwordEncoder.encode(request.password());

        try {
            jdbc.sql("""
                    INSERT INTO users (id, email, password_hash, full_name, role, is_eval)
                    VALUES (:id, :email, :passwordHash, :fullName, :role, FALSE)
                    """)
                    .param("id", userId)
                    .param("email", normalizedEmail)
                    .param("passwordHash", passwordHash)
                    .param("fullName", request.name().trim())
                    .param("role", request.role().name())
                    .update();
        } catch (DuplicateKeyException ex) {
            throw AppException.conflict("EMAIL_ALREADY_EXISTS", "An account with this email already exists");
        }

        UUID actorId = switch (request.role()) {
            case RIDER -> createRiderProfile(userId, request.riderCapacity() != null ? request.riderCapacity() : 2);
            case RESTAURANT -> createRestaurantProfile(
                    userId,
                    request.name().trim(),
                    request.lat() != null ? request.lat() : DEFAULT_CITY_LAT,
                    request.lng() != null ? request.lng() : DEFAULT_CITY_LNG
            );
            case CUSTOMER, ADMIN -> userId;
        };

        AuthenticatedUser principal = new AuthenticatedUser(userId, normalizedEmail, request.role(), actorId);
        String token = jwtService.issueToken(principal);
        return new AuthDtos.AuthResponse(
                token,
                jwtService.getTtlSeconds(),
                userId,
                actorId,
                request.role(),
                normalizedEmail,
                request.name().trim()
        );
    }

    public AuthDtos.AuthResponse login(AuthDtos.LoginRequest request) {
        String normalizedEmail = request.email().trim().toLowerCase(Locale.ROOT);
        UserRow user = jdbc.sql("""
                SELECT id, email, password_hash, full_name, role, is_eval
                FROM users
                WHERE email = :email
                """)
                .param("email", normalizedEmail)
                .query((rs, rowNum) -> new UserRow(
                        rs.getObject("id", UUID.class),
                        rs.getString("email"),
                        rs.getString("password_hash"),
                        rs.getString("full_name"),
                        UserRole.valueOf(rs.getString("role")),
                        rs.getBoolean("is_eval")
                ))
                .optional()
                .orElseThrow(() -> AppException.unauthorized("INVALID_CREDENTIALS", "Invalid email or password"));

        if (user.isEval() || EVAL_PASSWORD_SENTINEL.equals(user.passwordHash())
                || !passwordEncoder.matches(request.password(), user.passwordHash())) {
            throw AppException.unauthorized("INVALID_CREDENTIALS", "Invalid email or password");
        }

        UUID actorId = resolveActorId(user.id(), user.role());
        AuthenticatedUser principal = new AuthenticatedUser(user.id(), user.email(), user.role(), actorId);
        String token = jwtService.issueToken(principal);

        return new AuthDtos.AuthResponse(
                token,
                jwtService.getTtlSeconds(),
                user.id(),
                actorId,
                user.role(),
                user.email(),
                user.fullName()
        );
    }

    public AuthDtos.UserProfileResponse getProfile(AuthenticatedUser principal) {
        String fullName = jdbc.sql("SELECT full_name FROM users WHERE id = :id")
                .param("id", principal.userId())
                .query(String.class)
                .optional()
                .orElseThrow(() -> AppException.notFound("USER_NOT_FOUND", "User not found"));

        return new AuthDtos.UserProfileResponse(
                principal.userId(),
                principal.actorId(),
                principal.email(),
                fullName,
                principal.role()
        );
    }

    /**
     * Used by EvalService to create actors quickly without slow BCrypt hashing per eval actor.
     */
    public void insertEvalUser(UUID userId, String email, String fullName, UserRole role) {
        jdbc.sql("""
                INSERT INTO users (id, email, password_hash, full_name, role, is_eval)
                VALUES (:id, :email, :passwordHash, :fullName, :role, TRUE)
                """)
                .param("id", userId)
                .param("email", email)
                .param("passwordHash", EVAL_PASSWORD_SENTINEL)
                .param("fullName", fullName)
                .param("role", role.name())
                .update();
    }

    public UUID createRiderProfile(UUID userId, int capacity) {
        UUID riderId = UUID.randomUUID();
        jdbc.sql("""
                INSERT INTO riders (id, user_id, capacity, active_order_count, is_online)
                VALUES (:id, :userId, :capacity, 0, FALSE)
                """)
                .param("id", riderId)
                .param("userId", userId)
                .param("capacity", capacity)
                .update();
        return riderId;
    }

    public UUID createRestaurantProfile(UUID userId, String name, double lat, double lng) {
        UUID restaurantId = UUID.randomUUID();
        String geohash = GeoUtils.encodeGeohash(lat, lng, 6);
        jdbc.sql("""
                INSERT INTO restaurants (id, user_id, name, lat, lng, geohash)
                VALUES (:id, :userId, :name, :lat, :lng, :geohash)
                """)
                .param("id", restaurantId)
                .param("userId", userId)
                .param("name", name)
                .param("lat", lat)
                .param("lng", lng)
                .param("geohash", geohash)
                .update();
        return restaurantId;
    }

    private UUID resolveActorId(UUID userId, UserRole role) {
        return switch (role) {
            case RIDER -> jdbc.sql("SELECT id FROM riders WHERE user_id = :userId")
                    .param("userId", userId)
                    .query(UUID.class)
                    .optional()
                    .orElse(userId);
            case RESTAURANT -> jdbc.sql("SELECT id FROM restaurants WHERE user_id = :userId ORDER BY created_at LIMIT 1")
                    .param("userId", userId)
                    .query(UUID.class)
                    .optional()
                    .orElse(userId);
            case CUSTOMER, ADMIN -> userId;
        };
    }

    private record UserRow(
            UUID id,
            String email,
            String passwordHash,
            String fullName,
            UserRole role,
            boolean isEval
    ) {}
}
