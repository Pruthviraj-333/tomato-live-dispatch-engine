package com.tomato.live.order;

import com.tomato.live.auth.UserRole;
import com.tomato.live.common.AppException;
import java.util.EnumMap;
import java.util.EnumSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.springframework.http.HttpStatus;

/**
 * Pure domain state machine enforcing legal order transitions, cancellation policy,
 * role authorization, and the payment-before-accept invariant.
 */
public final class OrderStateMachine {

    private static final Map<OrderStatus, Set<OrderStatus>> LEGAL_TRANSITIONS = new EnumMap<>(OrderStatus.class);

    static {
        LEGAL_TRANSITIONS.put(OrderStatus.PLACED, EnumSet.of(OrderStatus.ACCEPTED, OrderStatus.CANCELLED));
        LEGAL_TRANSITIONS.put(OrderStatus.ACCEPTED, EnumSet.of(OrderStatus.READY, OrderStatus.CANCELLED));
        LEGAL_TRANSITIONS.put(OrderStatus.READY, EnumSet.of(OrderStatus.PICKED_UP, OrderStatus.CANCELLED));
        LEGAL_TRANSITIONS.put(OrderStatus.PICKED_UP, EnumSet.of(OrderStatus.DELIVERED, OrderStatus.CANCELLED));
        LEGAL_TRANSITIONS.put(OrderStatus.DELIVERED, EnumSet.noneOf(OrderStatus.class));
        LEGAL_TRANSITIONS.put(OrderStatus.CANCELLED, EnumSet.noneOf(OrderStatus.class));
    }

    private OrderStateMachine() {}

    public static Set<OrderStatus> allowedNextStatuses(OrderStatus current) {
        return LEGAL_TRANSITIONS.getOrDefault(current, EnumSet.noneOf(OrderStatus.class));
    }

    public static void validateTransition(
            OrderStatus from,
            OrderStatus to,
            PaymentStatus paymentStatus,
            UserRole actorRole,
            boolean isAssignedRider
    ) {
        Set<OrderStatus> allowed = allowedNextStatuses(from);
        if (!allowed.contains(to)) {
            throw new AppException(
                    HttpStatus.CONFLICT,
                    "INVALID_STATE_TRANSITION",
                    "Cannot transition order from " + from + " to " + to,
                    Map.of(
                            "from", from.name(),
                            "to", to.name(),
                            "allowed", allowed.stream().map(Enum::name).sorted().toList()
                    )
            );
        }

        // Role and precondition enforcement per legal edge.
        switch (to) {
            case ACCEPTED -> {
                requireRole(actorRole, to, Set.of(UserRole.RESTAURANT, UserRole.ADMIN));
                if (paymentStatus != PaymentStatus.PAID) {
                    throw new AppException(
                            HttpStatus.CONFLICT,
                            "PAYMENT_REQUIRED",
                            "Order cannot be accepted before payment succeeds",
                            Map.of("payment_status", paymentStatus.name())
                    );
                }
            }
            case READY -> requireRole(actorRole, to, Set.of(UserRole.RESTAURANT, UserRole.ADMIN));
            case PICKED_UP -> {
                if (actorRole == UserRole.RIDER) {
                    if (!isAssignedRider) {
                        throw AppException.forbidden(
                                "NOT_ASSIGNED_RIDER",
                                "Only the assigned rider can mark this order as PICKED_UP"
                        );
                    }
                } else {
                    requireRole(actorRole, to, Set.of(UserRole.RESTAURANT, UserRole.ADMIN));
                }
            }
            case DELIVERED -> {
                if (actorRole == UserRole.RIDER) {
                    if (!isAssignedRider) {
                        throw AppException.forbidden(
                                "NOT_ASSIGNED_RIDER",
                                "Only the assigned rider can mark this order as DELIVERED"
                        );
                    }
                } else {
                    requireRole(actorRole, to, Set.of(UserRole.ADMIN));
                }
            }
            case CANCELLED -> validateCancellationRole(from, actorRole);
            case PLACED -> throw AppException.conflict("INVALID_STATE_TRANSITION", "Cannot transition back to PLACED");
        }
    }

    private static void validateCancellationRole(OrderStatus from, UserRole role) {
        Set<UserRole> allowedRoles = switch (from) {
            case PLACED, ACCEPTED -> EnumSet.of(UserRole.CUSTOMER, UserRole.RESTAURANT, UserRole.ADMIN);
            case READY -> EnumSet.of(UserRole.RESTAURANT, UserRole.ADMIN);
            case PICKED_UP -> EnumSet.of(UserRole.ADMIN);
            case DELIVERED, CANCELLED -> EnumSet.noneOf(UserRole.class);
        };
        if (!allowedRoles.contains(role)) {
            throw new AppException(
                    HttpStatus.FORBIDDEN,
                    "CANCELLATION_NOT_ALLOWED",
                    "Role " + role.toJson() + " cannot cancel an order in status " + from,
                    Map.of(
                            "status", from.name(),
                            "allowed_roles", allowedRoles.stream().map(UserRole::toJson).sorted().toList()
                    )
            );
        }
    }

    private static void requireRole(UserRole actorRole, OrderStatus target, Set<UserRole> allowedRoles) {
        if (!allowedRoles.contains(actorRole)) {
            List<String> expected = allowedRoles.stream().map(UserRole::toJson).sorted().toList();
            throw new AppException(
                    HttpStatus.FORBIDDEN,
                    "ROLE_NOT_ALLOWED_FOR_TRANSITION",
                    "Role " + actorRole.toJson() + " cannot transition order to " + target,
                    Map.of("target_status", target.name(), "allowed_roles", expected)
            );
        }
    }
}
