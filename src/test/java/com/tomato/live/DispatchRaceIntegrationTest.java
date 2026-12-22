package com.tomato.live;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.tomato.live.auth.AuthenticatedUser;
import com.tomato.live.auth.UserRole;
import com.tomato.live.common.AppException;
import com.tomato.live.common.RedisKeys;
import com.tomato.live.dispatch.DispatchDtos;
import com.tomato.live.dispatch.DispatchService;
import com.tomato.live.dispatch.OfferExpirySweeper;
import com.tomato.live.eval.EvalDtos;
import com.tomato.live.eval.EvalService;
import com.tomato.live.location.LocationDtos;
import com.tomato.live.location.LocationService;
import com.tomato.live.location.OfflineRiderSweeper;
import com.tomato.live.order.OrderDtos;
import com.tomato.live.order.OrderService;
import com.tomato.live.order.OrderStatus;
import com.tomato.live.order.PaymentStatus;
import com.tomato.live.payment.PaymentDtos;
import com.tomato.live.payment.PaymentService;
import com.tomato.live.payment.WebhookSignatureVerifier;
import com.tomato.live.ratelimit.RedisLuaRateLimiter;
import com.tomato.live.support.SupportAgentService;
import com.tomato.live.support.SupportDtos;
import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

/**
 * Real PostgreSQL 16 + Redis 7 integration tests validating concurrency safety,
 * idempotency, webhook verification, timeout races, offline eviction, rate limiting,
 * and grounded AI support.
 */
@SpringBootTest
@ActiveProfiles("it")
@Testcontainers(disabledWithoutDocker = true)
class DispatchRaceIntegrationTest {

    private static final String WEBHOOK_SECRET = "whsec_it_local_test";
    private static final double BASE_LAT = 12.9716;
    private static final double BASE_LNG = 77.5946;

    @Container
    static final PostgreSQLContainer<?> POSTGRES = new PostgreSQLContainer<>("postgres:16-alpine")
            .withDatabaseName("tomato_live")
            .withUsername("tomato")
            .withPassword("tomato_it");

    @Container
    static final GenericContainer<?> REDIS = new GenericContainer<>("redis:7-alpine")
            .withExposedPorts(6379);

    @DynamicPropertySource
    static void registerContainerProperties(DynamicPropertyRegistry registry) {
        registry.add("DB_URL", POSTGRES::getJdbcUrl);
        registry.add("DB_USERNAME", POSTGRES::getUsername);
        registry.add("DB_PASSWORD", POSTGRES::getPassword);
        registry.add("REDIS_HOST", REDIS::getHost);
        registry.add("REDIS_PORT", () -> REDIS.getMappedPort(6379));
    }

    @Autowired private EvalService evalService;
    @Autowired private OrderService orderService;
    @Autowired private PaymentService paymentService;
    @Autowired private LocationService locationService;
    @Autowired private OfflineRiderSweeper offlineSweeper;
    @Autowired private DispatchService dispatchService;
    @Autowired private OfferExpirySweeper offerExpirySweeper;
    @Autowired private RedisLuaRateLimiter rateLimiter;
    @Autowired private SupportAgentService supportAgentService;
    @Autowired private JdbcClient jdbc;
    @Autowired private StringRedisTemplate redis;

    @BeforeEach
    void cleanState() {
        jdbc.sql("""
                TRUNCATE TABLE
                    rider_location_history,
                    dispatch_offers,
                    outbox_events,
                    webhook_events,
                    idempotency_keys,
                    order_events,
                    orders,
                    restaurants,
                    riders,
                    users
                CASCADE
                """).update();
        var connFactory = redis.getConnectionFactory();
        if (connFactory != null) {
            try (var conn = connFactory.getConnection()) {
                conn.serverCommands().flushDb();
            }
        }
    }

    @Test
    void parallelIdempotentOrderCreation_createsExactlyOneOrder() throws Exception {
        var actors = evalService.createActors(new EvalDtos.CreateActorsRequest(
                0, 1, 1, new EvalDtos.GeoPoint(BASE_LAT, BASE_LNG), 2));
        UUID custId = actors.customers().get(0).id();
        UUID restId = actors.restaurants().get(0).id();
        AuthenticatedUser customer = user(custId, UserRole.CUSTOMER, custId);

        int threads = 20;
        var req = new OrderDtos.CreateOrderRequest(
                restId,
                List.of(new OrderDtos.OrderItemRequest("Masala Dosa", 2, new BigDecimal("120.00"))),
                null,
                new OrderDtos.GeoPoint(BASE_LAT + 0.01, BASE_LNG + 0.01),
                null,
                null
        );

        List<UUID> returnedOrderIds = runConcurrently(threads, () ->
                orderService.createOrder(customer, "idem-parallel-1", req).order().id());

        assertThat(Set.copyOf(returnedOrderIds)).hasSize(1);
        Integer count = jdbc.sql("SELECT COUNT(*) FROM orders").query(Integer.class).single();
        assertThat(count).isEqualTo(1);
    }

    @Test
    void paymentWebhook_blocksPrematureAcceptRejectsForgedAndDedupesParallelEvents() throws Exception {
        var actors = evalService.createActors(new EvalDtos.CreateActorsRequest(
                0, 1, 1, new EvalDtos.GeoPoint(BASE_LAT, BASE_LNG), 2));
        UUID custId = actors.customers().get(0).id();
        UUID restId = actors.restaurants().get(0).id();
        AuthenticatedUser customer = user(custId, UserRole.CUSTOMER, custId);
        AuthenticatedUser restaurant = user(UUID.randomUUID(), UserRole.RESTAURANT, restId);

        OrderDtos.OrderResponse order = placeOrder(customer, restId, "pay-idem-1", BASE_LAT + 0.01, BASE_LNG + 0.01);

        // Must NOT allow ACCEPT before payment succeeds.
        assertThatThrownBy(() -> orderService.updateStatus(
                order.id(), new OrderDtos.UpdateOrderStatusRequest(OrderStatus.ACCEPTED, null), restaurant))
                .isInstanceOf(AppException.class)
                .extracting("code").isEqualTo("PAYMENT_REQUIRED");

        long nowSec = Instant.now().getEpochSecond();
        byte[] body = ("{\"id\":\"evt_race_1\",\"type\":\"payment.succeeded\",\"data\":{\"order_id\":\""
                + order.id() + "\",\"amount\":" + order.total().toPlainString() + "}}")
                .getBytes(StandardCharsets.UTF_8);

        // Forged signature rejected.
        assertThatThrownBy(() -> paymentService.handleWebhook("t=" + nowSec + ",v1=" + "aa".repeat(32), body))
                .isInstanceOf(AppException.class)
                .extracting("code").isEqualTo("INVALID_WEBHOOK_SIGNATURE");

        // Replayed stale timestamp rejected.
        String staleHeader = WebhookSignatureVerifier.sign(WEBHOOK_SECRET, nowSec - 600, body);
        assertThatThrownBy(() -> paymentService.handleWebhook(staleHeader, body))
                .isInstanceOf(AppException.class)
                .extracting("code").isEqualTo("WEBHOOK_TIMESTAMP_EXPIRED");

        // 10 parallel identical valid webhooks -> exactly 1 processed, 9 duplicates.
        String validHeader = WebhookSignatureVerifier.sign(WEBHOOK_SECRET, nowSec, body);
        List<PaymentDtos.WebhookResponse> responses = runConcurrently(10, () ->
                paymentService.handleWebhook(validHeader, body));

        long freshlyProcessed = responses.stream().filter(r -> !r.duplicate()).count();
        long duplicates = responses.stream().filter(PaymentDtos.WebhookResponse::duplicate).count();
        assertThat(freshlyProcessed).isEqualTo(1);
        assertThat(duplicates).isEqualTo(9);

        OrderDtos.OrderResponse after = orderService.getOrder(order.id(), customer);
        assertThat(after.status()).isEqualTo(OrderStatus.ACCEPTED);
        assertThat(after.paymentStatus()).isEqualTo(PaymentStatus.PAID);
    }

    @Test
    void parallelDispatchWorkers_createExactlyOneActiveOfferPerOrder() throws Exception {
        var actors = evalService.createActors(new EvalDtos.CreateActorsRequest(
                5, 1, 1, new EvalDtos.GeoPoint(BASE_LAT, BASE_LNG), 2));
        UUID restId = actors.restaurants().get(0).id();
        AuthenticatedUser customer = user(actors.customers().get(0).id(), UserRole.CUSTOMER, actors.customers().get(0).id());
        AuthenticatedUser restaurant = user(UUID.randomUUID(), UserRole.RESTAURANT, restId);

        for (EvalDtos.RiderActor rider : actors.riders()) {
            pingRider(rider.id(), BASE_LAT + 0.001, BASE_LNG + 0.001);
        }

        UUID orderId = createReadyOrder(customer, restaurant, restId, "disp-race-1");

        runConcurrently(20, () -> dispatchService.dispatchOrder(orderId));

        Integer activeOffers = jdbc.sql("""
                SELECT COUNT(*) FROM dispatch_offers
                WHERE order_id = :orderId AND status IN ('OFFERED', 'ACCEPTED')
                """)
                .param("orderId", orderId)
                .query(Integer.class)
                .single();
        assertThat(activeOffers).isEqualTo(1);
    }

    @Test
    void fiftyConcurrentAcceptsOnOneOffer_exactlyOneWins() throws Exception {
        var actors = evalService.createActors(new EvalDtos.CreateActorsRequest(
                1, 1, 1, new EvalDtos.GeoPoint(BASE_LAT, BASE_LNG), 2));
        UUID riderId = actors.riders().get(0).id();
        UUID restId = actors.restaurants().get(0).id();
        AuthenticatedUser rider = user(UUID.randomUUID(), UserRole.RIDER, riderId);
        AuthenticatedUser customer = user(actors.customers().get(0).id(), UserRole.CUSTOMER, actors.customers().get(0).id());
        AuthenticatedUser restaurant = user(UUID.randomUUID(), UserRole.RESTAURANT, restId);

        pingRider(riderId, BASE_LAT, BASE_LNG);
        UUID orderId = createReadyOrder(customer, restaurant, restId, "accept-race-1");

        assertThat(dispatchService.dispatchOrder(orderId)).isEqualTo(DispatchService.DispatchOutcome.OFFERED);
        UUID offerId = dispatchService.getRiderOffers(riderId, rider).offers().get(0).offerId();

        AtomicInteger successes = new AtomicInteger();
        AtomicInteger conflicts = new AtomicInteger();
        runConcurrently(50, () -> {
            try {
                dispatchService.acceptOffer(riderId, offerId, rider);
                successes.incrementAndGet();
            } catch (AppException ex) {
                conflicts.incrementAndGet();
            }
            return 1;
        });

        assertThat(successes.get()).isEqualTo(1);
        assertThat(conflicts.get()).isEqualTo(49);

        Integer activeCount = jdbc.sql("SELECT active_order_count FROM riders WHERE id = :id")
                .param("id", riderId).query(Integer.class).single();
        UUID assignedRider = jdbc.sql("SELECT assigned_rider_id FROM orders WHERE id = :id")
                .param("id", orderId).query(UUID.class).single();
        assertThat(activeCount).isEqualTo(1);
        assertThat(assignedRider).isEqualTo(riderId);
    }

    @Test
    void capacityLimit_neverAssignsMoreThanRiderCapacityUnderParallelAccepts() throws Exception {
        var actors = evalService.createActors(new EvalDtos.CreateActorsRequest(
                1, 1, 1, new EvalDtos.GeoPoint(BASE_LAT, BASE_LNG), 2));
        UUID riderId = actors.riders().get(0).id();
        UUID restId = actors.restaurants().get(0).id();
        AuthenticatedUser rider = user(UUID.randomUUID(), UserRole.RIDER, riderId);
        AuthenticatedUser customer = user(actors.customers().get(0).id(), UserRole.CUSTOMER, actors.customers().get(0).id());
        AuthenticatedUser restaurant = user(UUID.randomUUID(), UserRole.RESTAURANT, restId);

        pingRider(riderId, BASE_LAT, BASE_LNG);

        List<UUID> offerIds = new ArrayList<>();
        for (int i = 0; i < 5; i++) {
            UUID orderId = createReadyOrder(customer, restaurant, restId, "cap-order-" + i);
            UUID offerId = UUID.randomUUID();
            offerIds.add(offerId);
            jdbc.sql("""
                    INSERT INTO dispatch_offers (id, order_id, rider_id, attempt_no, status, distance_km, is_batched, offered_at, expires_at)
                    VALUES (:id, :orderId, :riderId, 1, 'OFFERED', 0.2, FALSE, NOW(), NOW() + INTERVAL '30 seconds')
                    """)
                    .param("id", offerId)
                    .param("orderId", orderId)
                    .param("riderId", riderId)
                    .update();
        }

        AtomicInteger accepted = new AtomicInteger();
        AtomicInteger rejected = new AtomicInteger();
        CountDownLatch start = new CountDownLatch(1);
        try (ExecutorService pool = Executors.newVirtualThreadPerTaskExecutor()) {
            List<Future<?>> futures = new ArrayList<>();
            for (UUID offerId : offerIds) {
                futures.add(pool.submit(() -> {
                    await(start);
                    try {
                        dispatchService.acceptOffer(riderId, offerId, rider);
                        accepted.incrementAndGet();
                    } catch (AppException ex) {
                        rejected.incrementAndGet();
                    }
                }));
            }
            start.countDown();
            for (Future<?> f : futures) {
                f.get();
            }
        }

        assertThat(accepted.get()).isEqualTo(2);
        assertThat(rejected.get()).isEqualTo(3);

        Integer activeCount = jdbc.sql("SELECT active_order_count FROM riders WHERE id = :id")
                .param("id", riderId).query(Integer.class).single();
        assertThat(activeCount).isEqualTo(2);
    }

    @Test
    void acceptAfterTimeout_expiresOfferRejectsWith409AndQueuesRedispatch() {
        var actors = evalService.createActors(new EvalDtos.CreateActorsRequest(
                1, 1, 1, new EvalDtos.GeoPoint(BASE_LAT, BASE_LNG), 2));
        UUID riderId = actors.riders().get(0).id();
        UUID restId = actors.restaurants().get(0).id();
        AuthenticatedUser rider = user(UUID.randomUUID(), UserRole.RIDER, riderId);
        AuthenticatedUser customer = user(actors.customers().get(0).id(), UserRole.CUSTOMER, actors.customers().get(0).id());
        AuthenticatedUser restaurant = user(UUID.randomUUID(), UserRole.RESTAURANT, restId);

        pingRider(riderId, BASE_LAT, BASE_LNG);
        UUID orderId = createReadyOrder(customer, restaurant, restId, "timeout-order-1");
        assertThat(dispatchService.dispatchOrder(orderId)).isEqualTo(DispatchService.DispatchOutcome.OFFERED);
        UUID offerId = dispatchService.getRiderOffers(riderId, rider).offers().get(0).offerId();

        // Simulate timeout elapsed.
        jdbc.sql("UPDATE dispatch_offers SET expires_at = NOW() - INTERVAL '5 seconds' WHERE id = :id")
                .param("id", offerId)
                .update();

        assertThatThrownBy(() -> dispatchService.acceptOffer(riderId, offerId, rider))
                .isInstanceOf(AppException.class)
                .extracting("code").isEqualTo("OFFER_EXPIRED");

        String offerStatus = jdbc.sql("SELECT status FROM dispatch_offers WHERE id = :id")
                .param("id", offerId).query(String.class).single();
        UUID assignedRider = jdbc.sql("SELECT assigned_rider_id FROM orders WHERE id = :id")
                .param("id", orderId)
                .query((rs, rowNum) -> rs.getObject("assigned_rider_id", UUID.class))
                .optional().orElse(null);
        Integer outboxCount = jdbc.sql("SELECT COUNT(*) FROM outbox_events WHERE aggregate_id = :id")
                .param("id", orderId).query(Integer.class).single();

        assertThat(offerStatus).isEqualTo("EXPIRED");
        assertThat(assignedRider).isNull();
        // Original READY outbox row + re-dispatch outbox row committed outside rolled-back error path.
        assertThat(outboxCount).isGreaterThanOrEqualTo(2);

        // Sweeper handles already-expired offers idempotently without errors.
        assertThat(offerExpirySweeper.expireOverdueOffers()).isZero();
    }

    @Test
    void offlineEvictionRateLimiterAndSupportGrounding_workAgainstRealInfra() {
        var actors = evalService.createActors(new EvalDtos.CreateActorsRequest(
                1, 1, 1, new EvalDtos.GeoPoint(BASE_LAT, BASE_LNG), 2));
        UUID riderId = actors.riders().get(0).id();
        UUID custId = actors.customers().get(0).id();
        UUID restId = actors.restaurants().get(0).id();
        AuthenticatedUser customer = user(custId, UserRole.CUSTOMER, custId);
        AuthenticatedUser restaurant = user(UUID.randomUUID(), UserRole.RESTAURANT, restId);

        pingRider(riderId, BASE_LAT, BASE_LNG);
        // Backdate heartbeat past 60s offline threshold in Redis and Postgres.
        long staleMs = Instant.now().minusSeconds(90).toEpochMilli();
        redis.opsForZSet().add(RedisKeys.RIDERS_HEARTBEAT, riderId.toString(), staleMs);
        jdbc.sql("UPDATE riders SET last_seen_at = :ts WHERE id = :id")
                .param("ts", Timestamp.from(Instant.ofEpochMilli(staleMs)))
                .param("id", riderId)
                .update();

        List<UUID> evicted = offlineSweeper.sweepOnce();
        assertThat(evicted).containsExactly(riderId);
        Boolean dbOnline = jdbc.sql("SELECT is_online FROM riders WHERE id = :id")
                .param("id", riderId).query(Boolean.class).single();
        assertThat(dbOnline).isFalse();

        // Redis Lua sliding-window rate limiter enforces exact limit.
        String rlKey = "rl:it:" + UUID.randomUUID();
        assertThat(rateLimiter.check(rlKey, 2, 60_000L).allowed()).isTrue();
        assertThat(rateLimiter.check(rlKey, 2, 60_000L).allowed()).isTrue();
        var blocked = rateLimiter.check(rlKey, 2, 60_000L);
        assertThat(blocked.allowed()).isFalse();
        assertThat(blocked.remaining()).isZero();

        // Grounded AI support reports real DB status via tools without inventing anything.
        UUID orderId = createReadyOrder(customer, restaurant, restId, "support-order-1");
        SupportDtos.AskResponse support = supportAgentService.ask(
                new SupportDtos.AskRequest(orderId, "Where is my order?"), customer);
        assertThat(support.orderId()).isEqualTo(orderId);
        assertThat(support.status()).isEqualTo("READY");
        assertThat(support.provider()).isEqualTo("deterministic_fallback");
        assertThat(support.toolCalls()).hasSize(4);
    }

    private void pingRider(UUID riderId, double lat, double lng) {
        AuthenticatedUser rider = user(UUID.randomUUID(), UserRole.RIDER, riderId);
        locationService.ingestPing(riderId, new LocationDtos.LocationPingRequest(lat, lng, 90.0, 22.0), rider);
    }

    private OrderDtos.OrderResponse placeOrder(
            AuthenticatedUser customer, UUID restId, String key, double dropLat, double dropLng
    ) {
        return orderService.createOrder(customer, key, new OrderDtos.CreateOrderRequest(
                restId,
                List.of(new OrderDtos.OrderItemRequest("Biryani", 1, new BigDecimal("250.00"))),
                null,
                new OrderDtos.GeoPoint(dropLat, dropLng),
                null,
                null
        )).order();
    }

    private UUID createReadyOrder(
            AuthenticatedUser customer, AuthenticatedUser restaurant, UUID restId, String key
    ) {
        OrderDtos.OrderResponse order = placeOrder(customer, restId, key, BASE_LAT + 0.015, BASE_LNG + 0.01);
        long nowSec = Instant.now().getEpochSecond();
        byte[] body = ("{\"id\":\"evt_" + key + "\",\"type\":\"payment.succeeded\",\"data\":{\"order_id\":\""
                + order.id() + "\",\"amount\":" + order.total().toPlainString() + "}}")
                .getBytes(StandardCharsets.UTF_8);
        String sig = WebhookSignatureVerifier.sign(WEBHOOK_SECRET, nowSec, body);
        paymentService.handleWebhook(sig, body);

        orderService.updateStatus(
                order.id(), new OrderDtos.UpdateOrderStatusRequest(OrderStatus.READY, null), restaurant);
        return order.id();
    }

    private static AuthenticatedUser user(UUID userId, UserRole role, UUID actorId) {
        return new AuthenticatedUser(userId, role.toJson() + "-" + userId + "@it.local", role, actorId);
    }

    private static <T> List<T> runConcurrently(int count, java.util.concurrent.Callable<T> task) throws Exception {
        CountDownLatch ready = new CountDownLatch(count);
        CountDownLatch start = new CountDownLatch(1);
        List<Future<T>> futures = new ArrayList<>(count);
        try (ExecutorService pool = Executors.newVirtualThreadPerTaskExecutor()) {
            for (int i = 0; i < count; i++) {
                futures.add(pool.submit(() -> {
                    ready.countDown();
                    start.await();
                    return task.call();
                }));
            }
            ready.await();
            start.countDown();
            List<T> results = new ArrayList<>(count);
            for (Future<T> f : futures) {
                results.add(f.get());
            }
            return results;
        }
    }

    private static void await(CountDownLatch latch) {
        try {
            latch.await();
        } catch (InterruptedException ex) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException(ex);
        }
    }
}
