-- Retry-safe API (spec section 10, FR-18). The primary key makes a second insert for the same
-- (tenant, key, operation) fail before any allocation logic runs (INV-4).

CREATE TABLE allocation_idempotency (
    tenant_id       BIGINT       NOT NULL REFERENCES chat_tenant (id),
    idempotency_key VARCHAR(100) NOT NULL,
    operation       VARCHAR(20)  NOT NULL,
    request_hash    CHAR(64)     NOT NULL,
    status          VARCHAR(12)  NOT NULL CHECK (status IN ('IN_PROGRESS', 'COMPLETED')),
    response_status INT,
    response_body   TEXT,
    created_at      TIMESTAMPTZ  NOT NULL DEFAULT now(),
    expires_at      TIMESTAMPTZ  NOT NULL,
    PRIMARY KEY (tenant_id, idempotency_key, operation),
    CHECK ((status = 'IN_PROGRESS' AND response_status IS NULL AND response_body IS NULL)
        OR (status = 'COMPLETED' AND response_status IS NOT NULL AND response_body IS NOT NULL))
);
CREATE INDEX idx_allocation_idempotency_expiry ON allocation_idempotency (expires_at);
