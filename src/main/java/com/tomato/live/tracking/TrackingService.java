package com.tomato.live.tracking;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.tomato.live.auth.AuthenticatedUser;
import com.tomato.live.common.AppException;
import com.tomato.live.location.RedisGeoStore;
import com.tomato.live.order.OrderStatus;
import java.time.Clock;
import java.time.Instant;
import java.util.Optional;
import java.util.UUID;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

/**
 * Serves live SSE order tracking streams and JSON snapshots, recomputing ETA on every
 * incoming Redis Pub/Sub event using the cached {@link OrderRouteContext} (zero DB reads
 * per 5-second rider ping).
 */
@Service
public class TrackingService {

    private static final Logger log = LoggerFactory.getLogger(TrackingService.class);

    private final JdbcClient jdbc;
    private final RedisGeoStore geoStore;
    private final SseHub sseHub;
    private final ObjectMapper objectMapper;
    private final Clock clock;

    public TrackingService(
            JdbcClient jdbc,
            RedisGeoStore geoStore,
            SseHub sseHub,
            ObjectMapper objectMapper,
            Clock clock
    ) {
        this.jdbc = jdbc;
        this.geoStore = geoStore;
        this.sseHub = sseHub;
        this.objectMapper = objectMapper;
        this.clock = clock;
    }

    public SseEmitter subscribe(UUID orderId, AuthenticatedUser actor) {
        OrderAccessRow order = loadAndAuthorizeOrder(orderId, actor);
        Instant now = clock.instant();
        SnapshotBundle bundle = buildSnapshot(order, now);

        SseEmitter emitter = sseHub.register(orderId, bundle.context(), bundle.event());
        if (order.status().isTerminal()) {
            sseHub.completeOrder(orderId);
        }
        return emitter;
    }

    public TrackingDtos.TrackingEvent getSnapshot(UUID orderId, AuthenticatedUser actor) {
        OrderAccessRow order = loadAndAuthorizeOrder(orderId, actor);
        return buildSnapshot(order, clock.instant()).event();
    }

    /**
     * Handles raw JSON events received on Redis Pub/Sub channel {@code track:order:<orderId>}.
     */
    public void handlePubSubMessage(UUID orderId, String jsonPayload) {
        if (!sseHub.hasSubscribers(orderId)) {
            return;
        }
        OrderRouteContext context = sseHub.getContext(orderId);
        if (context == null) {
            return;
        }

        JsonNode node;
        try {
            node = objectMapper.readTree(jsonPayload);
        } catch (Exception ex) {
            log.warn("Ignoring malformed tracking Pub/Sub payload for order {}", orderId, ex);
            return;
        }

        String type = node.path("type").asText("");
        Instant timestamp = parseInstant(node.path("timestamp").asText(null),
                parseInstant(node.path("recorded_at").asText(null), clock.instant()));

        switch (type) {
            case "location" -> handleLocationEvent(orderId, context, node, timestamp);
            case "status" -> handleStatusEvent(orderId, context, node, timestamp);
            case "rider_assigned" -> handleRiderAssignedEvent(orderId, context, node, timestamp);
            case "offer_sent" -> handleOfferSentEvent(orderId, context, node, timestamp);
            default -> log.debug("Ignoring unknown tracking event type '{}' for order {}", type, orderId);
        }
    }

    private void handleLocationEvent(UUID orderId, OrderRouteContext context, JsonNode node, Instant timestamp) {
        if (context.status().isTerminal() || !node.hasNonNull("lat") || !node.hasNonNull("lng")) {
            return;
        }
        double lat = node.get("lat").asDouble();
        double lng = node.get("lng").asDouble();
        Double heading = node.hasNonNull("heading") ? node.get("heading").asDouble() : null;
        Double speedKmph = node.hasNonNull("speed_kmph") ? node.get("speed_kmph").asDouble() : null;
        UUID riderId = parseUuid(node.path("rider_id").asText(null));
        if (riderId == null) {
            riderId = context.assignedRiderId();
        }

        EtaCalculator.EtaEstimate eta = EtaCalculator.calculate(
                context.status(),
                context.pickupLat(),
                context.pickupLng(),
                context.dropoffLat(),
                context.dropoffLng(),
                lat,
                lng,
                speedKmph,
                context.lastEtaSeconds()
        );
        sseHub.putContext(orderId, context.withEta(eta.etaSeconds()));

        TrackingDtos.TrackingEvent event = new TrackingDtos.TrackingEvent(
                "location",
                orderId,
                context.status().name(),
                riderId,
                null,
                new TrackingDtos.LocationPoint(lat, lng, heading, speedKmph, timestamp),
                eta.etaSeconds(),
                eta.remainingKm(),
                eta.phase(),
                timestamp
        );
        sseHub.broadcast(orderId, "location", event);
    }

    private void handleStatusEvent(UUID orderId, OrderRouteContext context, JsonNode node, Instant timestamp) {
        OrderStatus nextStatus = parseOrderStatus(node.path("status").asText(null));
        if (nextStatus == null) {
            return;
        }
        UUID riderId = parseUuid(node.path("rider_id").asText(null));
        UUID effectiveRiderId = riderId != null ? riderId : context.assignedRiderId();

        Optional<RedisGeoStore.RiderLocation> riderLoc = fetchRiderLocationSafely(effectiveRiderId, timestamp);
        EtaCalculator.EtaEstimate eta = EtaCalculator.calculate(
                nextStatus,
                context.pickupLat(),
                context.pickupLng(),
                context.dropoffLat(),
                context.dropoffLng(),
                riderLoc.map(RedisGeoStore.RiderLocation::lat).orElse(null),
                riderLoc.map(RedisGeoStore.RiderLocation::lng).orElse(null),
                riderLoc.map(RedisGeoStore.RiderLocation::speedKmph).orElse(null),
                context.lastEtaSeconds()
        );

        OrderRouteContext updated = context
                .withAssignedRider(effectiveRiderId, eta.etaSeconds())
                .withStatus(nextStatus, eta.etaSeconds());
        sseHub.putContext(orderId, updated);

        TrackingDtos.LocationPoint point = riderLoc
                .map(loc -> new TrackingDtos.LocationPoint(
                        loc.lat(), loc.lng(), loc.heading(), loc.speedKmph(), loc.recordedAt()
                ))
                .orElse(null);

        TrackingDtos.TrackingEvent event = new TrackingDtos.TrackingEvent(
                "status",
                orderId,
                nextStatus.name(),
                effectiveRiderId,
                null,
                point,
                eta.etaSeconds(),
                eta.remainingKm(),
                eta.phase(),
                timestamp
        );
        sseHub.broadcast(orderId, "status", event);

        if (nextStatus.isTerminal()) {
            sseHub.completeOrder(orderId);
        }
    }

    private void handleRiderAssignedEvent(UUID orderId, OrderRouteContext context, JsonNode node, Instant timestamp) {
        UUID riderId = parseUuid(node.path("rider_id").asText(null));
        UUID offerId = parseUuid(node.path("offer_id").asText(null));
        Integer eventEta = node.hasNonNull("eta_seconds") ? node.get("eta_seconds").asInt() : null;

        Optional<RedisGeoStore.RiderLocation> riderLoc = fetchRiderLocationSafely(riderId, timestamp);
        EtaCalculator.EtaEstimate eta = EtaCalculator.calculate(
                context.status(),
                context.pickupLat(),
                context.pickupLng(),
                context.dropoffLat(),
                context.dropoffLng(),
                riderLoc.map(RedisGeoStore.RiderLocation::lat).orElse(null),
                riderLoc.map(RedisGeoStore.RiderLocation::lng).orElse(null),
                riderLoc.map(RedisGeoStore.RiderLocation::speedKmph).orElse(null),
                eventEta != null ? eventEta : context.lastEtaSeconds()
        );

        // Keep the order lifecycle status (READY); DispatchStatusEvent.status refers to the offer being ACCEPTED.
        sseHub.putContext(orderId, context.withAssignedRider(riderId, eta.etaSeconds()));

        TrackingDtos.LocationPoint point = riderLoc
                .map(loc -> new TrackingDtos.LocationPoint(
                        loc.lat(), loc.lng(), loc.heading(), loc.speedKmph(), loc.recordedAt()
                ))
                .orElse(null);

        TrackingDtos.TrackingEvent event = new TrackingDtos.TrackingEvent(
                "rider_assigned",
                orderId,
                context.status().name(),
                riderId,
                offerId,
                point,
                eta.etaSeconds(),
                eta.remainingKm(),
                eta.phase(),
                timestamp
        );
        sseHub.broadcast(orderId, "rider_assigned", event);
    }

    private void handleOfferSentEvent(UUID orderId, OrderRouteContext context, JsonNode node, Instant timestamp) {
        UUID riderId = parseUuid(node.path("rider_id").asText(null));
        UUID offerId = parseUuid(node.path("offer_id").asText(null));
        TrackingDtos.TrackingEvent event = new TrackingDtos.TrackingEvent(
                "offer_sent",
                orderId,
                context.status().name(),
                riderId,
                offerId,
                null,
                context.lastEtaSeconds(),
                null,
                "pending_assignment",
                timestamp
        );
        sseHub.broadcast(orderId, "offer_sent", event);
    }

    private SnapshotBundle buildSnapshot(OrderAccessRow order, Instant now) {
        Optional<RedisGeoStore.RiderLocation> riderLoc = fetchRiderLocationSafely(order.assignedRiderId(), now);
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

        OrderRouteContext context = new OrderRouteContext(
                order.id(),
                order.status(),
                order.assignedRiderId(),
                order.pickupLat(),
                order.pickupLng(),
                order.dropoffLat(),
                order.dropoffLng(),
                eta.etaSeconds()
        );

        TrackingDtos.LocationPoint point = riderLoc
                .map(loc -> new TrackingDtos.LocationPoint(
                        loc.lat(), loc.lng(), loc.heading(), loc.speedKmph(), loc.recordedAt()
                ))
                .orElse(null);

        TrackingDtos.TrackingEvent event = new TrackingDtos.TrackingEvent(
                "snapshot",
                order.id(),
                order.status().name(),
                order.assignedRiderId(),
                null,
                point,
                eta.etaSeconds(),
                eta.remainingKm(),
                eta.phase(),
                now
        );
        return new SnapshotBundle(context, event);
    }

    private OrderAccessRow loadAndAuthorizeOrder(UUID orderId, AuthenticatedUser actor) {
        OrderAccessRow order = jdbc.sql("""
                SELECT id, customer_id, restaurant_id, assigned_rider_id, status,
                       pickup_lat, pickup_lng, dropoff_lat, dropoff_lng, eta_seconds
                FROM orders
                WHERE id = :id
                """)
                .param("id", orderId)
                .query((rs, rowNum) -> new OrderAccessRow(
                        rs.getObject("id", UUID.class),
                        rs.getObject("customer_id", UUID.class),
                        rs.getObject("restaurant_id", UUID.class),
                        rs.getObject("assigned_rider_id", UUID.class),
                        OrderStatus.valueOf(rs.getString("status")),
                        rs.getDouble("pickup_lat"),
                        rs.getDouble("pickup_lng"),
                        rs.getDouble("dropoff_lat"),
                        rs.getDouble("dropoff_lng"),
                        (Integer) rs.getObject("eta_seconds")
                ))
                .optional()
                .orElseThrow(() -> AppException.notFound("ORDER_NOT_FOUND", "Order not found"));

        boolean allowed = switch (actor.role()) {
            case ADMIN -> true;
            case CUSTOMER -> order.customerId().equals(actor.userId());
            case RESTAURANT -> order.restaurantId().equals(actor.actorId());
            case RIDER -> order.assignedRiderId() != null && order.assignedRiderId().equals(actor.actorId());
        };
        if (!allowed) {
            throw AppException.forbidden("ORDER_ACCESS_DENIED", "You do not have permission to track this order");
        }
        return order;
    }

    private Optional<RedisGeoStore.RiderLocation> fetchRiderLocationSafely(UUID riderId, Instant now) {
        if (riderId == null) {
            return Optional.empty();
        }
        try {
            return geoStore.getRiderLocation(riderId, now);
        } catch (Exception ex) {
            log.debug("Could not read live Redis location for rider {}", riderId, ex);
            return Optional.empty();
        }
    }

    private static OrderStatus parseOrderStatus(String raw) {
        if (raw == null || raw.isBlank()) {
            return null;
        }
        try {
            return OrderStatus.valueOf(raw.trim().toUpperCase());
        } catch (IllegalArgumentException ex) {
            return null;
        }
    }

    private static UUID parseUuid(String raw) {
        if (raw == null || raw.isBlank()) {
            return null;
        }
        try {
            return UUID.fromString(raw.trim());
        } catch (IllegalArgumentException ex) {
            return null;
        }
    }

    private static Instant parseInstant(String raw, Instant fallback) {
        if (raw == null || raw.isBlank()) {
            return fallback;
        }
        try {
            return Instant.parse(raw.trim());
        } catch (Exception ex) {
            return fallback;
        }
    }

    private record OrderAccessRow(
            UUID id,
            UUID customerId,
            UUID restaurantId,
            UUID assignedRiderId,
            OrderStatus status,
            double pickupLat,
            double pickupLng,
            double dropoffLat,
            double dropoffLng,
            Integer etaSeconds
    ) {}

    private record SnapshotBundle(OrderRouteContext context, TrackingDtos.TrackingEvent event) {}
}
