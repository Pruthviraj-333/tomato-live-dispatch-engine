package com.tomato.live.order;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.tomato.live.auth.AuthenticatedUser;
import com.tomato.live.auth.UserRole;
import com.tomato.live.common.AppException;
import com.tomato.live.location.RedisGeoStore;
import com.tomato.live.ops.SurgeService;
import java.math.BigDecimal;
import java.math.RoundingMode;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.Comparator;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.transaction.support.TransactionTemplate;

@Service
public class OrderService {

    private static final Logger log = LoggerFactory.getLogger(OrderService.class);
    public static final String TOPIC_DISPATCH_ORDER = "dispatch.order";
    private static final double DEFAULT_DROPOFF_OFFSET_DEG = 0.01;
    private static final TypeReference<List<OrderDtos.OrderItemResponse>> ITEMS_TYPE = new TypeReference<>() {};

    private final JdbcClient jdbc;
    private final ObjectMapper objectMapper;
    private final TransactionTemplate txTemplate;
    private final ObjectProvider<RedisGeoStore> geoStoreProvider;
    private final ObjectProvider<SurgeService> surgeServiceProvider;

    public OrderService(
            JdbcClient jdbc,
            ObjectMapper objectMapper,
            TransactionTemplate txTemplate,
            ObjectProvider<RedisGeoStore> geoStoreProvider,
            ObjectProvider<SurgeService> surgeServiceProvider
    ) {
        this.jdbc = jdbc;
        this.objectMapper = objectMapper;
        this.txTemplate = txTemplate;
        this.geoStoreProvider = geoStoreProvider;
        this.surgeServiceProvider = surgeServiceProvider;
    }

    public OrderDtos.CreateOrderResult createOrder(
            AuthenticatedUser customer,
            String idempotencyKey,
            OrderDtos.CreateOrderRequest request
    ) {
        String cleanKey = validateIdempotencyKey(idempotencyKey);
        List<OrderDtos.OrderItemResponse> normalizedItems = normalizeItems(request.items());
        BigDecimal subtotal = computeSubtotal(normalizedItems, request.total());
        ResolvedDropoff dropoff = resolveDropoffInput(request);
        String requestHash = computeRequestHash(request.restaurantId(), normalizedItems, subtotal, dropoff);

        return txTemplate.execute(status -> {
            // Transaction-scoped advisory lock serializes concurrent retries sharing (user_id, idem_key).
            jdbc.sql("SELECT pg_advisory_xact_lock(hashtextextended(:lockKey, 0))")
                    .param("lockKey", customer.userId() + ":" + cleanKey)
                    .query((rs, rowNum) -> 1)
                    .single();

            Optional<IdempotencyRow> existing = findIdempotencyKey(customer.userId(), cleanKey);
            if (existing.isPresent()) {
                IdempotencyRow row = existing.get();
                if (!row.requestHash().equals(requestHash)) {
                    throw AppException.conflict(
                            "IDEMPOTENCY_KEY_REUSED",
                            "Idempotency-Key was already used with a different request payload"
                    );
                }
                return new OrderDtos.CreateOrderResult(readOrderResponseJson(row.responseBody()), true);
            }

            RestaurantCoords restaurant = findRestaurant(request.restaurantId());
            double dropoffLat = dropoff.lat() != null ? dropoff.lat() : clampLat(restaurant.lat() + DEFAULT_DROPOFF_OFFSET_DEG);
            double dropoffLng = dropoff.lng() != null ? dropoff.lng() : clampLng(restaurant.lng() + DEFAULT_DROPOFF_OFFSET_DEG);

            BigDecimal surgeMultiplier = resolveSurgeMultiplier(restaurant.geohash());
            BigDecimal total = subtotal.multiply(surgeMultiplier).setScale(2, RoundingMode.HALF_UP);
            UUID orderId = UUID.randomUUID();
            String itemsJson = writeJson(normalizedItems);

            jdbc.sql("""
                    INSERT INTO orders (
                        id, customer_id, restaurant_id, status, payment_status,
                        subtotal, surge_multiplier, total, items,
                        pickup_lat, pickup_lng, dropoff_lat, dropoff_lng, pickup_geohash
                    )
                    VALUES (
                        :id, :customerId, :restaurantId, 'PLACED', 'PENDING',
                        :subtotal, :surgeMultiplier, :total, CAST(:items AS jsonb),
                        :pickupLat, :pickupLng, :dropoffLat, :dropoffLng, :pickupGeohash
                    )
                    """)
                    .param("id", orderId)
                    .param("customerId", customer.userId())
                    .param("restaurantId", restaurant.id())
                    .param("subtotal", subtotal)
                    .param("surgeMultiplier", surgeMultiplier)
                    .param("total", total)
                    .param("items", itemsJson)
                    .param("pickupLat", restaurant.lat())
                    .param("pickupLng", restaurant.lng())
                    .param("dropoffLat", dropoffLat)
                    .param("dropoffLng", dropoffLng)
                    .param("pickupGeohash", restaurant.geohash())
                    .update();

            insertEvent(orderId, null, OrderStatus.PLACED, customer.userId(), customer.role().toJson(), "Order placed", Map.of());

            OrderDtos.OrderResponse response = fetchOrderWithEvents(orderId);
            String responseJson = writeJson(response);

            jdbc.sql("""
                    INSERT INTO idempotency_keys (user_id, idem_key, request_hash, order_id, response_status, response_body)
                    VALUES (:userId, :idemKey, :requestHash, :orderId, 201, CAST(:responseBody AS jsonb))
                    """)
                    .param("userId", customer.userId())
                    .param("idemKey", cleanKey)
                    .param("requestHash", requestHash)
                    .param("orderId", orderId)
                    .param("responseBody", responseJson)
                    .update();

            return new OrderDtos.CreateOrderResult(response, false);
        });
    }

    public OrderDtos.OrderResponse getOrder(UUID orderId, AuthenticatedUser actor) {
        OrderRow order = findOrder(orderId);
        enforceViewAccess(order, actor);
        return toResponse(order, findEvents(orderId));
    }

    public List<OrderDtos.OrderResponse> listOrders(AuthenticatedUser actor, int limit) {
        int safeLimit = Math.max(1, Math.min(limit, 100));
        List<OrderRow> rows = switch (actor.role()) {
            case ADMIN -> jdbc.sql("SELECT * FROM orders ORDER BY placed_at DESC LIMIT :limit")
                    .param("limit", safeLimit)
                    .query(this::mapOrderRow)
                    .list();
            case CUSTOMER -> jdbc.sql("""
                    SELECT * FROM orders WHERE customer_id = :customerId ORDER BY placed_at DESC LIMIT :limit
                    """)
                    .param("customerId", actor.userId())
                    .param("limit", safeLimit)
                    .query(this::mapOrderRow)
                    .list();
            case RESTAURANT -> jdbc.sql("""
                    SELECT * FROM orders WHERE restaurant_id = :restaurantId ORDER BY placed_at DESC LIMIT :limit
                    """)
                    .param("restaurantId", actor.actorId())
                    .param("limit", safeLimit)
                    .query(this::mapOrderRow)
                    .list();
            case RIDER -> jdbc.sql("""
                    SELECT * FROM orders WHERE assigned_rider_id = :riderId ORDER BY placed_at DESC LIMIT :limit
                    """)
                    .param("riderId", actor.actorId())
                    .param("limit", safeLimit)
                    .query(this::mapOrderRow)
                    .list();
        };
        return rows.stream().map(row -> toResponse(row, List.of())).toList();
    }

    public OrderDtos.OrderResponse updateStatus(
            UUID orderId,
            OrderDtos.UpdateOrderStatusRequest request,
            AuthenticatedUser actor
    ) {
        // Retry once if a rider was concurrently assigned between the pre-read and row lock.
        for (int attempt = 0; attempt < 2; attempt++) {
            OrderDtos.OrderResponse result = txTemplate.execute(txStatus ->
                    tryUpdateStatus(orderId, request, actor));
            if (result != null) {
                return result;
            }
        }
        throw AppException.conflict("CONCURRENT_MODIFICATION", "Order changed concurrently; please retry");
    }

    private OrderDtos.OrderResponse tryUpdateStatus(
            UUID orderId,
            OrderDtos.UpdateOrderStatusRequest request,
            AuthenticatedUser actor
    ) {
        UUID preReadRiderId = jdbc.sql("SELECT assigned_rider_id FROM orders WHERE id = :id")
                .param("id", orderId)
                .query((rs, rowNum) -> Optional.ofNullable(rs.getObject("assigned_rider_id", UUID.class)))
                .optional()
                .orElseThrow(() -> AppException.notFound("ORDER_NOT_FOUND", "Order not found"))
                .orElse(null);

        // Lock in canonical order (riders -> orders -> dispatch_offers) to prevent deadlocks with dispatch accept.
        if (preReadRiderId != null) {
            jdbc.sql("SELECT id FROM riders WHERE id = :riderId FOR UPDATE")
                    .param("riderId", preReadRiderId)
                    .query(UUID.class)
                    .optional();
        }

        OrderRow order = jdbc.sql("SELECT * FROM orders WHERE id = :id FOR UPDATE")
                .param("id", orderId)
                .query(this::mapOrderRow)
                .optional()
                .orElseThrow(() -> AppException.notFound("ORDER_NOT_FOUND", "Order not found"));

        if (!Objects.equals(preReadRiderId, order.assignedRiderId())) {
            return null; // Caller retries so locks are acquired in canonical order for the new rider.
        }

        enforceOwnershipForStatusUpdate(order, actor);
        boolean isAssignedRider = actor.role() == UserRole.RIDER
                && order.assignedRiderId() != null
                && order.assignedRiderId().equals(actor.actorId());

        OrderStatus target = request.status();
        OrderStateMachine.validateTransition(order.status(), target, order.paymentStatus(), actor.role(), isAssignedRider);

        String reason = request.reason() != null && !request.reason().isBlank() ? request.reason().trim() : null;
        applyTransition(order, target, reason);
        insertEvent(orderId, order.status(), target, actor.userId(), actor.role().toJson(), reason, Map.of());

        if (target == OrderStatus.READY) {
            enqueueDispatchOutbox(order);
        }
        publishStatusEventAfterCommit(orderId, target, order.assignedRiderId());

        return fetchOrderWithEvents(orderId);
    }

    private void applyTransition(OrderRow order, OrderStatus target, String reason) {
        switch (target) {
            case ACCEPTED -> jdbc.sql("""
                    UPDATE orders SET status = 'ACCEPTED', accepted_at = NOW(), updated_at = NOW()
                    WHERE id = :id
                    """)
                    .param("id", order.id())
                    .update();
            case READY -> jdbc.sql("""
                    UPDATE orders SET status = 'READY', ready_at = NOW(), updated_at = NOW()
                    WHERE id = :id
                    """)
                    .param("id", order.id())
                    .update();
            case PICKED_UP -> jdbc.sql("""
                    UPDATE orders SET status = 'PICKED_UP', picked_up_at = NOW(), updated_at = NOW()
                    WHERE id = :id
                    """)
                    .param("id", order.id())
                    .update();
            case DELIVERED -> {
                jdbc.sql("""
                        UPDATE orders SET status = 'DELIVERED', delivered_at = NOW(), updated_at = NOW()
                        WHERE id = :id
                        """)
                        .param("id", order.id())
                        .update();
                if (order.assignedRiderId() != null) {
                    decrementRiderLoad(order.assignedRiderId());
                    removeActiveOrderAfterCommit(order.assignedRiderId(), order.id());
                }
            }
            case CANCELLED -> {
                String nextPaymentStatus = order.paymentStatus() == PaymentStatus.PAID
                        ? PaymentStatus.REFUNDED.name()
                        : order.paymentStatus().name();
                jdbc.sql("""
                        UPDATE orders
                        SET status = 'CANCELLED',
                            payment_status = :paymentStatus,
                            cancel_reason = :reason,
                            cancelled_at = NOW(),
                            updated_at = NOW()
                        WHERE id = :id
                        """)
                        .param("id", order.id())
                        .param("paymentStatus", nextPaymentStatus)
                        .param("reason", reason)
                        .update();
                releaseOffersOnCancel(order);
            }
            case PLACED -> throw AppException.conflict("INVALID_STATE_TRANSITION", "Cannot transition back to PLACED");
        }
    }

    private void releaseOffersOnCancel(OrderRow order) {
        int supersededAccepted = jdbc.sql("""
                UPDATE dispatch_offers
                SET status = 'SUPERSEDED', responded_at = NOW()
                WHERE order_id = :orderId AND status = 'ACCEPTED'
                """)
                .param("orderId", order.id())
                .update();

        jdbc.sql("""
                UPDATE dispatch_offers
                SET status = 'SUPERSEDED', responded_at = NOW()
                WHERE order_id = :orderId AND status = 'OFFERED'
                """)
                .param("orderId", order.id())
                .update();

        if (order.assignedRiderId() != null && supersededAccepted > 0) {
            decrementRiderLoad(order.assignedRiderId());
            removeActiveOrderAfterCommit(order.assignedRiderId(), order.id());
        }
    }

    private void removeActiveOrderAfterCommit(UUID riderId, UUID orderId) {
        RedisGeoStore geoStore = geoStoreProvider.getIfAvailable();
        if (geoStore == null) {
            return;
        }
        Runnable cleanup = () -> {
            try {
                geoStore.removeActiveOrder(riderId, orderId);
            } catch (Exception ex) {
                log.warn("Failed to remove active order {} from rider {} in Redis", orderId, riderId, ex);
            }
        };
        if (TransactionSynchronizationManager.isSynchronizationActive()) {
            TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
                @Override
                public void afterCommit() {
                    cleanup.run();
                }
            });
        } else {
            cleanup.run();
        }
    }

    private void publishStatusEventAfterCommit(UUID orderId, OrderStatus status, UUID riderId) {
        RedisGeoStore geoStore = geoStoreProvider.getIfAvailable();
        if (geoStore == null) {
            return;
        }
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("type", "status");
        payload.put("order_id", orderId.toString());
        payload.put("status", status.name());
        if (riderId != null) {
            payload.put("rider_id", riderId.toString());
        }
        payload.put("timestamp", Instant.now().toString());
        String json = writeJson(payload);

        Runnable publish = () -> {
            try {
                geoStore.publishOrderEvent(orderId, json);
            } catch (Exception ex) {
                log.warn("Failed to publish status event for order {}", orderId, ex);
            }
        };
        if (TransactionSynchronizationManager.isSynchronizationActive()) {
            TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
                @Override
                public void afterCommit() {
                    publish.run();
                }
            });
        } else {
            publish.run();
        }
    }

    private void decrementRiderLoad(UUID riderId) {
        jdbc.sql("""
                UPDATE riders
                SET active_order_count = GREATEST(active_order_count - 1, 0)
                WHERE id = :riderId
                """)
                .param("riderId", riderId)
                .update();
    }

    private void enqueueDispatchOutbox(OrderRow order) {
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("order_id", order.id().toString());
        payload.put("restaurant_id", order.restaurantId().toString());
        payload.put("pickup_lat", order.pickupLat());
        payload.put("pickup_lng", order.pickupLng());
        payload.put("pickup_geohash", order.pickupGeohash());
        payload.put("surge_multiplier", order.surgeMultiplier().doubleValue());
        payload.put("attempt", 1);

        jdbc.sql("""
                INSERT INTO outbox_events (topic, aggregate_id, payload)
                VALUES (:topic, :aggregateId, CAST(:payload AS jsonb))
                """)
                .param("topic", TOPIC_DISPATCH_ORDER)
                .param("aggregateId", order.id())
                .param("payload", writeJson(payload))
                .update();
    }

    private BigDecimal resolveSurgeMultiplier(String geohash) {
        SurgeService surgeService = surgeServiceProvider.getIfAvailable();
        if (surgeService == null) {
            return BigDecimal.ONE.setScale(2, RoundingMode.HALF_UP);
        }
        try {
            return surgeService.getMultiplierForZone(geohash);
        } catch (Exception ex) {
            log.debug("Surge lookup failed for zone {}; defaulting to 1.00", geohash, ex);
            return BigDecimal.ONE.setScale(2, RoundingMode.HALF_UP);
        }
    }

    private void insertEvent(
            UUID orderId,
            OrderStatus fromStatus,
            OrderStatus toStatus,
            UUID actorId,
            String actorRole,
            String note,
            Map<String, Object> metadata
    ) {
        jdbc.sql("""
                INSERT INTO order_events (order_id, from_status, to_status, actor_id, actor_role, note, metadata)
                VALUES (:orderId, :fromStatus, :toStatus, :actorId, :actorRole, :note, CAST(:metadata AS jsonb))
                """)
                .param("orderId", orderId)
                .param("fromStatus", fromStatus != null ? fromStatus.name() : null)
                .param("toStatus", toStatus.name())
                .param("actorId", actorId)
                .param("actorRole", actorRole)
                .param("note", note)
                .param("metadata", writeJson(metadata != null ? metadata : Map.of()))
                .update();
    }

    private void enforceViewAccess(OrderRow order, AuthenticatedUser actor) {
        boolean allowed = switch (actor.role()) {
            case ADMIN -> true;
            case CUSTOMER -> order.customerId().equals(actor.userId());
            case RESTAURANT -> order.restaurantId().equals(actor.actorId());
            case RIDER -> order.assignedRiderId() != null && order.assignedRiderId().equals(actor.actorId());
        };
        if (!allowed) {
            throw AppException.forbidden("ORDER_ACCESS_DENIED", "You do not have permission to view this order");
        }
    }

    private void enforceOwnershipForStatusUpdate(OrderRow order, AuthenticatedUser actor) {
        boolean ownsOrder = switch (actor.role()) {
            case ADMIN -> true;
            case CUSTOMER -> order.customerId().equals(actor.userId());
            case RESTAURANT -> order.restaurantId().equals(actor.actorId());
            case RIDER -> order.assignedRiderId() != null && order.assignedRiderId().equals(actor.actorId());
        };
        if (!ownsOrder) {
            throw AppException.forbidden("ORDER_ACCESS_DENIED", "You do not have permission to update this order");
        }
    }

    private OrderDtos.OrderResponse fetchOrderWithEvents(UUID orderId) {
        OrderRow row = findOrder(orderId);
        return toResponse(row, findEvents(orderId));
    }

    private OrderRow findOrder(UUID orderId) {
        return jdbc.sql("SELECT * FROM orders WHERE id = :id")
                .param("id", orderId)
                .query(this::mapOrderRow)
                .optional()
                .orElseThrow(() -> AppException.notFound("ORDER_NOT_FOUND", "Order not found"));
    }

    private List<OrderDtos.OrderEventResponse> findEvents(UUID orderId) {
        return jdbc.sql("""
                SELECT id, from_status, to_status, actor_id, actor_role, note, created_at
                FROM order_events
                WHERE order_id = :orderId
                ORDER BY created_at ASC, id ASC
                """)
                .param("orderId", orderId)
                .query((rs, rowNum) -> new OrderDtos.OrderEventResponse(
                        rs.getLong("id"),
                        rs.getString("from_status"),
                        rs.getString("to_status"),
                        rs.getObject("actor_id", UUID.class),
                        rs.getString("actor_role"),
                        rs.getString("note"),
                        toInstant(rs.getTimestamp("created_at"))
                ))
                .list();
    }

    private RestaurantCoords findRestaurant(UUID restaurantId) {
        return jdbc.sql("SELECT id, lat, lng, geohash FROM restaurants WHERE id = :id")
                .param("id", restaurantId)
                .query((rs, rowNum) -> new RestaurantCoords(
                        rs.getObject("id", UUID.class),
                        rs.getDouble("lat"),
                        rs.getDouble("lng"),
                        rs.getString("geohash")
                ))
                .optional()
                .orElseThrow(() -> AppException.notFound("RESTAURANT_NOT_FOUND", "Restaurant not found"));
    }

    private Optional<IdempotencyRow> findIdempotencyKey(UUID userId, String key) {
        return jdbc.sql("""
                SELECT request_hash, response_body::text AS response_body
                FROM idempotency_keys
                WHERE user_id = :userId AND idem_key = :idemKey
                """)
                .param("userId", userId)
                .param("idemKey", key)
                .query((rs, rowNum) -> new IdempotencyRow(
                        rs.getString("request_hash"),
                        rs.getString("response_body")
                ))
                .optional();
    }

    static String validateIdempotencyKey(String key) {
        if (key == null || key.isBlank()) {
            throw AppException.badRequest("MISSING_IDEMPOTENCY_KEY", "Idempotency-Key header is required");
        }
        String trimmed = key.trim();
        if (trimmed.length() > 255) {
            throw AppException.badRequest("INVALID_IDEMPOTENCY_KEY", "Idempotency-Key must be at most 255 characters");
        }
        return trimmed;
    }

    static List<OrderDtos.OrderItemResponse> normalizeItems(List<OrderDtos.OrderItemRequest> rawItems) {
        if (rawItems == null || rawItems.isEmpty()) {
            return List.of();
        }
        return rawItems.stream()
                .map(i -> new OrderDtos.OrderItemResponse(
                        i.name().trim(),
                        i.effectiveQty(),
                        i.price().setScale(2, RoundingMode.HALF_UP)
                ))
                .toList();
    }

    static BigDecimal computeSubtotal(List<OrderDtos.OrderItemResponse> items, BigDecimal explicitTotal) {
        if (!items.isEmpty()) {
            return items.stream()
                    .map(i -> i.price().multiply(BigDecimal.valueOf(i.qty())))
                    .reduce(BigDecimal.ZERO, BigDecimal::add)
                    .setScale(2, RoundingMode.HALF_UP);
        }
        if (explicitTotal == null || explicitTotal.compareTo(BigDecimal.ZERO) <= 0) {
            throw AppException.badRequest(
                    "VALIDATION_ERROR",
                    "Provide either non-empty items or a positive total"
            );
        }
        return explicitTotal.setScale(2, RoundingMode.HALF_UP);
    }

    static ResolvedDropoff resolveDropoffInput(OrderDtos.CreateOrderRequest request) {
        if (request.dropoff() != null) {
            return new ResolvedDropoff(request.dropoff().lat(), request.dropoff().lng());
        }
        boolean hasLat = request.dropoffLat() != null;
        boolean hasLng = request.dropoffLng() != null;
        if (hasLat != hasLng) {
            throw AppException.badRequest(
                    "VALIDATION_ERROR",
                    "Both dropoff_lat and dropoff_lng must be provided together"
            );
        }
        return new ResolvedDropoff(request.dropoffLat(), request.dropoffLng());
    }

    static String computeRequestHash(
            UUID restaurantId,
            List<OrderDtos.OrderItemResponse> items,
            BigDecimal subtotal,
            ResolvedDropoff dropoff
    ) {
        StringBuilder canonical = new StringBuilder();
        canonical.append(restaurantId).append('|').append(subtotal.toPlainString()).append('|')
                .append(dropoff.lat()).append(',').append(dropoff.lng()).append('|');
        items.stream()
                .sorted(Comparator.comparing(OrderDtos.OrderItemResponse::name)
                        .thenComparingInt(OrderDtos.OrderItemResponse::qty)
                        .thenComparing(OrderDtos.OrderItemResponse::price))
                .forEach(item -> canonical.append(item.name())
                        .append(':').append(item.qty())
                        .append(':').append(item.price().toPlainString())
                        .append(';'));
        try {
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            byte[] hash = digest.digest(canonical.toString().getBytes(StandardCharsets.UTF_8));
            return HexFormat.of().formatHex(hash);
        } catch (NoSuchAlgorithmException ex) {
            throw new IllegalStateException("SHA-256 unavailable", ex);
        }
    }

    private OrderRow mapOrderRow(ResultSet rs, int rowNum) throws SQLException {
        return new OrderRow(
                rs.getObject("id", UUID.class),
                rs.getObject("customer_id", UUID.class),
                rs.getObject("restaurant_id", UUID.class),
                rs.getObject("assigned_rider_id", UUID.class),
                OrderStatus.valueOf(rs.getString("status")),
                PaymentStatus.valueOf(rs.getString("payment_status")),
                rs.getBigDecimal("subtotal"),
                rs.getBigDecimal("surge_multiplier"),
                rs.getBigDecimal("total"),
                rs.getString("items"),
                rs.getDouble("pickup_lat"),
                rs.getDouble("pickup_lng"),
                rs.getDouble("dropoff_lat"),
                rs.getDouble("dropoff_lng"),
                rs.getString("pickup_geohash"),
                rs.getObject("batch_id", UUID.class),
                (Integer) rs.getObject("eta_seconds"),
                rs.getString("cancel_reason"),
                toInstant(rs.getTimestamp("placed_at")),
                toInstant(rs.getTimestamp("accepted_at")),
                toInstant(rs.getTimestamp("ready_at")),
                toInstant(rs.getTimestamp("picked_up_at")),
                toInstant(rs.getTimestamp("delivered_at")),
                toInstant(rs.getTimestamp("cancelled_at"))
        );
    }

    private OrderDtos.OrderResponse toResponse(OrderRow row, List<OrderDtos.OrderEventResponse> events) {
        return new OrderDtos.OrderResponse(
                row.id(),
                row.status(),
                row.total(),
                row.paymentStatus(),
                row.subtotal(),
                row.surgeMultiplier(),
                row.customerId(),
                row.restaurantId(),
                row.assignedRiderId(),
                readItemsJson(row.itemsJson()),
                new OrderDtos.GeoPoint(row.pickupLat(), row.pickupLng()),
                new OrderDtos.GeoPoint(row.dropoffLat(), row.dropoffLng()),
                row.etaSeconds(),
                row.batchId(),
                row.cancelReason(),
                row.placedAt(),
                row.acceptedAt(),
                row.readyAt(),
                row.pickedUpAt(),
                row.deliveredAt(),
                row.cancelledAt(),
                events
        );
    }

    private String writeJson(Object value) {
        try {
            return objectMapper.writeValueAsString(value);
        } catch (JsonProcessingException ex) {
            throw new IllegalStateException("Failed to serialize JSON", ex);
        }
    }

    private List<OrderDtos.OrderItemResponse> readItemsJson(String json) {
        if (json == null || json.isBlank()) {
            return List.of();
        }
        try {
            return objectMapper.readValue(json, ITEMS_TYPE);
        } catch (JsonProcessingException ex) {
            return List.of();
        }
    }

    private OrderDtos.OrderResponse readOrderResponseJson(String json) {
        try {
            return objectMapper.readValue(json, OrderDtos.OrderResponse.class);
        } catch (JsonProcessingException ex) {
            throw new IllegalStateException("Failed to deserialize stored idempotency response", ex);
        }
    }

    private static Instant toInstant(Timestamp ts) {
        return ts != null ? ts.toInstant() : null;
    }

    private static double clampLat(double lat) {
        return Math.max(-89.9, Math.min(89.9, lat));
    }

    private static double clampLng(double lng) {
        return Math.max(-179.9, Math.min(179.9, lng));
    }

    record ResolvedDropoff(Double lat, Double lng) {}

    private record RestaurantCoords(UUID id, double lat, double lng, String geohash) {}

    private record IdempotencyRow(String requestHash, String responseBody) {}

    private record OrderRow(
            UUID id,
            UUID customerId,
            UUID restaurantId,
            UUID assignedRiderId,
            OrderStatus status,
            PaymentStatus paymentStatus,
            BigDecimal subtotal,
            BigDecimal surgeMultiplier,
            BigDecimal total,
            String itemsJson,
            double pickupLat,
            double pickupLng,
            double dropoffLat,
            double dropoffLng,
            String pickupGeohash,
            UUID batchId,
            Integer etaSeconds,
            String cancelReason,
            Instant placedAt,
            Instant acceptedAt,
            Instant readyAt,
            Instant pickedUpAt,
            Instant deliveredAt,
            Instant cancelledAt
    ) {}
}
