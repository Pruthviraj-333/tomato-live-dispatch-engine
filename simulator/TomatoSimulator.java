import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;

/**
 * Zero-dependency Java 21 load & concurrency simulator for Tomato Live.
 *
 * Example usage (local):
 *   java simulator/TomatoSimulator.java --base-url=http://localhost:8080 --riders=100 --orders=200 --duration-seconds=120
 *
 * Example usage (evaluation scale against live AWS URL):
 *   java simulator/TomatoSimulator.java --base-url=https://api.example.com --riders=100 --orders=300 --duration-seconds=120 --webhook-secret=whsec_aiopen_r2_test
 */
public class TomatoSimulator {

    private static final double BASE_LAT = 12.9716;
    private static final double BASE_LNG = 77.5946;
    private static final Pattern UUID_OBJ = Pattern.compile("\\{[^}]*\"id\"\\s*:\\s*\"([^\"]+)\"[^}]*\"token\"\\s*:\\s*\"([^\"]+)\"[^}]*}");
    private static final Pattern OFFER_OBJ = Pattern.compile("\\{[^}]*\"offer_id\"\\s*:\\s*\"([^\"]+)\"[^}]*\"order_id\"\\s*:\\s*\"([^\"]+)\"[^}]*}");
    private static final Pattern ID_FIELD = Pattern.compile("\"id\"\\s*:\\s*\"([^\"]+)\"");
    private static final Pattern TOTAL_FIELD = Pattern.compile("\"total\"\\s*:\\s*([0-9]+(?:\\.[0-9]+)?)");

    private final String baseUrl;
    private final int riderCount;
    private final int restaurantCount;
    private final int customerCount;
    private final int totalOrders;
    private final int durationSeconds;
    private final int riderCapacity;
    private final String webhookSecret;
    private final HttpClient http;

    private final AtomicInteger ordersCreated = new AtomicInteger();
    private final AtomicInteger ordersPaid = new AtomicInteger();
    private final AtomicInteger ordersReady = new AtomicInteger();
    private final AtomicInteger ordersAssigned = new AtomicInteger();
    private final AtomicInteger ordersPickedUp = new AtomicInteger();
    private final AtomicInteger ordersDelivered = new AtomicInteger();
    private final AtomicInteger doubleAssignments = new AtomicInteger();
    private final AtomicInteger capacityViolations = new AtomicInteger();
    private final AtomicInteger locationPings = new AtomicInteger();
    private final AtomicInteger httpErrors = new AtomicInteger();
    private final AtomicInteger conflicts409 = new AtomicInteger();

    private final ConcurrentHashMap<String, String> orderToRider = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<String, Long> orderReadyAtMs = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<String, AtomicInteger> riderActiveCount = new ConcurrentHashMap<>();
    private final List<Long> assignmentLatenciesMs = Collections.synchronizedList(new ArrayList<>());

    public TomatoSimulator(Map<String, String> args) {
        String rawUrl = args.getOrDefault("base-url", "http://localhost:8080");
        this.baseUrl = rawUrl.endsWith("/") ? rawUrl.substring(0, rawUrl.length() - 1) : rawUrl;
        this.riderCount = Integer.parseInt(args.getOrDefault("riders", "100"));
        this.restaurantCount = Integer.parseInt(args.getOrDefault("restaurants", "10"));
        this.customerCount = Integer.parseInt(args.getOrDefault("customers", "30"));
        this.totalOrders = Integer.parseInt(args.getOrDefault("orders", "200"));
        this.durationSeconds = Integer.parseInt(args.getOrDefault("duration-seconds", "120"));
        this.riderCapacity = Integer.parseInt(args.getOrDefault("rider-capacity", "2"));
        this.webhookSecret = args.getOrDefault("webhook-secret", "whsec_aiopen_r2_test");
        this.http = HttpClient.newBuilder()
                .connectTimeout(Duration.ofSeconds(10))
                .build();
    }

    public static void main(String[] args) throws Exception {
        Map<String, String> parsed = parseArgs(args);
        TomatoSimulator sim = new TomatoSimulator(parsed);
        int exitCode = sim.run();
        System.exit(exitCode);
    }

    private int run() throws Exception {
        Instant startedAt = Instant.now();
        System.out.printf("Tomato Live Simulator -> %s | riders=%d orders=%d duration=%ds capacity=%d%n",
                baseUrl, riderCount, totalOrders, durationSeconds, riderCapacity);

        Actors actors = provisionActors();
        System.out.printf("Provisioned %d riders, %d restaurants, %d customers%n",
                actors.riders().size(), actors.restaurants().size(), actors.customers().size());

        AtomicBoolean stopRiders = new AtomicBoolean(false);
        CountDownLatch ridersPrimed = new CountDownLatch(actors.riders().size());

        try (ExecutorService pool = Executors.newVirtualThreadPerTaskExecutor()) {
            // Start moving rider loops (5s GPS pings + 1.5s offer polling + pickup/deliver).
            for (int i = 0; i < actors.riders().size(); i++) {
                final int idx = i;
                final Actor rider = actors.riders().get(i);
                riderActiveCount.put(rider.id(), new AtomicInteger(0));
                pool.submit(() -> runRiderLoop(rider, idx, actors.riders().size(), ridersPrimed, stopRiders));
            }

            // Wait until every rider sends at least one location ping so Redis GEO is populated.
            ridersPrimed.await(30, TimeUnit.SECONDS);
            System.out.println("All riders online in Redis GEO. Starting order burst...");

            long spacingMs = Math.max(20L, (durationSeconds * 1000L) / Math.max(1, totalOrders));
            CountDownLatch ordersDone = new CountDownLatch(totalOrders);
            for (int i = 0; i < totalOrders; i++) {
                final int orderNum = i;
                pool.submit(() -> {
                    try {
                        sleepMs(orderNum * spacingMs);
                        createPayAndReadyOrder(orderNum, actors);
                    } finally {
                        ordersDone.countDown();
                    }
                });
            }

            ordersDone.await(durationSeconds + 60L, TimeUnit.SECONDS);
            System.out.println("All orders submitted. Draining remaining deliveries (up to 45s)...");

            long drainDeadline = System.currentTimeMillis() + 45_000L;
            while (ordersDelivered.get() < ordersReady.get() && System.currentTimeMillis() < drainDeadline) {
                sleepMs(1000);
            }

            stopRiders.set(true);
            sleepMs(500);
        }

        return printSummary(startedAt);
    }

    private Actors provisionActors() throws Exception {
        String body = """
                {"riders":%d,"restaurants":%d,"customers":%d,"near":{"lat":%.4f,"lng":%.4f},"rider_capacity":%d}
                """.formatted(riderCount, restaurantCount, customerCount, BASE_LAT, BASE_LNG, riderCapacity);

        HttpResponse<String> res = sendJson("POST", "/api/eval/actors", body, null, null, null);
        if (res.statusCode() < 200 || res.statusCode() >= 300) {
            throw new IllegalStateException("POST /api/eval/actors failed: HTTP " + res.statusCode() + " " + res.body());
        }
        String json = res.body();
        List<Actor> riders = extractActors(sliceArray(json, "\"riders\""));
        List<Actor> restaurants = extractActors(sliceArray(json, "\"restaurants\""));
        List<Actor> customers = extractActors(sliceArray(json, "\"customers\""));
        if (riders.isEmpty() || restaurants.isEmpty() || customers.isEmpty()) {
            throw new IllegalStateException("Unexpected /api/eval/actors response: " + json);
        }
        return new Actors(riders, restaurants, customers);
    }

    private void runRiderLoop(
            Actor rider,
            int index,
            int totalRiders,
            CountDownLatch primed,
            AtomicBoolean stop
    ) {
        double angle = (2.0 * Math.PI * index) / Math.max(1, totalRiders);
        double lat = BASE_LAT + Math.cos(angle) * 0.008;
        double lng = BASE_LNG + Math.sin(angle) * 0.008;
        boolean firstPing = true;
        long lastPingMs = 0L;

        while (!stop.get()) {
            long now = System.currentTimeMillis();
            if (now - lastPingMs >= 5000L || firstPing) {
                lat += ThreadLocalRandom.current().nextDouble(-0.0005, 0.0005);
                lng += ThreadLocalRandom.current().nextDouble(-0.0005, 0.0005);
                String pingBody = """
                        {"lat":%.6f,"lng":%.6f,"heading":%.1f,"speed_kmph":%.1f}
                        """.formatted(lat, lng, ThreadLocalRandom.current().nextDouble(0, 360), 22.0);
                try {
                    HttpResponse<String> pingRes = sendJson(
                            "POST", "/api/riders/" + rider.id() + "/location", pingBody, rider.token(), null, null
                    );
                    if (pingRes.statusCode() >= 200 && pingRes.statusCode() < 300) {
                        locationPings.incrementAndGet();
                    } else {
                        httpErrors.incrementAndGet();
                    }
                } catch (Exception ex) {
                    httpErrors.incrementAndGet();
                } finally {
                    lastPingMs = now;
                    if (firstPing) {
                        firstPing = false;
                        primed.countDown();
                    }
                }
            }

            pollAndFulfillOffers(rider);
            sleepMs(1500L);
        }
    }

    private void pollAndFulfillOffers(Actor rider) {
        try {
            HttpResponse<String> res = sendJson(
                    "GET", "/api/riders/" + rider.id() + "/offers", null, rider.token(), null, null
            );
            if (res.statusCode() != 200) {
                httpErrors.incrementAndGet();
                return;
            }
            Matcher matcher = OFFER_OBJ.matcher(res.body());
            while (matcher.find()) {
                String offerId = matcher.group(1);
                String orderId = matcher.group(2);
                acceptAndDeliver(rider, offerId, orderId);
            }
        } catch (Exception ex) {
            httpErrors.incrementAndGet();
        }
    }

    private void acceptAndDeliver(Actor rider, String offerId, String orderId) {
        try {
            HttpResponse<String> acceptRes = sendJson(
                    "POST",
                    "/api/riders/" + rider.id() + "/offers/" + offerId + "/accept",
                    "{}",
                    rider.token(),
                    null,
                    null
            );
            if (acceptRes.statusCode() == 409) {
                conflicts409.incrementAndGet();
                return;
            }
            if (acceptRes.statusCode() < 200 || acceptRes.statusCode() >= 300) {
                httpErrors.incrementAndGet();
                return;
            }

            // Double-assignment invariant check.
            String previous = orderToRider.putIfAbsent(orderId, rider.id());
            if (previous != null && !previous.equals(rider.id())) {
                doubleAssignments.incrementAndGet();
                System.err.printf("DOUBLE ASSIGNMENT DETECTED! order=%s riders=%s,%s%n", orderId, previous, rider.id());
            }

            int active = riderActiveCount.get(rider.id()).incrementAndGet();
            if (active > riderCapacity) {
                capacityViolations.incrementAndGet();
                System.err.printf("CAPACITY VIOLATION! rider=%s active=%d capacity=%d%n", rider.id(), active, riderCapacity);
            }

            ordersAssigned.incrementAndGet();
            Long readyAt = orderReadyAtMs.remove(orderId);
            if (readyAt != null) {
                assignmentLatenciesMs.add(System.currentTimeMillis() - readyAt);
            }

            try {
                sleepMs(300L);
                HttpResponse<String> pickupRes = sendJson(
                        "POST", "/api/orders/" + orderId + "/status", "{\"status\":\"PICKED_UP\"}", rider.token(), null, null
                );
                if (pickupRes.statusCode() == 200) {
                    ordersPickedUp.incrementAndGet();
                } else {
                    httpErrors.incrementAndGet();
                }

                sleepMs(800L);
                HttpResponse<String> deliverRes = sendJson(
                        "POST", "/api/orders/" + orderId + "/status", "{\"status\":\"DELIVERED\"}", rider.token(), null, null
                );
                if (deliverRes.statusCode() == 200) {
                    ordersDelivered.incrementAndGet();
                } else {
                    httpErrors.incrementAndGet();
                }
            } finally {
                riderActiveCount.get(rider.id()).decrementAndGet();
            }
        } catch (Exception ex) {
            httpErrors.incrementAndGet();
        }
    }

    private void createPayAndReadyOrder(int orderNum, Actors actors) {
        Actor customer = actors.customers().get(orderNum % actors.customers().size());
        Actor restaurant = actors.restaurants().get(orderNum % actors.restaurants().size());
        double dropLat = BASE_LAT + ThreadLocalRandom.current().nextDouble(-0.015, 0.015);
        double dropLng = BASE_LNG + ThreadLocalRandom.current().nextDouble(-0.015, 0.015);
        String idemKey = "sim-" + UUID.randomUUID();

        String createBody = """
                {"restaurant_id":"%s","items":[{"name":"Combo Meal","qty":1,"price":250.00}],"dropoff":{"lat":%.6f,"lng":%.6f}}
                """.formatted(restaurant.id(), dropLat, dropLng);
        try {
            HttpResponse<String> createRes = sendJson(
                    "POST", "/api/orders", createBody, customer.token(), idemKey, null
            );
            if (createRes.statusCode() != 201 && createRes.statusCode() != 200) {
                httpErrors.incrementAndGet();
                return;
            }
            Matcher idMatcher = ID_FIELD.matcher(createRes.body());
            if (!idMatcher.find()) {
                httpErrors.incrementAndGet();
                return;
            }
            String orderId = idMatcher.group(1);
            Matcher totalMatcher = TOTAL_FIELD.matcher(createRes.body());
            String orderTotal = totalMatcher.find() ? totalMatcher.group(1) : "250.00";
            ordersCreated.incrementAndGet();

            String webhookBody = """
                    {"id":"sim_evt_%s","type":"payment.succeeded","data":{"order_id":"%s","amount":%s}}
                    """.formatted(UUID.randomUUID(), orderId, orderTotal);
            String sigHeader = signWebhook(webhookSecret, Instant.now().getEpochSecond(), webhookBody);
            HttpResponse<String> payRes = sendJson(
                    "POST", "/api/payments/webhook", webhookBody, null, null, sigHeader
            );
            if (payRes.statusCode() != 200) {
                httpErrors.incrementAndGet();
                return;
            }
            ordersPaid.incrementAndGet();

            orderReadyAtMs.put(orderId, System.currentTimeMillis());
            HttpResponse<String> readyRes = sendJson(
                    "POST", "/api/orders/" + orderId + "/status", "{\"status\":\"READY\"}", restaurant.token(), null, null
            );
            if (readyRes.statusCode() == 200) {
                ordersReady.incrementAndGet();
            } else {
                httpErrors.incrementAndGet();
            }
        } catch (Exception ex) {
            httpErrors.incrementAndGet();
        }
    }

    private int printSummary(Instant startedAt) {
        long elapsedSec = Duration.between(startedAt, Instant.now()).getSeconds();
        long p50 = percentile(assignmentLatenciesMs, 50);
        long p95 = percentile(assignmentLatenciesMs, 95);

        System.out.println("\n================ TOMATO LIVE SIMULATION REPORT ================");
        System.out.printf("Elapsed time         : %ds%n", elapsedSec);
        System.out.printf("Location pings sent  : %d%n", locationPings.get());
        System.out.printf("Orders created       : %d / %d%n", ordersCreated.get(), totalOrders);
        System.out.printf("Orders paid          : %d%n", ordersPaid.get());
        System.out.printf("Orders marked READY  : %d%n", ordersReady.get());
        System.out.printf("Orders assigned      : %d%n", ordersAssigned.get());
        System.out.printf("Orders picked up     : %d%n", ordersPickedUp.get());
        System.out.printf("Orders delivered     : %d%n", ordersDelivered.get());
        System.out.printf("Assignment latency   : p50=%dms | p95=%dms%n", p50, p95);
        System.out.printf("409 conflicts        : %d%n", conflicts409.get());
        System.out.printf("HTTP/transport errs  : %d%n", httpErrors.get());
        System.out.printf("Double assignments   : %d (target: 0)%n", doubleAssignments.get());
        System.out.printf("Capacity violations  : %d (target: 0)%n", capacityViolations.get());
        System.out.println("===============================================================");

        boolean pass = doubleAssignments.get() == 0 && capacityViolations.get() == 0;
        return pass ? 0 : 1;
    }

    private HttpResponse<String> sendJson(
            String method,
            String path,
            String body,
            String bearerToken,
            String idempotencyKey,
            String signatureHeader
    ) throws Exception {
        HttpRequest.Builder builder = HttpRequest.newBuilder()
                .uri(URI.create(baseUrl + path))
                .timeout(Duration.ofSeconds(15))
                .header("Content-Type", "application/json");
        if (bearerToken != null) {
            builder.header("Authorization", "Bearer " + bearerToken);
        }
        if (idempotencyKey != null) {
            builder.header("Idempotency-Key", idempotencyKey);
        }
        if (signatureHeader != null) {
            builder.header("X-Signature", signatureHeader);
        }
        if ("GET".equals(method)) {
            builder.GET();
        } else {
            builder.method(method, HttpRequest.BodyPublishers.ofString(body != null ? body : "", StandardCharsets.UTF_8));
        }
        return http.send(builder.build(), HttpResponse.BodyHandlers.ofString());
    }

    private static String signWebhook(String secret, long timestampSeconds, String rawBody) throws Exception {
        Mac mac = Mac.getInstance("HmacSHA256");
        mac.init(new SecretKeySpec(secret.getBytes(StandardCharsets.UTF_8), "HmacSHA256"));
        byte[] digest = mac.doFinal((timestampSeconds + "." + rawBody).getBytes(StandardCharsets.UTF_8));
        return "t=" + timestampSeconds + ",v1=" + HexFormat.of().formatHex(digest);
    }

    private static String sliceArray(String json, String key) {
        int keyIdx = json.indexOf(key);
        if (keyIdx < 0) {
            return "";
        }
        int start = json.indexOf('[', keyIdx);
        int end = json.indexOf(']', start);
        return (start >= 0 && end > start) ? json.substring(start, end + 1) : "";
    }

    private static List<Actor> extractActors(String arrayJson) {
        List<Actor> list = new ArrayList<>();
        Matcher matcher = UUID_OBJ.matcher(arrayJson);
        while (matcher.find()) {
            list.add(new Actor(matcher.group(1), matcher.group(2)));
        }
        return list;
    }

    private static long percentile(List<Long> values, int p) {
        if (values.isEmpty()) {
            return 0L;
        }
        List<Long> copy = new ArrayList<>(values);
        Collections.sort(copy);
        int idx = Math.min(copy.size() - 1, Math.max(0, (int) Math.ceil((p / 100.0) * copy.size()) - 1));
        return copy.get(idx);
    }

    private static Map<String, String> parseArgs(String[] args) {
        java.util.HashMap<String, String> map = new java.util.HashMap<>();
        for (String arg : args) {
            if (arg.startsWith("--") && arg.contains("=")) {
                int eq = arg.indexOf('=');
                map.put(arg.substring(2, eq), arg.substring(eq + 1));
            }
        }
        return map;
    }

    private static void sleepMs(long ms) {
        try {
            Thread.sleep(Math.max(0L, ms));
        } catch (InterruptedException ex) {
            Thread.currentThread().interrupt();
        }
    }

    private record Actor(String id, String token) {}

    private record Actors(List<Actor> riders, List<Actor> restaurants, List<Actor> customers) {}
}
