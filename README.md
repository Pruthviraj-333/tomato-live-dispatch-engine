# Tomato Live — Order Dispatch & Live Tracking Backend

High-concurrency backend for food order dispatch, rider location ingestion, live SSE order tracking, signed payment webhooks, and grounded AI support.

## Tech Stack
- **Language / Runtime:** Java 21 (Virtual Threads enabled)
- **Framework:** Spring Boot 3.4 (MVC, Security, Validation, JDBC, Actuator)
- **Database:** PostgreSQL 16 + `JdbcClient` + Flyway SQL migrations
- **Cache / GEO / Queue / PubSub:** Redis 7 (GEO, ZSET heartbeat, Streams dispatch queue, Pub/Sub, Lua rate limiter)
- **API Docs:** OpenAPI 3.1 / Swagger UI at `/docs` (`/openapi.json`)
- **AI Support:** Groq OpenAI-compatible tool-calling API (with grounded deterministic fallback)
- **Deployment Target:** Docker Compose on AWS EC2 (PostgreSQL + Redis + Spring Boot + Caddy TLS)

## Feature Status
| Requirement | Status | Notes |
|---|---|---|
| M1 Auth, roles, validation, unified error format, `/docs` | Implemented | JWT HS256, `customer`/`restaurant`/`rider`/`admin`, `POST /api/eval/actors` |
| M2 Order state machine & idempotent creation | Implemented | Strict transitions, cancellation rules, advisory-locked `Idempotency-Key`, transactional outbox |
| M3 Rider locations (Redis GEO + 60s offline detection) | Implemented | Single-RTT Redis pipeline, atomic Lua offline eviction, 30s batched history flush |
| M4 Async dispatch queue & concurrency safety | Implemented | Outbox + Redis Streams worker, 30s offer timeout, canonical lock order, partial unique index, retry ZSET |
| M5 Live tracking (SSE) & ETA | Implemented | `GET /api/orders/:id/track` SSE + snapshot, Redis Pub/Sub bridge, cached route context, stage-aware ETA, proxy-safe headers |
| M6 Payment webhook (HMAC-SHA256 + replay/idempotency) | Implemented | Raw-byte constant-time HMAC, ±5m replay window, `webhook_events` dedupe, payment-gated `ACCEPTED` |
| M7 AI support (Groq tool calls + delay classifier) | Implemented | `POST /api/support/ask` (4 authorized read-only tools + deterministic fallback), admin `GET /api/ops/delays` |
| Bonus: Batching, Surge, Rate Limiting | Implemented | 2-order route batching with shared `batch_id`, geohash surge + starvation-free priority (`GET /api/ops/surge`, `GET /api/surge`), Redis Lua sliding-window rate limiter |
| G1 Integration race tests & G2 Simulator | Implemented | 7 Testcontainers race tests (Postgres 16 + Redis 7) + zero-dep Java 21 simulator (`100` riders, `200` orders: 0 errors, 0 double assignments) |

## Quick Start (Local)

1. Copy `.env.example` to `.env` and customize values if needed:
   ```bash
   cp .env.example .env
   ```
2. Start PostgreSQL and Redis:
   ```bash
   docker compose up -d
   ```
3. Build and run (with Java 21 — no global Maven install needed):
   ```bash
   ./mvnw spring-boot:run      # macOS/Linux
   .\mvnw.cmd spring-boot:run  # Windows PowerShell
   ```
   Or build via Docker:
   ```bash
   docker build -t tomato-live .
   ```
4. Verify:
   - Liveness: `GET http://localhost:8080/health`
   - Readiness (Postgres + Redis): `GET http://localhost:8080/ready`
   - Swagger UI: `http://localhost:8080/docs`

## Environment Variables
See [`.env.example`](.env.example) for the complete list. Key deployment flags:
- `SPRING_PROFILES_ACTIVE=prod`
- `ENABLE_EVAL_HOOKS=true` (enables `POST /api/eval/actors` on the evaluation deployment)
- `PAYMENT_WEBHOOK_SECRET=whsec_aiopen_r2_test` (set only via runtime env, never committed)
- `JWT_SECRET` (minimum 32 random bytes)
- `AI_BASE_URL=https://api.groq.com/openai/v1`, `AI_API_KEY`, `AI_MODEL=llama-3.3-70b-versatile`

## Test Logins
During evaluation, test actors are provisioned dynamically via `POST /api/eval/actors` (enabled by `ENABLE_EVAL_HOOKS=true`). Self-registration is also open for `customer`, `restaurant`, and `rider` accounts at `POST /api/auth/register`.

## Verification & Load Benchmark
- **Unit & MockMvc suite:** `./mvnw test` (`107` tests passing).
- **Testcontainers concurrency suite (Postgres 16 + Redis 7):**
  ```bash
  ./mvnw -Dtest=DispatchRaceIntegrationTest -Dapi.version=1.44 test
  ```
  (`-Dapi.version=1.44` is only needed on Docker Engine 29+ with Testcontainers 1.20.x.) Verifies 20-thread idempotent creation, 10-thread webhook dedupe, 20-worker single-offer dispatch, 50-thread single-offer accept, capacity enforcement under parallel accepts, accept-after-timeout expiry + re-dispatch, 60s Lua offline eviction, Lua rate limiting, and grounded AI support (`7/7` passing).
- **End-to-end simulator (`simulator/TomatoSimulator.java`):**
  ```bash
  java simulator/TomatoSimulator.java --base-url=http://localhost:8080 --riders=100 --orders=200 --duration-seconds=60
  ```
  Recorded result against the packaged fat JAR (`prod` profile, PostgreSQL 16 + Redis 7):
  - `200 / 200` orders created, paid (HMAC webhook), dispatched, picked up, and delivered in `67s`
  - `1,104` rider GPS pings ingested
  - Assignment latency (incl. 1.5s rider poll interval): `p50=1104ms`, `p95=1806ms`
  - `0` HTTP errors, `0` 409 conflicts, `0` double assignments, `0` capacity violations

## Architecture & Trade-Offs
See [`ARCHITECTURE.md`](ARCHITECTURE.md).

## AI Usage Log
See [`AI_USAGE_LOG.md`](AI_USAGE_LOG.md).
