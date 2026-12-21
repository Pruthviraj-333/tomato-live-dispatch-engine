-- V1: Users, riders, and restaurants (auth + eval actors foundation).
-- Orders, payments, idempotency keys, outbox, and dispatch offers are added in V2.

CREATE TABLE users (
    id            UUID PRIMARY KEY,
    email         VARCHAR(255) NOT NULL UNIQUE,
    password_hash VARCHAR(255) NOT NULL,
    full_name     VARCHAR(150) NOT NULL,
    role          VARCHAR(20)  NOT NULL,
    is_eval       BOOLEAN      NOT NULL DEFAULT FALSE,
    created_at    TIMESTAMPTZ  NOT NULL DEFAULT NOW(),
    CONSTRAINT chk_users_role CHECK (role IN ('CUSTOMER', 'RESTAURANT', 'RIDER', 'ADMIN'))
);

CREATE TABLE riders (
    id                 UUID PRIMARY KEY,
    user_id            UUID             NOT NULL UNIQUE REFERENCES users (id) ON DELETE CASCADE,
    capacity           INT              NOT NULL DEFAULT 2,
    active_order_count INT              NOT NULL DEFAULT 0,
    is_online          BOOLEAN          NOT NULL DEFAULT FALSE,
    last_lat           DOUBLE PRECISION,
    last_lng           DOUBLE PRECISION,
    last_seen_at       TIMESTAMPTZ,
    created_at         TIMESTAMPTZ      NOT NULL DEFAULT NOW(),
    CONSTRAINT chk_riders_capacity_bounds CHECK (capacity >= 1 AND capacity <= 10),
    -- Database-level safety net: makes over-capacity impossible even under parallel dispatch.
    CONSTRAINT chk_riders_active_within_capacity CHECK (active_order_count >= 0 AND active_order_count <= capacity),
    CONSTRAINT chk_riders_lat_range CHECK (last_lat IS NULL OR (last_lat BETWEEN -90 AND 90)),
    CONSTRAINT chk_riders_lng_range CHECK (last_lng IS NULL OR (last_lng BETWEEN -180 AND 180))
);

CREATE INDEX idx_riders_available ON riders (is_online, active_order_count) WHERE is_online = TRUE;
CREATE INDEX idx_riders_last_seen ON riders (last_seen_at) WHERE is_online = TRUE;

CREATE TABLE restaurants (
    id         UUID PRIMARY KEY,
    user_id    UUID             NOT NULL REFERENCES users (id) ON DELETE CASCADE,
    name       VARCHAR(200)     NOT NULL,
    lat        DOUBLE PRECISION NOT NULL,
    lng        DOUBLE PRECISION NOT NULL,
    geohash    VARCHAR(12)      NOT NULL,
    created_at TIMESTAMPTZ      NOT NULL DEFAULT NOW(),
    CONSTRAINT chk_restaurants_lat_range CHECK (lat BETWEEN -90 AND 90),
    CONSTRAINT chk_restaurants_lng_range CHECK (lng BETWEEN -180 AND 180)
);

CREATE INDEX idx_restaurants_user_id ON restaurants (user_id);
CREATE INDEX idx_restaurants_geohash ON restaurants (geohash);
