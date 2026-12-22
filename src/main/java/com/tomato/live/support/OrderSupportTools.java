package com.tomato.live.support;

import com.tomato.live.auth.AuthenticatedUser;
import com.tomato.live.auth.UserRole;
import com.tomato.live.common.AppException;
import com.tomato.live.location.RedisGeoStore;
import com.tomato.live.order.OrderStatus;
import com.tomato.live.order.PaymentStatus;
import com.tomato.live.tracking.EtaCalculator;
import java.sql.Timestamp;
import java.time.Clock;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;

/**
 * Read-only domain tools exposed to the Groq AI support agent and the deterministic fallback.
 * Every query enforces actor-scoped authorization so prompt injection cannot read another user's order.
 */
@Service
public class OrderSupportTools {

    private static final Logger log = LoggerFactory.getLogger(OrderSupportTools.class);

    public static final String TOOL_GET_ORDER_STATUS = "get_order_status";
    public static final String TOOL_GET_ORDER_TIMELINE = "get_order_timeline";
    public static final String TOOL_GET_RIDER_ETA = "get_rider_eta";
    public static final String TOOL_CLASSIFY_DELAY = "classify_delay_reason";

    private final JdbcClient jdbc;
    private final RedisGeoStore geoStore;
    private final Clock clock;

    public OrderSupportTools(JdbcClient jdbc, RedisGeoStore geoStore, Clock clock) {
        this.jdbc = jdbc;
        this.geoStore = geoStore;
        this.clock = clock;
    }

    public Optional<UUID> findLatestCustomerOrderId(AuthenticatedUser actor) {
        if (actor.role() != UserRole.CUSTOMER) {
            return Optional.empty();
        }
        return jdbc.sql("""
                SELECT id FROM orders
                WHERE customer_id = :customerId
                ORDER BY placed_at DESC
                LIMIT 1
                """)
                .param("customerId", actor.userId())
                .query(UUID.class)
                .optional();
    }

    public Map<String, Object> executeTool(
            String toolName,
            UUID orderId,
            AuthenticatedUser actor
    ) {
        return switch (toolName) {
            case TOOL_GET_ORDER_STATUS -> getOrderStatus(orderId, actor);
            case TOOL_GET_ORDER_TIMELINE -> getOrderTimeline(orderId, actor);
            case TOOL_GET_RIDER_ETA -> getRiderEta(orderId, actor);
            case TOOL_CLASSIFY_DELAY -> classifyDelayReason(orderId, actor);
            default -> Map.of("error", "Unknown tool: " + toolName);
        };
    }

    public Map<String, Object> getOrderStatus(UUID orderId, AuthenticatedUser actor) {
        OrderSnapshot order = loadAuthorizedOrder(orderId, actor);
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("order_id", order.id().toString());
        result.put("status", order.status().name());
        result.put("payment_status", order.paymentStatus().name());
        result.put("total", order.total().toPlainString());
        result.put("assigned_rider_id", order.assignedRiderId() != null ? order.assignedRiderId().toString() : null);
        result.put("placed_at", iso(order.placedAt()));
        result.put("accepted_at", iso(order.acceptedAt()));
        result.put("ready_at", iso(order.readyAt()));
        result.put("picked_up_at", iso(order.pickedUpAt()));
        result.put("delivered_at", iso(order.deliveredAt()));
        result.put("cancelled_at", iso(order.cancelledAt()));
        if (order.cancelReason() != null) {
            result.put("cancel_reason", order.cancelReason());
        }
        return result;
    }

    public Map<String, Object> getOrderTimeline(UUID orderId, AuthenticatedUser actor) {
        OrderSnapshot order = loadAuthorizedOrder(orderId, actor);
        List<Map<String, Object>> events = jdbc.sql("""
                SELECT from_status, to_status, actor_role, note, created_at
                FROM order_events
                WHERE order_id = :orderId
                ORDER BY created_at ASC, id ASC
                LIMIT 50
                """)
                .param("orderId", orderId)
                .query((rs, rowNum) -> {
                    Map<String, Object> ev = new LinkedHashMap<>();
                    ev.put("from_status", rs.getString("from_status"));
                    ev.put("to_status", rs.getString("to_status"));
                    ev.put("actor_role", rs.getString("actor_role"));
                    ev.put("note", rs.getString("note"));
                    ev.put("created_at", iso(toInstant(rs.getTimestamp("created_at"))));
                    return ev;
                })
                .list();

        OfferStats offerStats = loadOfferStats(orderId, clock.instant());
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("order_id", order.id().toString());
        result.put("current_status", order.status().name());
        result.put("events", events);
        result.put("expired_offer_count", offerStats.expiredCount());
        result.put("rejected_offer_count", offerStats.rejectedCount());
        result.put("has_active_offer", offerStats.hasActiveOffer());
        return result;
    }

    public Map<String, Object> getRiderEta(UUID orderId, AuthenticatedUser actor) {
        OrderSnapshot order = loadAuthorizedOrder(orderId, actor);
        Instant now = clock.instant();
        Optional<RedisGeoStore.RiderLocation> riderLoc = fetchRiderLocation(order.assignedRiderId(), now);

        EtaCalculator.EtaEstimate eta = EtaCalculator.calculate(
                order.status(),
                order.pickupLat(),
                order.pickupLng(),
                order.dropoffLat(),
                order.dropoffLng(),
                riderLoc.map(RedisGeoStore.RiderLocation::lat).orElse(null),
                riderLoc.map(RedisGeoStore.RiderLocation::lng).orElse(null),
                riderLoc.map(RedisGeoStore.RiderLocation::speedKmph).orElse(null),
                order.etaSeconds()
        );

        Map<String, Object> result = new LinkedHashMap<>();
        result.put("order_id", order.id().toString());
        result.put("status", order.status().name());
        result.put("eta_seconds", eta.etaSeconds());
        result.put("remaining_km", eta.remainingKm());
        result.put("eta_phase", eta.phase());
        result.put("rider_assigned", order.assignedRiderId() != null);
        if (riderLoc.isPresent()) {
            RedisGeoStore.RiderLocation loc = riderLoc.get();
            result.put("rider_online", loc.online());
            result.put("rider_lat", loc.lat());
            result.put("rider_lng", loc.lng());
            result.put("rider_speed_kmph", loc.speedKmph());
            result.put("rider_last_seen_at", iso(loc.recordedAt()));
        } else {
            result.put("rider_online", order.assignedRiderId() != null ? order.riderDbOnline() : null);
        }
        return result;
    }

    public Map<String, Object> classifyDelayReason(UUID orderId, AuthenticatedUser actor) {
        OrderSnapshot order = loadAuthorizedOrder(orderId, actor);
        Instant now = clock.instant();
        Optional<RedisGeoStore.RiderLocation> riderLoc = fetchRiderLocation(order.assignedRiderId(), now);
        OfferStats offerStats = loadOfferStats(orderId, now);

        DelayClassifier.DelayClassification classification = classifyOrder(order, riderLoc.orElse(null), offerStats, now);

        Map<String, Object> result = new LinkedHashMap<>();
        result.put("order_id", order.id().toString());
        result.put("status", order.status().name());
        result.put("primary_reason", classification.primaryReason());
        result.put("reasons", classification.reasons());
        result.put("delay_minutes", classification.delayMinutes());
        result.put("summary", classification.summary());
        return result;
    }

    public SupportDtos.OpsDelaysResponse analyzeRecentDelays(int limit) {
        int safeLimit = Math.max(1, Math.min(limit, 200));
        Instant now = clock.instant();

        List<OrderSnapshot> orders = jdbc.sql("""
                SELECT o.id, o.customer_id, o.restaurant_id, o.assigned_rider_id,
                       o.status, o.payment_status, o.total,
                       o.pickup_lat, o.pickup_lng, o.dropoff_lat, o.dropoff_lng,
                       o.eta_seconds, o.cancel_reason,
                       o.placed_at, o.accepted_at, o.ready_at, o.picked_up_at, o.delivered_at, o.cancelled_at,
                       r.is_online AS rider_online
                FROM orders o
                LEFT JOIN riders r ON r.id = o.assigned_rider_id
                ORDER BY o.placed_at DESC
                LIMIT :limit
                """)
                .param("limit", safeLimit)
                .query(this::mapOrderSnapshot)
                .list();

        Map<String, Long> counts = new LinkedHashMap<>();
        List<SupportDtos.OrderDelayItem> delayedItems = new ArrayList<>();

        for (OrderSnapshot order : orders) {
            RedisGeoStore.RiderLocation riderLoc = fetchRiderLocation(order.assignedRiderId(), now).orElse(null);
            OfferStats stats = loadOfferStats(order.id(), now);
            DelayClassifier.DelayClassification classification = classifyOrder(order, riderLoc, stats, now);
            counts.merge(classification.primaryReason(), 1L, Long::sum);

            if (DelayClassifier.isDelayedReason(classification.primaryReason())) {
                delayedItems.add(new SupportDtos.OrderDelayItem(
                        order.id(),
                        order.status().name(),
                        classification.primaryReason(),
                        classification.reasons(),
                        classification.delayMinutes(),
                        classification.summary(),
                        order.placedAt()
                ));
            }
        }

        delayedItems.sort(Comparator.comparingLong(SupportDtos.OrderDelayItem::delayMinutes).reversed());
        return new SupportDtos.OpsDelaysResponse(orders.size(), delayedItems.size(), counts, delayedItems);
    }

    private DelayClassifier.DelayClassification classifyOrder(
            OrderSnapshot order,
            RedisGeoStore.RiderLocation riderLoc,
            OfferStats offerStats,
            Instant now
    ) {
        Boolean riderOnline = order.assignedRiderId() == null
                ? null
                : (riderLoc != null ? riderLoc.online() : order.riderDbOnline());
        Double riderSpeed = riderLoc != null ? riderLoc.speedKmph() : null;

        DelayClassifier.DelayInput input = new DelayClassifier.DelayInput(
                order.status(),
                order.paymentStatus(),
                order.placedAt(),
                order.acceptedAt(),
                order.readyAt(),
                order.pickedUpAt(),
                order.assignedRiderId() != null,
                riderOnline,
                riderSpeed,
                offerStats.expiredCount(),
                offerStats.rejectedCount(),
                offerStats.hasActiveOffer()
        );
        return DelayClassifier.classify(input, now);
    }

    private OrderSnapshot loadAuthorizedOrder(UUID orderId, AuthenticatedUser actor) {
        OrderSnapshot order = jdbc.sql("""
                SELECT o.id, o.customer_id, o.restaurant_id, o.assigned_rider_id,
                       o.status, o.payment_status, o.total,
                       o.pickup_lat, o.pickup_lng, o.dropoff_lat, o.dropoff_lng,
                       o.eta_seconds, o.cancel_reason,
                       o.placed_at, o.accepted_at, o.ready_at, o.picked_up_at, o.delivered_at, o.cancelled_at,
                       r.is_online AS rider_online
                FROM orders o
                LEFT JOIN riders r ON r.id = o.assigned_rider_id
                WHERE o.id = :orderId
                """)
                .param("orderId", orderId)
                .query(this::mapOrderSnapshot)
                .optional()
                .orElseThrow(() -> AppException.notFound("ORDER_NOT_FOUND", "Order not found"));

        boolean allowed = switch (actor.role()) {
            case ADMIN -> true;
            case CUSTOMER -> order.customerId().equals(actor.userId());
            case RESTAURANT -> order.restaurantId().equals(actor.actorId());
            case RIDER -> order.assignedRiderId() != null && order.assignedRiderId().equals(actor.actorId());
        };
        if (!allowed) {
            throw AppException.forbidden("ORDER_ACCESS_DENIED", "You do not have permission to query this order");
        }
        return order;
    }

    private OfferStats loadOfferStats(UUID orderId, Instant now) {
        return jdbc.sql("""
                SELECT
                    COUNT(*) FILTER (WHERE status = 'EXPIRED') AS expired_count,
                    COUNT(*) FILTER (WHERE status = 'REJECTED') AS rejected_count,
                    COUNT(*) FILTER (WHERE status = 'OFFERED' AND expires_at > :now) AS active_count
                FROM dispatch_offers
                WHERE order_id = :orderId
                """)
                .param("orderId", orderId)
                .param("now", Timestamp.from(now))
                .query((rs, rowNum) -> new OfferStats(
                        rs.getInt("expired_count"),
                        rs.getInt("rejected_count"),
                        rs.getInt("active_count") > 0
                ))
                .single();
    }

    private Optional<RedisGeoStore.RiderLocation> fetchRiderLocation(UUID riderId, Instant now) {
        if (riderId == null) {
            return Optional.empty();
        }
        try {
            return geoStore.getRiderLocation(riderId, now);
        } catch (Exception ex) {
            log.debug("Unable to read live location for rider {} during support lookup", riderId, ex);
            return Optional.empty();
        }
    }

    private OrderSnapshot mapOrderSnapshot(java.sql.ResultSet rs, int rowNum) throws java.sql.SQLException {
        return new OrderSnapshot(
                rs.getObject("id", UUID.class),
                rs.getObject("customer_id", UUID.class),
                rs.getObject("restaurant_id", UUID.class),
                rs.getObject("assigned_rider_id", UUID.class),
                OrderStatus.valueOf(rs.getString("status")),
                PaymentStatus.valueOf(rs.getString("payment_status")),
                rs.getBigDecimal("total"),
                rs.getDouble("pickup_lat"),
                rs.getDouble("pickup_lng"),
                rs.getDouble("dropoff_lat"),
                rs.getDouble("dropoff_lng"),
                (Integer) rs.getObject("eta_seconds"),
                rs.getString("cancel_reason"),
                toInstant(rs.getTimestamp("placed_at")),
                toInstant(rs.getTimestamp("accepted_at")),
                toInstant(rs.getTimestamp("ready_at")),
                toInstant(rs.getTimestamp("picked_up_at")),
                toInstant(rs.getTimestamp("delivered_at")),
                toInstant(rs.getTimestamp("cancelled_at")),
                (Boolean) rs.getObject("rider_online")
        );
    }

    private static Instant toInstant(Timestamp ts) {
        return ts != null ? ts.toInstant() : null;
    }

    private static String iso(Instant instant) {
        return instant != null ? instant.toString() : null;
    }

    private record OfferStats(int expiredCount, int rejectedCount, boolean hasActiveOffer) {}

    private record OrderSnapshot(
            UUID id,
            UUID customerId,
            UUID restaurantId,
            UUID assignedRiderId,
            OrderStatus status,
            PaymentStatus paymentStatus,
            java.math.BigDecimal total,
            double pickupLat,
            double pickupLng,
            double dropoffLat,
            double dropoffLng,
            Integer etaSeconds,
            String cancelReason,
            Instant placedAt,
            Instant acceptedAt,
            Instant readyAt,
            Instant pickedUpAt,
            Instant deliveredAt,
            Instant cancelledAt,
            Boolean riderDbOnline
    ) {}
}
