-- V2: Orders, audit events, idempotency keys, payment webhook dedupe,
-- transactional outbox, dispatch offers (with zero-double-assignment constraints),
-- and cold-path rider location history.

CREATE TABLE orders (
    id                UUID             PRIMARY KEY,
    customer_id       UUID             NOT NULL REFERENCES users (id),
    restaurant_id     UUID             NOT NULL REFERENCES restaurants (id),
    assigned_rider_id UUID             REFERENCES riders (id),
    status            VARCHAR(20)      NOT NULL DEFAULT 'PLACED',
    payment_status    VARCHAR(20)      NOT NULL DEFAULT 'PENDING',
    subtotal          NUMERIC(10, 2)   NOT NULL,
    surge_multiplier  NUMERIC(4, 2)    NOT NULL DEFAULT 1.00,
    total             NUMERIC(10, 2)   NOT NULL,
    items             JSONB            NOT NULL DEFAULT '[]'::jsonb,
    pickup_lat        DOUBLE PRECISION NOT NULL,
    pickup_lng        DOUBLE PRECISION NOT NULL,
    dropoff_lat       DOUBLE PRECISION NOT NULL,
    dropoff_lng       DOUBLE PRECISION NOT NULL,
    pickup_geohash    VARCHAR(12)      NOT NULL,
    batch_id          UUID,
    eta_seconds       INT,
    cancel_reason     VARCHAR(255),
    placed_at         TIMESTAMPTZ      NOT NULL DEFAULT NOW(),
    accepted_at       TIMESTAMPTZ,
    ready_at          TIMESTAMPTZ,
    picked_up_at      TIMESTAMPTZ,
    delivered_at      TIMESTAMPTZ,
    cancelled_at      TIMESTAMPTZ,
    updated_at        TIMESTAMPTZ      NOT NULL DEFAULT NOW(),
    CONSTRAINT chk_orders_status CHECK (
        status IN ('PLACED', 'ACCEPTED', 'READY', 'PICKED_UP', 'DELIVERED', 'CANCELLED')
    ),
    CONSTRAINT chk_orders_payment_status CHECK (
        payment_status IN ('PENDING', 'PAID', 'FAILED', 'REFUNDED')
    ),
    CONSTRAINT chk_orders_subtotal_non_neg CHECK (subtotal >= 0),
    CONSTRAINT chk_orders_total_non_neg CHECK (total >= 0),
    CONSTRAINT chk_orders_surge_bounds CHECK (surge_multiplier >= 1.00 AND surge_multiplier <= 3.00),
    CONSTRAINT chk_orders_pickup_lat CHECK (pickup_lat BETWEEN -90 AND 90),
    CONSTRAINT chk_orders_pickup_lng CHECK (pickup_lng BETWEEN -180 AND 180),
    CONSTRAINT chk_orders_dropoff_lat CHECK (dropoff_lat BETWEEN -90 AND 90),
    CONSTRAINT chk_orders_dropoff_lng CHECK (dropoff_lng BETWEEN -180 AND 180),
    CONSTRAINT chk_orders_eta_non_neg CHECK (eta_seconds IS NULL OR eta_seconds >= 0)
);

CREATE INDEX idx_orders_customer_placed ON orders (customer_id, placed_at DESC);
CREATE INDEX idx_orders_restaurant_status ON orders (restaurant_id, status);
CREATE INDEX idx_orders_assigned_rider_active ON orders (assigned_rider_id, status)
    WHERE assigned_rider_id IS NOT NULL AND status IN ('READY', 'PICKED_UP');
CREATE INDEX idx_orders_status_placed ON orders (status, placed_at);
CREATE INDEX idx_orders_geohash_placed ON orders (pickup_geohash, placed_at);

CREATE TABLE order_events (
    id          BIGSERIAL   PRIMARY KEY,
    order_id    UUID        NOT NULL REFERENCES orders (id) ON DELETE CASCADE,
    from_status VARCHAR(20),
    to_status   VARCHAR(20) NOT NULL,
    actor_id    UUID,
    actor_role  VARCHAR(20),
    note        VARCHAR(255),
    metadata    JSONB       NOT NULL DEFAULT '{}'::jsonb,
    created_at  TIMESTAMPTZ NOT NULL DEFAULT NOW()
);

CREATE INDEX idx_order_events_order_created ON order_events (order_id, created_at, id);

CREATE TABLE idempotency_keys (
    user_id         UUID         NOT NULL REFERENCES users (id) ON DELETE CASCADE,
    idem_key        VARCHAR(255) NOT NULL,
    request_hash    VARCHAR(64)  NOT NULL,
    order_id        UUID         REFERENCES orders (id) ON DELETE SET NULL,
    response_status INT          NOT NULL,
    response_body   JSONB        NOT NULL,
    created_at      TIMESTAMPTZ  NOT NULL DEFAULT NOW(),
    PRIMARY KEY (user_id, idem_key)
);

CREATE TABLE webhook_events (
    event_id     VARCHAR(255) PRIMARY KEY,
    event_type   VARCHAR(100) NOT NULL,
    order_id     UUID         REFERENCES orders (id) ON DELETE SET NULL,
    processed_at TIMESTAMPTZ  NOT NULL DEFAULT NOW()
);

-- Transactional outbox: written in the same DB transaction as state changes (e.g. READY)
-- so an async dispatch job is never lost if Redis publish fails mid-request.
CREATE TABLE outbox_events (
    id           BIGSERIAL    PRIMARY KEY,
    topic        VARCHAR(100) NOT NULL,
    aggregate_id UUID         NOT NULL,
    payload      JSONB        NOT NULL,
    attempts     INT          NOT NULL DEFAULT 0,
    published_at TIMESTAMPTZ,
    created_at   TIMESTAMPTZ  NOT NULL DEFAULT NOW()
);

CREATE INDEX idx_outbox_unpublished ON outbox_events (id) WHERE published_at IS NULL;

CREATE TABLE dispatch_offers (
    id           UUID             PRIMARY KEY,
    order_id     UUID             NOT NULL REFERENCES orders (id) ON DELETE CASCADE,
    rider_id     UUID             NOT NULL REFERENCES riders (id) ON DELETE CASCADE,
    attempt_no   INT              NOT NULL CHECK (attempt_no >= 1),
    status       VARCHAR(20)      NOT NULL DEFAULT 'OFFERED',
    distance_km  DOUBLE PRECISION,
    is_batched   BOOLEAN          NOT NULL DEFAULT FALSE,
    offered_at   TIMESTAMPTZ      NOT NULL DEFAULT NOW(),
    expires_at   TIMESTAMPTZ      NOT NULL,
    responded_at TIMESTAMPTZ,
    CONSTRAINT chk_dispatch_offers_status CHECK (
        status IN ('OFFERED', 'ACCEPTED', 'EXPIRED', 'REJECTED', 'SUPERSEDED')
    )
);

-- Database-level safety net: at most ONE active offer or accepted assignment per order.
CREATE UNIQUE INDEX uniq_active_offer_per_order
    ON dispatch_offers (order_id)
    WHERE status IN ('OFFERED', 'ACCEPTED');

-- Prevents offering the same order twice concurrently to the same rider.
CREATE UNIQUE INDEX uniq_open_offer_order_rider
    ON dispatch_offers (order_id, rider_id)
    WHERE status = 'OFFERED';

CREATE INDEX idx_dispatch_offers_rider_open
    ON dispatch_offers (rider_id, expires_at)
    WHERE status = 'OFFERED';

CREATE INDEX idx_dispatch_offers_expiring
    ON dispatch_offers (expires_at)
    WHERE status = 'OFFERED';

-- Cold-path location history populated by periodic batched flushes (never per 5s ping).
CREATE TABLE rider_location_history (
    id          BIGSERIAL        PRIMARY KEY,
    rider_id    UUID             NOT NULL REFERENCES riders (id) ON DELETE CASCADE,
    lat         DOUBLE PRECISION NOT NULL,
    lng         DOUBLE PRECISION NOT NULL,
    recorded_at TIMESTAMPTZ      NOT NULL DEFAULT NOW()
);

CREATE INDEX idx_rider_loc_hist_rider_ts ON rider_location_history (rider_id, recorded_at DESC);
