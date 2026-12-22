# AI Usage Log

Honest chronological record of AI assistance used while building Tomato Live.

## 2026-12-21 (Day 1)
- Planned system architecture, Java 21 + Spring Boot 3.4 + `JdbcClient` + Flyway + Redis stack, 3-layer concurrency strategy, and 6-day delivery roadmap.
- Scaffolded Maven project (`pom.xml`), `Dockerfile`, `docker-compose.yml`, `.env.example`, `application*.yml`, and `V1__auth_and_actors.sql`.
- Implemented unified `ApiError` + `GlobalExceptionHandler`, `RequestIdFilter`, `GeoUtils` (Haversine, ETA, Geohash), JWT HS256 auth (`JwtService`, `JwtAuthFilter`, `AuthService`, `AuthController`), `SecurityConfig`, `OpenApiConfig` (`/docs`), `HealthController` (`/health`, `/ready`), and env-gated `POST /api/eval/actors`.
- Added unit tests for `GeoUtils`, `JwtService`, and `EvalController` (enabled/disabled/validation).
- Excluded unused `UserDetailsServiceAutoConfiguration`, added `V2__orders_payments_dispatch.sql` (including partial unique indexes on `dispatch_offers`, `idempotency_keys`, `webhook_events`, `outbox_events`, and `rider_location_history`).
- Implemented M2: `OrderStatus`, `PaymentStatus`, `OrderStateMachine` (strict transition matrix, cancellation policy, role checks, payment-before-accept gate), `OrderDtos`, `OrderService` (transaction-scoped `pg_advisory_xact_lock` idempotency, canonical `riders -> orders -> dispatch_offers` lock ordering, `outbox_events` enqueue on `READY`), and `OrderController`.
- Added 16 new unit and MockMvc tests covering state transitions, cancellation rules, idempotency hashing/validation, auth/RBAC, replay responses, and conflict handling (26 total passing).
- Added `SchedulingConfig` (UTC `Clock` bean and conditionally enabled scheduling) and `RedisKeys` shared key/channel conventions.
- Implemented M3: `LocationDtos`, `RiderLocationEvent`, `OfflineRiderListener`, `RedisGeoStore` (single-round-trip pipelined `GEOADD`/`ZADD`/`HMSET`/`EXPIRE`/`SADD`/`SMEMBERS`, heartbeat-verified `GEOSEARCH`, atomic Lua offline eviction script, dirty-set drain), `LocationService` (Redis hot path with DB update only on offline-to-online transitions and Pub/Sub broadcast for active orders), `LocationController` (`POST/GET /api/riders/{id}/location`, admin `GET /api/riders/nearby`), `OfflineRiderSweeper` (timestamp-guarded DB sync), and `LocationHistoryFlusher` (batched writes with re-queue on failure).
- Added 15 new unit and MockMvc tests for `RedisGeoStore`, `LocationService`, `OfflineRiderSweeper`, `LocationHistoryFlusher`, and `LocationController` (41 total passing).

## 2026-12-22
- Added dispatch retry Redis key (`dispatch:retry`), active-order cleanup on `DELIVERED`/`CANCELLED` via post-commit synchronization in `OrderService`, and dispatch timing properties (`outbox-interval-ms`, `expiry-sweep-ms`, `retry-delay-ms`).
- Implemented M4: `DispatchDtos` (matching `GET /api/riders/{id}/offers` contract), `RiderCandidateSelector`, `DispatchQueueSupport` (atomic lease release Lua + consumer group + retry pop Lua), `DispatchService` (3-layer concurrency safety, canonical `riders -> orders -> dispatch_offers` lock order, lazy expiry commit on late accept, reject re-dispatch), `OutboxPublisher` (`FOR UPDATE SKIP LOCKED`), `DispatchWorker` (Java 21 virtual thread blocking `XREADGROUP` + stuck message reclaim), `OfferExpirySweeper` (30s expiry + `OfflineRiderListener` hook + retry promoter), and `DispatchController`.
- Added 15 new unit and MockMvc tests covering candidate ranking/load spreading, queue/lease/worker ack behavior, authorization/lease guards, and dispatch controller contracts (56 total passing).
