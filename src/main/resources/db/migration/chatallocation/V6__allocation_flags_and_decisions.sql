-- Feature flags, rollout modes and the explainability trace (spec sections 2, 12).

-- Tenant / inbox scoped flags live on the policy rows (spec section 12 storage).
ALTER TABLE allocation_policy
    ADD COLUMN engine_mode         VARCHAR(10) CHECK (engine_mode IN ('LEGACY', 'SHADOW', 'NEW')),
    ADD COLUMN rollout_percent     INT         CHECK (rollout_percent BETWEEN 0 AND 100),
    ADD COLUMN rollout_allowlisted BOOLEAN;

-- System-wide flags: the kill switch, the default mode and the tenant allowlist. They are changed with a SQL
-- write by an operator (FLAG-6: one config write, no redeploy), never over HTTP, because this application has
-- no authentication to protect a system-wide switch. Absent rows fall back to application properties.
CREATE TABLE allocation_system_flag (
    flag_key   VARCHAR(40)  PRIMARY KEY CHECK (flag_key IN ('engine.enabled', 'engine.mode', 'engine.tenant-allowlist')),
    flag_value VARCHAR(2000) NOT NULL,
    updated_at TIMESTAMPTZ  NOT NULL DEFAULT now(),
    CHECK (flag_key <> 'engine.enabled' OR flag_value IN ('true', 'false')),
    CHECK (flag_key <> 'engine.mode' OR flag_value IN ('LEGACY', 'SHADOW', 'NEW')),
    CHECK (flag_key <> 'engine.tenant-allowlist' OR flag_value ~ '^([0-9]+(,[0-9]+)*)?$')
);

-- One row per allocation decision, including shadow and preview decisions (FR-1, FLAG-1, FLAG-2, API-5).
-- Only ids and reason codes are stored (SEC-3).
CREATE TABLE allocation_decision (
    id                   BIGINT GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
    tenant_id            BIGINT      NOT NULL,
    inbox_id             BIGINT      NOT NULL,
    conversation_id      BIGINT      NOT NULL,
    mode                 VARCHAR(10) NOT NULL CHECK (mode IN ('LEGACY', 'SHADOW', 'NEW', 'PREVIEW')),
    mode_reason          VARCHAR(40) NOT NULL,
    outcome              VARCHAR(20) NOT NULL CHECK (outcome IN
        ('ASSIGNED', 'QUEUED', 'NO_CAPACITY', 'NO_ELIGIBLE', 'QUEUE_FULL', 'ENGINE_DISABLED', 'SHADOW', 'PREVIEW')),
    strategy_requested   VARCHAR(30),
    strategy_used        VARCHAR(30),
    candidates_evaluated INT         NOT NULL DEFAULT 0,
    rejections           JSONB       NOT NULL DEFAULT '[]'::jsonb,
    selected_agent_id    BIGINT,
    legacy_agent_id      BIGINT,
    duration_ms          INT         NOT NULL DEFAULT 0,
    created_at           TIMESTAMPTZ NOT NULL DEFAULT now(),
    FOREIGN KEY (tenant_id, conversation_id) REFERENCES chat_conversation (tenant_id, id),
    FOREIGN KEY (tenant_id, inbox_id) REFERENCES chat_inbox (tenant_id, id)
);
CREATE INDEX idx_decision_conversation ON allocation_decision (tenant_id, conversation_id, id DESC);

ALTER TABLE allocation_assignment
    ADD CONSTRAINT fk_assignment_decision FOREIGN KEY (decision_id) REFERENCES allocation_decision (id);

-- Who changed which flag, from what to what (SEC-5). Append only: updates and deletes are refused.
CREATE TABLE allocation_flag_audit (
    id         BIGINT GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
    tenant_id  BIGINT       NOT NULL REFERENCES chat_tenant (id),
    flag_key   VARCHAR(60)  NOT NULL,
    scope_type VARCHAR(10)  NOT NULL,
    scope_id   BIGINT       NOT NULL,
    old_value  VARCHAR(200),
    new_value  VARCHAR(200),
    actor_id   VARCHAR(100),
    changed_at TIMESTAMPTZ  NOT NULL DEFAULT now()
);
CREATE INDEX idx_flag_audit_scope ON allocation_flag_audit (tenant_id, scope_type, scope_id, id DESC);

CREATE FUNCTION allocation_audit_is_append_only() RETURNS trigger AS $$
BEGIN
    RAISE EXCEPTION 'allocation_flag_audit is append only';
END;
$$ LANGUAGE plpgsql;

CREATE TRIGGER allocation_flag_audit_immutable
    BEFORE UPDATE OR DELETE ON allocation_flag_audit
    FOR EACH ROW EXECUTE FUNCTION allocation_audit_is_append_only();
