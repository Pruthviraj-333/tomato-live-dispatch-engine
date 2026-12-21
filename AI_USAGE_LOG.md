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
