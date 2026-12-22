package com.tomato.live.dispatch;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.tomato.live.auth.AuthenticatedUser;
import com.tomato.live.auth.UserRole;
import com.tomato.live.common.AppException;
import com.tomato.live.common.GeoUtils;
import com.tomato.live.config.AppProperties;
import com.tomato.live.location.RedisGeoStore;
import com.tomato.live.order.OrderService;
import com.tomato.live.order.OrderStatus;
import java.sql.Timestamp;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * Core dispatch engine enforcing 3-layer concurrency safety:
 *   1. Redis lease lock per order (reduces redundant parallel worker effort)
 *   2. Canonical Postgres row-lock ordering: riders -> orders -> dispatch_offers (deadlock-free)
 *   3. Database constraints: partial unique index uniq_active_offer_per_order + CHECK(active_order_count <= capacity)
 */
@Service
public class DispatchService {

    private static final Logger log = LoggerFactory.getLogger(DispatchService.class);
    private static final Duration DISPATCH_LEASE_TTL = Duration.ofSeconds(5);
    private static final int DEFAULT_OFFER_TTL_SECONDS = 30;
    private static final long DEFAULT_RETRY_DELAY_MS = 2000L;
    private static final List<Double> DEFAULT_SEARCH_RADII_KM = List.of(3.0, 6.0, 10.0);
    private static final int GEO_CANDIDATE_LIMIT = 50;

    private final JdbcClient jdbc;
    private final TransactionTemplate txTemplate;
    private final RedisGeoStore geoStore;
    private final DispatchQueueSupport queueSupport;
    private final ObjectMapper objectMapper;
    private final Clock clock;
    private final int offerTtlSeconds;
    private final List<Double> searchRadiiKm;
    private final long retryDelayMs;

    public DispatchService(
            JdbcClient jdbc,
            TransactionTemplate txTemplate,
            RedisGeoStore geoStore,
            DispatchQueueSupport queueSupport,
            ObjectMapper objectMapper,
            AppProperties properties,
            Clock clock
    ) {
        this.jdbc = jdbc;
        this.txTemplate = txTemplate;
        this.geoStore = geoStore;
        this.queueSupport = queueSupport;
        this.objectMapper = objectMapper;
        this.clock = clock;

        AppProperties.Dispatch cfg = properties.dispatch();
        this.offerTtlSeconds = (cfg != null && cfg.offerTtlSeconds() > 0)
                ? cfg.offerTtlSeconds()
                : DEFAULT_OFFER_TTL_SECONDS;
        this.searchRadiiKm = (cfg != null && cfg.searchRadiiKm() != null && !cfg.searchRadiiKm().isEmpty())
                ? cfg.searchRadiiKm()
                : DEFAULT_SEARCH_RADII_KM;
        this.retryDelayMs = (cfg != null && cfg.retryDelayMs() > 0)
                ? cfg.retryDelayMs()
                : DEFAULT_RETRY_DELAY_MS;
    }

    public DispatchOutcome dispatchOrder(UUID orderId) {
        Optional<String> lease = queueSupport.acquireOrderLease(orderId, DISPATCH_LEASE_TTL);
        if (lease.isEmpty()) {
            return DispatchOutcome.LOCKED_BY_OTHER;
        }
        String leaseToken = lease.get();
        try {
            return doDispatchOrder(orderId);
        } finally {
            queueSupport.releaseOrderLease(orderId, leaseToken);
        }
    }

    private DispatchOutcome doDispatchOrder(UUID orderId) {
        Instant now = clock.instant();
        OrderSnapshot order = findOrderSnapshot(orderId).orElse(null);
        if (order == null) {
            queueSupport.cancelRetry(orderId);
            return DispatchOutcome.ORDER_NOT_FOUND;
        }
        if (order.status() != OrderStatus.READY) {
            queueSupport.cancelRetry(orderId);
            return DispatchOutcome.NOT_READY;
        }
        if (order.assignedRiderId() != null) {
            queueSupport.cancelRetry(orderId);
            return DispatchOutcome.ALREADY_ASSIGNED;
        }
        if (hasActiveOffer(orderId, now)) {
            queueSupport.cancelRetry(orderId);
            return DispatchOutcome.ALREADY_OFFERED;
        }

        Set<UUID> excludedRiders = findExcludedRiderIds(orderId, now);
        Optional<ChosenCandidate> chosen = findBestCandidateAcrossRadii(order, excludedRiders, now);
        if (chosen.isEmpty()) {
            queueSupport.scheduleRetry(orderId, now.plusMillis(retryDelayMs));
            log.debug("No eligible rider found for order {}; scheduled retry in {}ms", orderId, retryDelayMs);
            return DispatchOutcome.NO_RIDER_AVAILABLE;
        }

        ChosenCandidate candidate = chosen.get();
        OfferCreationResult created = createOfferAtomically(orderId, candidate, now);
        if (created.outcome() == DispatchOutcome.OFFERED) {
            queueSupport.cancelRetry(orderId);
            publishEventSafely(orderId, new DispatchDtos.DispatchStatusEvent(
                    "offer_sent",
                    orderId,
                    candidate.riderId(),
                    created.offerId(),
                    "OFFERED",
                    null,
                    now
            ));
            log.info("Offered order {} to rider {} (offer={}, attempt={}, dist={}km, batched={})",
                    orderId, candidate.riderId(), created.offerId(), created.attemptNo(),
                    String.format("%.2f", candidate.distanceKm()), candidate.isBatched());
        } else if (created.outcome() == DispatchOutcome.NO_RIDER_AVAILABLE) {
            queueSupport.scheduleRetry(orderId, now.plusMillis(retryDelayMs));
        }
        return created.outcome();
    }

    public DispatchDtos.RiderOffersResponse getRiderOffers(UUID riderId, AuthenticatedUser actor) {
        authorizeRiderAccess(riderId, actor);
        Instant now = clock.instant();

        List<DispatchDtos.RiderOfferItem> items = jdbc.sql("""
                SELECT id, order_id, attempt_no, distance_km, is_batched, expires_at
                FROM dispatch_offers
                WHERE rider_id = :riderId
                  AND status = 'OFFERED'
                  AND expires_at > :now
                ORDER BY offered_at ASC
                """)
                .param("riderId", riderId)
                .param("now", Timestamp.from(now))
                .query((rs, rowNum) -> new DispatchDtos.RiderOfferItem(
                        rs.getObject("id", UUID.class),
                        rs.getObject("order_id", UUID.class),
                        rs.getInt("attempt_no"),
                        (Double) rs.getObject("distance_km"),
                        rs.getBoolean("is_batched"),
                        rs.getTimestamp("expires_at").toInstant()
                ))
                .list();

        return new DispatchDtos.RiderOffersResponse(items);
    }

    public DispatchDtos.AcceptOfferResponse acceptOffer(UUID riderId, UUID offerId, AuthenticatedUser actor) {
        authorizeRiderAccess(riderId, actor);

        OfferRef ref = findOfferRef(offerId)
                .orElseThrow(() -> AppException.notFound("OFFER_NOT_FOUND", "Dispatch offer not found"));
        if (!ref.riderId().equals(riderId)) {
            throw AppException.forbidden("OFFER_ACCESS_DENIED", "This offer does not belong to you");
        }

        Instant now = clock.instant();
        AcceptTxResult txResult = txTemplate.execute(txStatus ->
                executeAcceptTx(riderId, offerId, ref.orderId(), actor, now));

        if (txResult == null) {
            throw AppException.conflict("CONCURRENT_MODIFICATION", "Offer state changed concurrently; please retry");
        }
        if (txResult.error() != null) {
            // Thrown OUTSIDE the transaction so any lazy EXPIRED state change + outbox row commits first.
            throw txResult.error();
        }

        DispatchDtos.AcceptOfferResponse response = txResult.response();
        try {
            geoStore.addActiveOrder(riderId, response.orderId());
        } catch (Exception ex) {
            log.warn("Failed to register active order {} for rider {} in Redis", response.orderId(), riderId, ex);
        }
        queueSupport.cancelRetry(response.orderId());
        publishEventSafely(response.orderId(), new DispatchDtos.DispatchStatusEvent(
                "rider_assigned",
                response.orderId(),
                riderId,
                offerId,
                "ACCEPTED",
                response.etaSeconds(),
                now
        ));
        return response;
    }

    private AcceptTxResult executeAcceptTx(
            UUID riderId,
            UUID offerId,
            UUID orderId,
            AuthenticatedUser actor,
            Instant now
    ) {
        // Canonical lock order: riders -> orders -> dispatch_offers (matches OrderService).
        RiderLockRow rider = jdbc.sql("""
                SELECT id, capacity, active_order_count, is_online
                FROM riders
                WHERE id = :riderId
                FOR UPDATE
                """)
                .param("riderId", riderId)
                .query((rs, rowNum) -> new RiderLockRow(
                        rs.getObject("id", UUID.class),
                        rs.getInt("capacity"),
                        rs.getInt("active_order_count"),
                        rs.getBoolean("is_online")
                ))
                .optional()
                .orElseThrow(() -> AppException.notFound("RIDER_NOT_FOUND", "Rider not found"));

        OrderSnapshot order = jdbc.sql("""
                SELECT id, status, assigned_rider_id, pickup_lat, pickup_lng, dropoff_lat, dropoff_lng
                FROM orders
                WHERE id = :orderId
                FOR UPDATE
                """)
                .param("orderId", orderId)
                .query((rs, rowNum) -> new OrderSnapshot(
                        rs.getObject("id", UUID.class),
                        OrderStatus.valueOf(rs.getString("status")),
                        rs.getObject("assigned_rider_id", UUID.class),
                        rs.getDouble("pickup_lat"),
                        rs.getDouble("pickup_lng"),
                        rs.getDouble("dropoff_lat"),
                        rs.getDouble("dropoff_lng")
                ))
                .optional()
                .orElseThrow(() -> AppException.notFound("ORDER_NOT_FOUND", "Order not found"));

        OfferLockRow offer = jdbc.sql("""
                SELECT id, order_id, rider_id, status, expires_at, attempt_no, is_batched
                FROM dispatch_offers
                WHERE id = :offerId
                FOR UPDATE
                """)
                .param("offerId", offerId)
                .query((rs, rowNum) -> new OfferLockRow(
                        rs.getObject("id", UUID.class),
                        rs.getObject("order_id", UUID.class),
                        rs.getObject("rider_id", UUID.class),
                        rs.getString("status"),
                        rs.getTimestamp("expires_at").toInstant(),
                        rs.getInt("attempt_no"),
                        rs.getBoolean("is_batched")
                ))
                .optional()
                .orElseThrow(() -> AppException.notFound("OFFER_NOT_FOUND", "Dispatch offer not found"));

        if (!offer.riderId().equals(riderId)) {
            return AcceptTxResult.fail(AppException.forbidden("OFFER_ACCESS_DENIED", "This offer does not belong to you"));
        }

        if (!"OFFERED".equals(offer.status())) {
            String code = switch (offer.status()) {
                case "EXPIRED" -> "OFFER_EXPIRED";
                case "ACCEPTED" -> "OFFER_ALREADY_ACCEPTED";
                default -> "OFFER_NO_LONGER_ACTIVE";
            };
            return AcceptTxResult.fail(AppException.conflict(code, "Offer is in status " + offer.status()));
        }

        if (!offer.expiresAt().isAfter(now)) {
            jdbc.sql("""
                    UPDATE dispatch_offers
                    SET status = 'EXPIRED', responded_at = :now
                    WHERE id = :offerId AND status = 'OFFERED'
                    """)
                    .param("now", Timestamp.from(now))
                    .param("offerId", offerId)
                    .update();
            if (order.status() == OrderStatus.READY && order.assignedRiderId() == null) {
                enqueueRedispatch(orderId, offer.attemptNo() + 1);
            }
            return AcceptTxResult.fail(AppException.conflict(
                    "OFFER_EXPIRED",
                    "Offer expired before acceptance; order is being re-dispatched"
            ));
        }

        if (order.status() != OrderStatus.READY) {
            return AcceptTxResult.fail(AppException.conflict(
                    "ORDER_NOT_DISPATCHABLE",
                    "Order is no longer READY (current status: " + order.status() + ")"
            ));
        }
        if (order.assignedRiderId() != null) {
            return AcceptTxResult.fail(AppException.conflict("ORDER_ALREADY_ASSIGNED", "Order already has an assigned rider"));
        }
        if (rider.activeOrderCount() >= rider.capacity()) {
            return AcceptTxResult.fail(new AppException(
                    HttpStatus.CONFLICT,
                    "RIDER_AT_CAPACITY",
                    "Rider has reached maximum concurrent order capacity",
                    Map.of("capacity", rider.capacity(), "active_order_count", rider.activeOrderCount())
            ));
        }

        // Safe under the rider row lock acquired above: serializes batching against sibling updates.
        Optional<BatchingScorer.ActiveOrderRoute> siblingOrder = rider.activeOrderCount() > 0
                ? findActiveOrderRoute(riderId, orderId)
                : Optional.empty();
        UUID assignedBatchId = null;
        boolean batched = false;
        int etaSeconds = estimateInitialEta(riderId, order, now);

        if (siblingOrder.isPresent()) {
            BatchingScorer.ActiveOrderRoute sibling = siblingOrder.get();
            BatchingScorer.OrderRoute incoming = new BatchingScorer.OrderRoute(
                    order.pickupLat(), order.pickupLng(), order.dropoffLat(), order.dropoffLng()
            );
            BatchingScorer.BatchDecision decision = BatchingScorer.evaluate(sibling, incoming);
            assignedBatchId = sibling.batchId() != null ? sibling.batchId() : UUID.randomUUID();
            batched = true;
            if (decision.combinedRouteKm() > 0) {
                etaSeconds = GeoUtils.estimateEtaSeconds(decision.combinedRouteKm(), null);
            }
        }

        try {
            int offerUpdated = jdbc.sql("""
                    UPDATE dispatch_offers
                    SET status = 'ACCEPTED', responded_at = :now
                    WHERE id = :offerId AND status = 'OFFERED'
                    """)
                    .param("now", Timestamp.from(now))
                    .param("offerId", offerId)
                    .update();

            int orderUpdated = jdbc.sql("""
                    UPDATE orders
                    SET assigned_rider_id = :riderId,
                        eta_seconds = :etaSeconds,
                        batch_id = :batchId,
                        updated_at = :now
                    WHERE id = :orderId
                      AND assigned_rider_id IS NULL
                      AND status = 'READY'
                    """)
                    .param("riderId", riderId)
                    .param("etaSeconds", etaSeconds)
                    .param("batchId", assignedBatchId)
                    .param("now", Timestamp.from(now))
                    .param("orderId", orderId)
                    .update();

            if (batched && siblingOrder.isPresent()) {
                jdbc.sql("""
                        UPDATE orders
                        SET batch_id = :batchId, updated_at = :now
                        WHERE id = :siblingId AND assigned_rider_id = :riderId
                        """)
                        .param("batchId", assignedBatchId)
                        .param("now", Timestamp.from(now))
                        .param("siblingId", siblingOrder.get().orderId())
                        .param("riderId", riderId)
                        .update();
            }

            int riderUpdated = jdbc.sql("""
                    UPDATE riders
                    SET active_order_count = active_order_count + 1
                    WHERE id = :riderId
                      AND active_order_count < capacity
                    """)
                    .param("riderId", riderId)
                    .update();

            if (offerUpdated != 1 || orderUpdated != 1 || riderUpdated != 1) {
                throw AppException.conflict("ASSIGNMENT_CONFLICT", "Concurrent assignment conflict detected");
            }
        } catch (DataIntegrityViolationException ex) {
            return AcceptTxResult.fail(AppException.conflict(
                    "ASSIGNMENT_CONFLICT",
                    "Database integrity constraint prevented double assignment or over-capacity"
            ));
        }

        Map<String, Object> acceptMeta = new LinkedHashMap<>();
        acceptMeta.put("offer_id", offerId.toString());
        acceptMeta.put("rider_id", riderId.toString());
        acceptMeta.put("eta_seconds", etaSeconds);
        acceptMeta.put("is_batched", batched);
        if (assignedBatchId != null) {
            acceptMeta.put("batch_id", assignedBatchId.toString());
        }
        insertOrderEvent(
                orderId,
                OrderStatus.READY,
                actor.userId(),
                actor.role().toJson(),
                batched ? "Rider accepted batched dispatch offer" : "Rider accepted dispatch offer",
                acceptMeta
        );

        return AcceptTxResult.ok(new DispatchDtos.AcceptOfferResponse(
                offerId, orderId, riderId, "ACCEPTED", etaSeconds, batched, assignedBatchId, now
        ));
    }

    public DispatchDtos.RejectOfferResponse rejectOffer(UUID riderId, UUID offerId, AuthenticatedUser actor) {
        authorizeRiderAccess(riderId, actor);
        OfferRef ref = findOfferRef(offerId)
                .orElseThrow(() -> AppException.notFound("OFFER_NOT_FOUND", "Dispatch offer not found"));
        if (!ref.riderId().equals(riderId)) {
            throw AppException.forbidden("OFFER_ACCESS_DENIED", "This offer does not belong to you");
        }

        Instant now = clock.instant();
        DispatchDtos.RejectOfferResponse response = txTemplate.execute(txStatus -> {
            // Canonical lock order: riders -> orders -> dispatch_offers.
            jdbc.sql("SELECT id FROM riders WHERE id = :riderId FOR UPDATE")
                    .param("riderId", riderId)
                    .query(UUID.class)
                    .optional();

            OrderSnapshot order = jdbc.sql("""
                    SELECT id, status, assigned_rider_id, pickup_lat, pickup_lng, dropoff_lat, dropoff_lng
                    FROM orders
                    WHERE id = :orderId
                    FOR UPDATE
                    """)
                    .param("orderId", ref.orderId())
                    .query((rs, rowNum) -> new OrderSnapshot(
                            rs.getObject("id", UUID.class),
                            OrderStatus.valueOf(rs.getString("status")),
                            rs.getObject("assigned_rider_id", UUID.class),
                            rs.getDouble("pickup_lat"),
                            rs.getDouble("pickup_lng"),
                            rs.getDouble("dropoff_lat"),
                            rs.getDouble("dropoff_lng")
                    ))
                    .optional()
                    .orElseThrow(() -> AppException.notFound("ORDER_NOT_FOUND", "Order not found"));

            OfferLockRow offer = jdbc.sql("""
                    SELECT id, order_id, rider_id, status, expires_at, attempt_no, is_batched
                    FROM dispatch_offers
                    WHERE id = :offerId
                    FOR UPDATE
                    """)
                    .param("offerId", offerId)
                    .query((rs, rowNum) -> new OfferLockRow(
                            rs.getObject("id", UUID.class),
                            rs.getObject("order_id", UUID.class),
                            rs.getObject("rider_id", UUID.class),
                            rs.getString("status"),
                            rs.getTimestamp("expires_at").toInstant(),
                            rs.getInt("attempt_no"),
                            rs.getBoolean("is_batched")
                    ))
                    .optional()
                    .orElseThrow(() -> AppException.notFound("OFFER_NOT_FOUND", "Dispatch offer not found"));

            if (!"OFFERED".equals(offer.status())) {
                throw AppException.conflict("OFFER_NO_LONGER_ACTIVE", "Offer is in status " + offer.status());
            }

            jdbc.sql("""
                    UPDATE dispatch_offers
                    SET status = 'REJECTED', responded_at = :now
                    WHERE id = :offerId AND status = 'OFFERED'
                    """)
                    .param("now", Timestamp.from(now))
                    .param("offerId", offerId)
                    .update();

            if (order.status() == OrderStatus.READY && order.assignedRiderId() == null) {
                enqueueRedispatch(order.id(), offer.attemptNo() + 1);
            }
            insertOrderEvent(
                    order.id(),
                    OrderStatus.READY,
                    actor.userId(),
                    actor.role().toJson(),
                    "Rider rejected dispatch offer",
                    Map.of("offer_id", offerId.toString(), "rider_id", riderId.toString())
            );
            return new DispatchDtos.RejectOfferResponse(offerId, order.id(), riderId, "REJECTED", now);
        });

        return response;
    }

    public void enqueueRedispatch(UUID orderId, int attempt) {
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("order_id", orderId.toString());
        payload.put("attempt", attempt);
        jdbc.sql("""
                INSERT INTO outbox_events (topic, aggregate_id, payload)
                VALUES (:topic, :aggregateId, CAST(:payload AS jsonb))
                """)
                .param("topic", OrderService.TOPIC_DISPATCH_ORDER)
                .param("aggregateId", orderId)
                .param("payload", writeJson(payload))
                .update();
    }

    private OfferCreationResult createOfferAtomically(UUID orderId, ChosenCandidate candidate, Instant now) {
        Instant expiresAt = now.plusSeconds(offerTtlSeconds);
        try {
            return txTemplate.execute(txStatus -> {
                // Canonical lock order: riders -> orders -> dispatch_offers.
                RiderLockRow rider = jdbc.sql("""
                        SELECT id, capacity, active_order_count, is_online
                        FROM riders
                        WHERE id = :riderId
                        FOR UPDATE
                        """)
                        .param("riderId", candidate.riderId())
                        .query((rs, rowNum) -> new RiderLockRow(
                                rs.getObject("id", UUID.class),
                                rs.getInt("capacity"),
                                rs.getInt("active_order_count"),
                                rs.getBoolean("is_online")
                        ))
                        .optional()
                        .orElse(null);

                if (rider == null || !rider.online() || rider.activeOrderCount() >= rider.capacity()) {
                    return OfferCreationResult.of(DispatchOutcome.NO_RIDER_AVAILABLE);
                }

                // Re-check open offers under the rider row lock so parallel workers cannot flood one rider.
                Integer openOffers = jdbc.sql("""
                        SELECT COUNT(*)
                        FROM dispatch_offers
                        WHERE rider_id = :riderId
                          AND status = 'OFFERED'
                          AND expires_at > :now
                        """)
                        .param("riderId", candidate.riderId())
                        .param("now", Timestamp.from(now))
                        .query(Integer.class)
                        .single();
                if (openOffers != null && openOffers >= (rider.capacity() - rider.activeOrderCount())) {
                    return OfferCreationResult.of(DispatchOutcome.NO_RIDER_AVAILABLE);
                }

                OrderSnapshot order = jdbc.sql("""
                        SELECT id, status, assigned_rider_id, pickup_lat, pickup_lng, dropoff_lat, dropoff_lng
                        FROM orders
                        WHERE id = :orderId
                        FOR UPDATE
                        """)
                        .param("orderId", orderId)
                        .query((rs, rowNum) -> new OrderSnapshot(
                                rs.getObject("id", UUID.class),
                                OrderStatus.valueOf(rs.getString("status")),
                                rs.getObject("assigned_rider_id", UUID.class),
                                rs.getDouble("pickup_lat"),
                                rs.getDouble("pickup_lng"),
                                rs.getDouble("dropoff_lat"),
                                rs.getDouble("dropoff_lng")
                        ))
                        .optional()
                        .orElse(null);

                if (order == null) {
                    return OfferCreationResult.of(DispatchOutcome.ORDER_NOT_FOUND);
                }
                if (order.status() != OrderStatus.READY) {
                    return OfferCreationResult.of(DispatchOutcome.NOT_READY);
                }
                if (order.assignedRiderId() != null) {
                    return OfferCreationResult.of(DispatchOutcome.ALREADY_ASSIGNED);
                }

                // Expire any overdue OFFERED row on this order before inserting the replacement.
                jdbc.sql("""
                        UPDATE dispatch_offers
                        SET status = 'EXPIRED', responded_at = :now
                        WHERE order_id = :orderId
                          AND status = 'OFFERED'
                          AND expires_at <= :now
                        """)
                        .param("now", Timestamp.from(now))
                        .param("orderId", orderId)
                        .update();

                int attemptNo = jdbc.sql("""
                        SELECT COALESCE(MAX(attempt_no), 0) + 1
                        FROM dispatch_offers
                        WHERE order_id = :orderId
                        """)
                        .param("orderId", orderId)
                        .query(Integer.class)
                        .single();

                UUID offerId = UUID.randomUUID();
                jdbc.sql("""
                        INSERT INTO dispatch_offers (
                            id, order_id, rider_id, attempt_no, status, distance_km, is_batched, offered_at, expires_at
                        )
                        VALUES (
                            :id, :orderId, :riderId, :attemptNo, 'OFFERED', :distanceKm, :isBatched, :offeredAt, :expiresAt
                        )
                        """)
                        .param("id", offerId)
                        .param("orderId", orderId)
                        .param("riderId", candidate.riderId())
                        .param("attemptNo", attemptNo)
                        .param("distanceKm", candidate.distanceKm())
                        .param("isBatched", candidate.isBatched())
                        .param("offeredAt", Timestamp.from(now))
                        .param("expiresAt", Timestamp.from(expiresAt))
                        .update();

                Map<String, Object> offerMeta = new LinkedHashMap<>();
                offerMeta.put("offer_id", offerId.toString());
                offerMeta.put("rider_id", candidate.riderId().toString());
                offerMeta.put("attempt_no", attemptNo);
                offerMeta.put("distance_km", candidate.distanceKm());
                offerMeta.put("is_batched", candidate.isBatched());
                offerMeta.put("expires_at", expiresAt.toString());
                insertOrderEvent(
                        orderId,
                        OrderStatus.READY,
                        null,
                        "system",
                        candidate.isBatched()
                                ? "Batched dispatch offer sent to rider"
                                : "Dispatch offer sent to rider",
                        offerMeta
                );

                return new OfferCreationResult(DispatchOutcome.OFFERED, offerId, attemptNo);
            });
        } catch (DuplicateKeyException ex) {
            // Partial unique index uniq_active_offer_per_order guaranteed zero double offer.
            log.debug("Skipped duplicate active offer for order {}", orderId);
            return OfferCreationResult.of(DispatchOutcome.ALREADY_OFFERED);
        }
    }

    private Optional<ChosenCandidate> findBestCandidateAcrossRadii(
            OrderSnapshot order,
            Set<UUID> excludedRiders,
            Instant now
    ) {
        for (double radiusKm : searchRadiiKm) {
            List<RedisGeoStore.NearbyRider> nearby = geoStore.findNearbyRiders(
                    order.pickupLat(), order.pickupLng(), radiusKm, GEO_CANDIDATE_LIMIT, now
            );
            if (nearby.isEmpty()) {
                continue;
            }
            Map<UUID, Double> distanceByRider = new HashMap<>(nearby.size());
            List<UUID> candidateIds = new ArrayList<>(nearby.size());
            for (RedisGeoStore.NearbyRider rider : nearby) {
                if (!excludedRiders.contains(rider.riderId())) {
                    candidateIds.add(rider.riderId());
                    distanceByRider.put(rider.riderId(), rider.distanceKm());
                }
            }
            if (candidateIds.isEmpty()) {
                continue;
            }

            List<RiderCandidateSelector.RiderCandidate> enriched = jdbc.sql("""
                    SELECT r.id, r.capacity, r.active_order_count, r.is_online,
                           COUNT(o.id) FILTER (WHERE o.status = 'OFFERED' AND o.expires_at > :now) AS open_offer_count
                    FROM riders r
                    LEFT JOIN dispatch_offers o ON o.rider_id = r.id
                    WHERE r.id IN (:ids)
                    GROUP BY r.id, r.capacity, r.active_order_count, r.is_online
                    """)
                    .param("now", Timestamp.from(now))
                    .param("ids", candidateIds)
                    .query((rs, rowNum) -> {
                        UUID id = rs.getObject("id", UUID.class);
                        return new RiderCandidateSelector.RiderCandidate(
                                id,
                                distanceByRider.getOrDefault(id, Double.MAX_VALUE),
                                rs.getInt("capacity"),
                                rs.getInt("active_order_count"),
                                rs.getInt("open_offer_count"),
                                rs.getBoolean("is_online")
                        );
                    })
                    .list();

            // 1. Prefer idle riders first for fastest direct delivery.
            List<RiderCandidateSelector.RiderCandidate> idleCandidates = enriched.stream()
                    .filter(c -> c.activeOrderCount() == 0)
                    .toList();
            Optional<RiderCandidateSelector.RiderCandidate> bestIdle =
                    RiderCandidateSelector.selectBest(idleCandidates, excludedRiders);
            if (bestIdle.isPresent()) {
                RiderCandidateSelector.RiderCandidate selected = bestIdle.get();
                return Optional.of(new ChosenCandidate(selected.riderId(), selected.distanceKm(), false));
            }

            // 2. Fall back to route-compatible 2-order batching for riders with spare capacity.
            BatchingScorer.OrderRoute incomingRoute = new BatchingScorer.OrderRoute(
                    order.pickupLat(), order.pickupLng(), order.dropoffLat(), order.dropoffLng()
            );
            ChosenCandidate bestBatch = null;
            double bestDetourKm = Double.MAX_VALUE;
            for (RiderCandidateSelector.RiderCandidate candidate : enriched) {
                if (candidate.activeOrderCount() != 1
                        || candidate.capacity() < 2
                        || !RiderCandidateSelector.isEligible(candidate, excludedRiders)) {
                    continue;
                }
                Optional<BatchingScorer.ActiveOrderRoute> active =
                        findActiveOrderRoute(candidate.riderId(), order.id());
                if (active.isEmpty()) {
                    continue;
                }
                BatchingScorer.BatchDecision decision = BatchingScorer.evaluate(active.get(), incomingRoute);
                if (decision.eligible() && decision.addedDetourKm() < bestDetourKm) {
                    bestDetourKm = decision.addedDetourKm();
                    bestBatch = new ChosenCandidate(candidate.riderId(), candidate.distanceKm(), true);
                }
            }
            if (bestBatch != null) {
                return Optional.of(bestBatch);
            }
        }
        return Optional.empty();
    }

    private Optional<BatchingScorer.ActiveOrderRoute> findActiveOrderRoute(UUID riderId, UUID excludeOrderId) {
        return jdbc.sql("""
                SELECT id, status, batch_id, pickup_lat, pickup_lng, dropoff_lat, dropoff_lng
                FROM orders
                WHERE assigned_rider_id = :riderId
                  AND id <> :excludeOrderId
                  AND status IN ('READY', 'PICKED_UP')
                ORDER BY ready_at ASC NULLS LAST
                LIMIT 1
                """)
                .param("riderId", riderId)
                .param("excludeOrderId", excludeOrderId)
                .query((rs, rowNum) -> new BatchingScorer.ActiveOrderRoute(
                        rs.getObject("id", UUID.class),
                        OrderStatus.valueOf(rs.getString("status")),
                        rs.getObject("batch_id", UUID.class),
                        rs.getDouble("pickup_lat"),
                        rs.getDouble("pickup_lng"),
                        rs.getDouble("dropoff_lat"),
                        rs.getDouble("dropoff_lng")
                ))
                .optional();
    }

    private Set<UUID> findExcludedRiderIds(UUID orderId, Instant now) {
        Instant expiredCooldownCutoff = now.minusSeconds(offerTtlSeconds * 2L);
        List<UUID> ids = jdbc.sql("""
                SELECT DISTINCT rider_id
                FROM dispatch_offers
                WHERE order_id = :orderId
                  AND (
                    status = 'REJECTED'
                    OR (status = 'EXPIRED' AND COALESCE(responded_at, expires_at) > :cutoff)
                  )
                """)
                .param("orderId", orderId)
                .param("cutoff", Timestamp.from(expiredCooldownCutoff))
                .query(UUID.class)
                .list();
        return new HashSet<>(ids);
    }

    private boolean hasActiveOffer(UUID orderId, Instant now) {
        Integer count = jdbc.sql("""
                SELECT COUNT(*)
                FROM dispatch_offers
                WHERE order_id = :orderId
                  AND status = 'OFFERED'
                  AND expires_at > :now
                """)
                .param("orderId", orderId)
                .param("now", Timestamp.from(now))
                .query(Integer.class)
                .single();
        return count != null && count > 0;
    }

    private int estimateInitialEta(UUID riderId, OrderSnapshot order, Instant now) {
        double pickupToDropoffKm = GeoUtils.haversineKm(
                order.pickupLat(), order.pickupLng(), order.dropoffLat(), order.dropoffLng()
        );
        Optional<RedisGeoStore.RiderLocation> riderLoc = Optional.empty();
        try {
            riderLoc = geoStore.getRiderLocation(riderId, now);
        } catch (Exception ex) {
            log.debug("Could not read live rider location for ETA; falling back to route distance", ex);
        }
        if (riderLoc.isPresent()) {
            RedisGeoStore.RiderLocation loc = riderLoc.get();
            double riderToPickupKm = GeoUtils.haversineKm(
                    loc.lat(), loc.lng(), order.pickupLat(), order.pickupLng()
            );
            return GeoUtils.estimateEtaSeconds(riderToPickupKm + pickupToDropoffKm, loc.speedKmph());
        }
        return GeoUtils.estimateEtaSeconds(pickupToDropoffKm, null);
    }

    private Optional<OrderSnapshot> findOrderSnapshot(UUID orderId) {
        return jdbc.sql("""
                SELECT id, status, assigned_rider_id, pickup_lat, pickup_lng, dropoff_lat, dropoff_lng
                FROM orders
                WHERE id = :id
                """)
                .param("id", orderId)
                .query((rs, rowNum) -> new OrderSnapshot(
                        rs.getObject("id", UUID.class),
                        OrderStatus.valueOf(rs.getString("status")),
                        rs.getObject("assigned_rider_id", UUID.class),
                        rs.getDouble("pickup_lat"),
                        rs.getDouble("pickup_lng"),
                        rs.getDouble("dropoff_lat"),
                        rs.getDouble("dropoff_lng")
                ))
                .optional();
    }

    private Optional<OfferRef> findOfferRef(UUID offerId) {
        return jdbc.sql("SELECT id, order_id, rider_id FROM dispatch_offers WHERE id = :id")
                .param("id", offerId)
                .query((rs, rowNum) -> new OfferRef(
                        rs.getObject("id", UUID.class),
                        rs.getObject("order_id", UUID.class),
                        rs.getObject("rider_id", UUID.class)
                ))
                .optional();
    }

    private void insertOrderEvent(
            UUID orderId,
            OrderStatus status,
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
                .param("fromStatus", status.name())
                .param("toStatus", status.name())
                .param("actorId", actorId)
                .param("actorRole", actorRole)
                .param("note", note)
                .param("metadata", writeJson(metadata))
                .update();
    }

    private void authorizeRiderAccess(UUID riderId, AuthenticatedUser actor) {
        if (actor.role() == UserRole.ADMIN) {
            return;
        }
        if (actor.role() == UserRole.RIDER && riderId.equals(actor.actorId())) {
            return;
        }
        throw AppException.forbidden("RIDER_ACCESS_DENIED", "You do not have permission to access this rider's offers");
    }

    private void publishEventSafely(UUID orderId, DispatchDtos.DispatchStatusEvent event) {
        try {
            queueSupport.publishOrderStatusEvent(orderId, objectMapper.writeValueAsString(event));
        } catch (JsonProcessingException ex) {
            log.error("Failed to serialize dispatch event for order {}", orderId, ex);
        } catch (Exception ex) {
            log.warn("Failed to publish dispatch event for order {}", orderId, ex);
        }
    }

    private String writeJson(Object value) {
        try {
            return objectMapper.writeValueAsString(value);
        } catch (JsonProcessingException ex) {
            throw new IllegalStateException("Failed to serialize JSON", ex);
        }
    }

    public int getOfferTtlSeconds() {
        return offerTtlSeconds;
    }

    public enum DispatchOutcome {
        OFFERED,
        ALREADY_OFFERED,
        ALREADY_ASSIGNED,
        NOT_READY,
        ORDER_NOT_FOUND,
        NO_RIDER_AVAILABLE,
        LOCKED_BY_OTHER
    }

    private record ChosenCandidate(UUID riderId, double distanceKm, boolean isBatched) {}

    private record OfferCreationResult(DispatchOutcome outcome, UUID offerId, int attemptNo) {
        static OfferCreationResult of(DispatchOutcome outcome) {
            return new OfferCreationResult(outcome, null, 0);
        }
    }

    private record OfferRef(UUID id, UUID orderId, UUID riderId) {}

    private record RiderLockRow(UUID id, int capacity, int activeOrderCount, boolean online) {}

    private record OfferLockRow(
            UUID id,
            UUID orderId,
            UUID riderId,
            String status,
            Instant expiresAt,
            int attemptNo,
            boolean isBatched
    ) {}

    private record OrderSnapshot(
            UUID id,
            OrderStatus status,
            UUID assignedRiderId,
            double pickupLat,
            double pickupLng,
            double dropoffLat,
            double dropoffLng
    ) {}

    private record AcceptTxResult(DispatchDtos.AcceptOfferResponse response, AppException error) {
        static AcceptTxResult ok(DispatchDtos.AcceptOfferResponse response) {
            return new AcceptTxResult(response, null);
        }

        static AcceptTxResult fail(AppException error) {
            return new AcceptTxResult(null, error);
        }
    }
}
