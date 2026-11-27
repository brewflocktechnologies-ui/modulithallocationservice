-- Append-only history of every allocation state change (spec section 2, FR-11, FR-12).
-- State columns hold ids and reason codes only (SEC-3); the table never receives message content.
CREATE TABLE allocation_audit (
    id              BIGINT GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
    tenant_id       BIGINT      NOT NULL,
    conversation_id BIGINT      NOT NULL,
    event_type      VARCHAR(20) NOT NULL CHECK (event_type IN
        ('ASSIGNED', 'QUEUED', 'RELEASED', 'REASSIGNED', 'QUEUE_CANCELLED', 'QUEUE_FAILED', 'QUEUE_RETRIED')),
    actor_type      VARCHAR(10) NOT NULL CHECK (actor_type IN ('API', 'QUEUE')),
    state_before    JSONB,
    state_after     JSONB,
    correlation_id  VARCHAR(64),
    occurred_at     TIMESTAMPTZ NOT NULL DEFAULT now(),
    FOREIGN KEY (tenant_id, conversation_id) REFERENCES chat_conversation (tenant_id, id)
);
CREATE INDEX idx_audit_conversation ON allocation_audit (tenant_id, conversation_id, id);

CREATE TRIGGER allocation_audit_immutable
    BEFORE UPDATE OR DELETE ON allocation_audit
    FOR EACH ROW EXECUTE FUNCTION allocation_audit_is_append_only();
