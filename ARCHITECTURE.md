# Tomato Live — Architecture & Engineering Design

## 1. High-Level Architecture

Tomato Live runs as a single modular Spring Boot 3.4 / Java 21 deployable (with Virtual Threads enabled) backed by **PostgreSQL 16** (authoritative source of truth) and **Redis 7** (geospatial hot path, Streams queue, Pub/Sub fan-out, and atomic Lua scripts). Dispatch always executes **asynchronously** outside HTTP request threads; the API and worker can also run as separate processes by toggling `DISPATCH_RUN_WORKER_IN_PROCESS=false`.

```mermaid
flowchart LR
    C["Customer / Restaurant / Rider / Simulator"] --> Caddy["Caddy TLS Proxy"]
    Caddy --> API["Spring Boot API + Auth + Rate Limiter"]
    API -->|"Orders, Payments, State, Outbox"| PG[("PostgreSQL 16")]
    API -->|"GEOADD / Heartbeat ZSET (1 RTT)"| R[("Redis 7")]
    API -->|"HMAC Raw-Byte Webhook"| PG
    PG -->|"FOR UPDATE SKIP LOCKED"| OB["OutboxPublisher (Priority Sort)"]
    OB -->|"XADD dispatch:stream"| Q[("Redis Streams")]
    Q -->|"XREADGROUP BLOCK (Virtual Thread)"| W["DispatchWorker"]
    W -->|"GEOSEARCH + Batching + Locks"| R
    W -->|"Offer / Accept / Expire"| PG
    SW["OfferExpirySweeper + OfflineRiderSweeper"] -->|"30s Timeout / 60s Silence"| PG
    SW -->|"Atomic Lua Eviction"| R
    R -->|"Pub/Sub track:order:*"| SSE["SseHub (/api/orders/:id/track)"]
    SSE --> C
    API -->|"Authorized Read-Only Tool Calls"| AI["Groq Support Agent (+ Fallback)"]
    AI --> PG
    AI --> R
```

## 2. Data Model

- **`users`**: Accounts with role check (`CUSTOMER`, `RESTAURANT`, `RIDER`, `ADMIN`) and `is_eval` flag preventing password login on dynamically provisioned eval actors.
- **`riders`**: `capacity`, `active_order_count`, `is_online`, `last_lat`, `last_lng`, `last_seen_at`. Hard DB constraint: `CHECK (active_order_count >= 0 AND active_order_count <= capacity)`.
- **`restaurants`**: Coordinates and precision-6 `geohash` for zone-level surge calculation.
- **`orders`**: Full lifecycle timestamps (`placed_at`, `accepted_at`, `ready_at`, `picked_up_at`, `delivered_at`, `cancelled_at`), `payment_status`, `subtotal`, `surge_multiplier`, `total`, `assigned_rider_id`, `batch_id`, and `eta_seconds`.
- **`order_events`**: Append-only audit log of every state transition, dispatch offer, acceptance, rejection, and payment verification — feeds both tracking timelines and AI delay classification.
- **`idempotency_keys`**: Composite PK `(user_id, idem_key)` storing `request_hash` (SHA-256 of canonical payload) and cached response JSON.
- **`webhook_events`**: `event_id` PK ensuring exactly-once webhook processing via `ON CONFLICT DO NOTHING`.
- **`outbox_events`**: Written inside the same DB transaction as `READY` / re-dispatch events, relayed safely via `FOR UPDATE SKIP LOCKED`.
- **`dispatch_offers`**: Attempt history with two partial unique indexes:
  - `uniq_active_offer_per_order` on `(order_id) WHERE status IN ('OFFERED', 'ACCEPTED')`
  - `uniq_open_offer_order_rider` on `(order_id, rider_id) WHERE status = 'OFFERED'`
- **`rider_location_history`**: Cold-path snapshots written in 30s bulk batches (never on individual 5s GPS pings).

## 3. Core Engineering Guarantees

### Preventing Double Assignment & Over-Capacity (3 Layers)
1. **Redis Per-Order Lease (Optimization):** `SET dispatch:lock:<orderId> <token> NX PX 5000` with compare-and-delete Lua release avoids redundant parallel worker effort.
2. **Canonical Row-Lock Ordering (Deadlock Freedom):** Every concurrent mutation (`OrderService.updateStatus`, `DispatchService.createOfferAtomically`, `acceptOffer`, `rejectOffer`) acquires PostgreSQL row locks in the exact same order: **`riders` → `orders` → `dispatch_offers`**.
3. **Database Constraints (Safety Net):** Partial unique index `uniq_active_offer_per_order` guarantees at most one `OFFERED` or `ACCEPTED` offer per order, and `CHECK (active_order_count <= capacity)` makes over-capacity mathematically impossible even if application code regressed.

Additionally, `RiderCandidateSelector` caps concurrent open offers per rider to `capacity - active_order_count` (re-checked under the rider row lock) so burst demand fans out across available riders instead of piling onto one rider.

### Late Accept After Offer Timeout
When a rider calls `POST /api/riders/{id}/offers/{offerId}/accept` after the 30s TTL:
- Under the `riders -> orders -> dispatch_offers` lock, `acceptOffer` sees `expires_at <= now`.
- It updates the offer to `EXPIRED`, inserts a re-dispatch row into `outbox_events`, **commits the transaction cleanly**, and only *then* throws `409 Conflict (OFFER_EXPIRED)`.
- Meanwhile, `OfferExpirySweeper` uses `FOR UPDATE SKIP LOCKED` on `status = 'OFFERED' AND expires_at <= NOW()`. Both paths contend on the same offer row lock: exactly one wins, and the order is always re-dispatched cleanly.

### High-Frequency Location Write Scaling
- **Target load:** 50,000 orders/day in one city → roughly 1,000–5,000 peak concurrent riders → **200–1,000 pings/sec** at 5s intervals (single Redis node handles 50k–100k ops/sec easily).
- **Hot path (1 Redis round-trip, 0 Postgres writes):** Each `POST /api/riders/{id}/location` pipelines `GEOADD riders:geo`, `ZADD riders:heartbeat`, `HMSET rider:state:<id>`, `EXPIRE`, `SADD riders:dirty`, and `SMEMBERS rider:active_orders:<id>`.
- **Postgres sync:** Updated only once on offline → online transition and in bulk every 30s by `LocationHistoryFlusher` (with dirty-ID re-queue on failure).
- **Offline detection (60s):** `OfflineRiderSweeper` evicts riders via an atomic Lua script (`ZSCORE <= cutoff` check before `ZREM`), preventing a live ping arriving mid-sweep from being mistakenly evicted. PostgreSQL mirrors `is_online = FALSE` guarded by `WHERE last_seen_at <= cutoff`.

### Realtime SSE Tracking & ETA
- `SseHub` caches an immutable `OrderRouteContext` per subscribed order so incoming Redis Pub/Sub `location` events recompute stage-aware ETA (`to_pickup`, `to_dropoff`, `pending_assignment`) with **zero database queries per ping**.
- Spring Security permits `DispatcherType.ASYNC` and `ERROR` so `SseEmitter` completion/timeout never triggers a spurious `401`.
- Writes are synchronized per emitter, `: keepalive` comments fire every 15s, and `Caddyfile` disables proxy buffering (`flush_interval -1`).

### Payment Webhook Security & Idempotency
- Reads exact raw request `byte[]` before JSON parsing; verifies `X-Signature: t=<unix>,v1=<hex HMAC-SHA256(secret, "<t>.<raw body>")>` with `MessageDigest.isEqual` (constant time) and rejects timestamps outside ±300s (`401`).
- Locks the order row first, then inserts `event_id` into `webhook_events` (`ON CONFLICT DO NOTHING`) so parallel duplicate deliveries return `200 { "duplicate": true }` with zero side effects.
- `PLACED -> ACCEPTED` strictly requires `payment_status = PAID` (otherwise `409 PAYMENT_REQUIRED`). Cancelled orders receiving late payments are marked `REFUNDED` instead of resurrected.

### Grounded AI Support (Groq + Read-Only Tools)
- Exposes 4 read-only tools (`get_order_status`, `get_order_timeline`, `get_rider_eta`, `classify_delay_reason`), each enforcing actor-scoped authorization inside `OrderSupportTools` so prompt injection cannot leak other customers' orders.
- Refuses LLM replies with zero tool calls, attaches structured fields (`status`, `eta_seconds`, `delay_reason`) directly from tool results, and falls back transparently to a deterministic template grounded in those same tool outputs if Groq is unavailable.

## 4. Bonus Features & Trade-Offs

| Feature | Design | Key Trade-Off |
|---|---|---|
| **Route-aware 2-order batching** | Idle riders always preferred first in a radius; riders with 1 order and `capacity >= 2` qualify if pickups ≤ 1.5 km and optimal drop sequence keeps detour ratio ≤ 1.35× (or ≤ 2.5 km; tightened once `PICKED_UP`). | Simple Haversine heuristic avoids external routing API latency/cost, trading slight road-network inaccuracy for sub-millisecond scoring. |
| **Surge-aware assignment** | Per-geohash (precision 6) `demand / max(supply, 1)` multiplier (`1.00–2.50×`), applied on order creation and used with age-based priority `(age/15) + (surge - 1)*2`. | Aging ensures low-surge orders overtake surging orders after ~30–45s so nothing starves. |
| **Sliding-window rate limiting** | Atomic Redis Lua `ZSET` script returning `X-RateLimit-*` and `429 RATE_LIMIT_EXCEEDED`. Keyed by authenticated `user_id` after JWT auth; fails open on Redis error. | Keeps 100+ simulated riders behind one IP completely unthrottled while protecting Groq and login endpoints. |
| **Single EC2 Docker Compose vs ECS/RDS/ElastiCache** | Single EC2 instance (`t3.small`/`t4g.small`) running Spring Boot + PostgreSQL 16 + Redis 7 + Caddy TLS. | Eliminates cold starts, cuts cross-AZ DB/Redis latency to sub-ms, and keeps hosting cost low; horizontal scaling path is already supported by setting `DISPATCH_RUN_WORKER_IN_PROCESS=false`, using managed RDS/ElastiCache, and relying on Redis Pub/Sub + `SKIP LOCKED` outbox. |

## 5. Measured Verification Results

- **Testcontainers concurrency suite (`DispatchRaceIntegrationTest`, PostgreSQL 16 + Redis 7):** `7 / 7` passing (20x parallel idempotent create, 10x parallel webhook dedupe, 20x parallel dispatch workers, 50x parallel accepts on 1 offer, capacity limit enforcement under parallel accepts, accept-after-timeout expiry + re-dispatch, 60s Lua offline eviction + Lua rate limiter + grounded AI support).
- **End-to-end simulator (`simulator/TomatoSimulator.java`, 100 moving riders, 200 orders in 60s, `prod` profile):** `200 / 200` orders completed in `67s`, `1,104` GPS pings, assignment latency `p50=1104ms` / `p95=1806ms`, `0` HTTP errors, `0` conflicts, `0` double assignments, `0` capacity violations.
