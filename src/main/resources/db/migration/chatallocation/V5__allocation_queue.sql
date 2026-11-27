-- Durable allocation queue (spec section 8). A conversation waits here when nobody has capacity.

CREATE TABLE allocation_queue (
    id              BIGINT GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
    tenant_id       BIGINT      NOT NULL,
    inbox_id        BIGINT      NOT NULL,
    conversation_id BIGINT      NOT NULL,
    priority        INT         NOT NULL DEFAULT 0,
    -- FIFO key (allocation.queue.order=EARLIEST_CREATED): the conversation's creation time. enqueued_at is
    -- when the row was written and is informational.
    order_key       TIMESTAMPTZ NOT NULL,
    enqueued_at     TIMESTAMPTZ NOT NULL DEFAULT now(),
    status          VARCHAR(10) NOT NULL
        CHECK (status IN ('PENDING', 'CLAIMED', 'ASSIGNED', 'CANCELLED', 'FAILED')),
    attempts        INT         NOT NULL DEFAULT 0,
    next_attempt_at TIMESTAMPTZ NOT NULL DEFAULT now(),
    claimed_by      VARCHAR(100),
    claimed_at      TIMESTAMPTZ,
    FOREIGN KEY (tenant_id, conversation_id) REFERENCES chat_conversation (tenant_id, id),
    FOREIGN KEY (tenant_id, inbox_id) REFERENCES chat_inbox (tenant_id, id)
);

-- A conversation can wait in the queue at most once at a time.
CREATE UNIQUE INDEX uq_queue_one_live ON allocation_queue (tenant_id, conversation_id)
    WHERE status IN ('PENDING', 'CLAIMED');

-- The dispatcher's ordered scan (FR-14) and the per-tenant depth count (FR-16).
CREATE INDEX idx_queue_pending ON allocation_queue (tenant_id, inbox_id, priority DESC, order_key, id)
    WHERE status = 'PENDING';
CREATE INDEX idx_queue_claimed ON allocation_queue (tenant_id, inbox_id)
    WHERE status = 'CLAIMED';
CREATE INDEX idx_queue_due ON allocation_queue (next_attempt_at)
    WHERE status = 'PENDING';
CREATE INDEX idx_queue_stale_claims ON allocation_queue (claimed_at)
    WHERE status = 'CLAIMED';
