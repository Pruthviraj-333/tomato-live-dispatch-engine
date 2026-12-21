package com.tomato.live.auth;

import java.util.UUID;

/**
 * Authenticated principal stored in Spring Security's SecurityContext.
 * actorId holds rider_id for RIDER, restaurant_id for RESTAURANT, or userId for CUSTOMER/ADMIN.
 */
public record AuthenticatedUser(
        UUID userId,
        String email,
        UserRole role,
        UUID actorId
) {}
