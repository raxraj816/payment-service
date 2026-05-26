-- V1__init_payments_schema.sql
-- Initial schema for the Payment Service

CREATE EXTENSION IF NOT EXISTS "uuid-ossp";

-- ─── payments ────────────────────────────────────────────────────────────────
CREATE TABLE payments (
    id                UUID            PRIMARY KEY DEFAULT uuid_generate_v4(),
    external_id       VARCHAR(64)     NOT NULL UNIQUE,          -- merchant-visible ID
    status            VARCHAR(32)     NOT NULL,
    amount            NUMERIC(19, 4)  NOT NULL CHECK (amount > 0),
    currency          VARCHAR(3)      NOT NULL,
    merchant_id       VARCHAR(64)     NOT NULL,
    customer_id       VARCHAR(64),
    description       VARCHAR(512),
    metadata          JSONB,
    failure_reason    VARCHAR(512),
    created_at        TIMESTAMPTZ     NOT NULL DEFAULT NOW(),
    updated_at        TIMESTAMPTZ     NOT NULL DEFAULT NOW(),
    authorized_at     TIMESTAMPTZ,
    captured_at       TIMESTAMPTZ,
    failed_at         TIMESTAMPTZ,
    refunded_at       TIMESTAMPTZ,
    version           BIGINT          NOT NULL DEFAULT 0         -- optimistic locking
);

CREATE INDEX idx_payments_status          ON payments (status);
CREATE INDEX idx_payments_merchant_id     ON payments (merchant_id);
CREATE INDEX idx_payments_customer_id     ON payments (customer_id);
CREATE INDEX idx_payments_created_at      ON payments (created_at DESC);
CREATE INDEX idx_payments_external_id     ON payments (external_id);

-- ─── idempotency_records ─────────────────────────────────────────────────────
-- Durable store for idempotency (Redis is the fast path; this is the source of truth)
CREATE TABLE idempotency_records (
    idempotency_key   VARCHAR(255)    PRIMARY KEY,
    request_hash      VARCHAR(64)     NOT NULL,  -- SHA-256 of the request body
    response_body     TEXT            NOT NULL,
    http_status       INT             NOT NULL,
    payment_id        UUID            REFERENCES payments(id),
    created_at        TIMESTAMPTZ     NOT NULL DEFAULT NOW(),
    expires_at        TIMESTAMPTZ     NOT NULL
);

CREATE INDEX idx_idempotency_expires_at   ON idempotency_records (expires_at);
CREATE INDEX idx_idempotency_payment_id   ON idempotency_records (payment_id);

-- ─── payment_events ──────────────────────────────────────────────────────────
-- Outbox table for reliable Kafka event publishing
CREATE TABLE payment_outbox (
    id              UUID            PRIMARY KEY DEFAULT uuid_generate_v4(),
    payment_id      UUID            NOT NULL REFERENCES payments(id),
    event_type      VARCHAR(64)     NOT NULL,
    payload         JSONB           NOT NULL,
    created_at      TIMESTAMPTZ     NOT NULL DEFAULT NOW(),
    published_at    TIMESTAMPTZ,
    retry_count     INT             NOT NULL DEFAULT 0,
    last_error      TEXT
);

CREATE INDEX idx_outbox_unpublished ON payment_outbox (created_at)
    WHERE published_at IS NULL;

-- ─── Auto-update updated_at ──────────────────────────────────────────────────
CREATE OR REPLACE FUNCTION update_updated_at_column()
RETURNS TRIGGER AS $$
BEGIN
    NEW.updated_at = NOW();
    RETURN NEW;
END;
$$ LANGUAGE plpgsql;

CREATE TRIGGER trg_payments_updated_at
    BEFORE UPDATE ON payments
    FOR EACH ROW EXECUTE FUNCTION update_updated_at_column();
