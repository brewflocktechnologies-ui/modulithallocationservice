-- Allocation engine core (spec sections 2, 3, 7). Every table is tenant-scoped (INV-3).
-- Queue, idempotency, decision, audit and flag tables arrive with their own slices.

CREATE TABLE allocation_policy (
    id                    BIGINT GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
    tenant_id             BIGINT      NOT NULL REFERENCES chat_tenant (id),
    scope_type            VARCHAR(10) NOT NULL CHECK (scope_type IN ('SYSTEM', 'TENANT', 'TEAM', 'INBOX')),
    scope_id              BIGINT      NOT NULL,
    strategy              VARCHAR(30),
    max_active_chats      INT CHECK (max_active_chats BETWEEN 1 AND 99),
    queue_enabled         BOOLEAN,
    skill_routing_enabled BOOLEAN,
    version               BIGINT      NOT NULL DEFAULT 0,
    UNIQUE (tenant_id, scope_type, scope_id)
);

CREATE TABLE allocation_agent_capacity (
    id               BIGINT GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
    tenant_id        BIGINT NOT NULL,
    agent_id         BIGINT NOT NULL,
    inbox_id         BIGINT,
    max_active_chats INT    NOT NULL CHECK (max_active_chats BETWEEN 1 AND 99),
    FOREIGN KEY (tenant_id, agent_id) REFERENCES chat_agent (tenant_id, id),
    FOREIGN KEY (tenant_id, inbox_id) REFERENCES chat_inbox (tenant_id, id)
);
CREATE UNIQUE INDEX uq_agent_capacity_global ON allocation_agent_capacity (tenant_id, agent_id)
    WHERE inbox_id IS NULL;
CREATE UNIQUE INDEX uq_agent_capacity_inbox ON allocation_agent_capacity (tenant_id, agent_id, inbox_id)
    WHERE inbox_id IS NOT NULL;

-- The hot row: one counter per agent across all inboxes (spec Q1 / CAP-3).
CREATE TABLE allocation_agent_state (
    tenant_id         BIGINT NOT NULL,
    agent_id          BIGINT NOT NULL,
    active_chat_count INT    NOT NULL DEFAULT 0 CHECK (active_chat_count >= 0),
    last_assigned_at  TIMESTAMPTZ,
    version           BIGINT NOT NULL DEFAULT 0,
    PRIMARY KEY (tenant_id, agent_id),
    FOREIGN KEY (tenant_id, agent_id) REFERENCES chat_agent (tenant_id, id)
);

CREATE TABLE allocation_assignment (
    id              BIGINT GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
    tenant_id       BIGINT      NOT NULL,
    inbox_id        BIGINT      NOT NULL,
    conversation_id BIGINT      NOT NULL,
    agent_id        BIGINT      NOT NULL,
    status          VARCHAR(10) NOT NULL CHECK (status IN ('ACTIVE', 'RELEASED')),
    assigned_at     TIMESTAMPTZ NOT NULL DEFAULT now(),
    released_at     TIMESTAMPTZ,
    release_reason  VARCHAR(20) CHECK (release_reason IN
        ('RESOLVED', 'CLOSED', 'MANUAL', 'AGENT_OFFLINE', 'TRANSFERRED', 'REASSIGNED', 'SNOOZED')),
    strategy        VARCHAR(30) NOT NULL,
    decision_id     BIGINT,
    CHECK ((status = 'ACTIVE' AND released_at IS NULL AND release_reason IS NULL)
        OR (status = 'RELEASED' AND released_at IS NOT NULL AND release_reason IS NOT NULL)),
    FOREIGN KEY (tenant_id, conversation_id) REFERENCES chat_conversation (tenant_id, id),
    FOREIGN KEY (tenant_id, agent_id) REFERENCES chat_agent (tenant_id, id),
    FOREIGN KEY (tenant_id, inbox_id) REFERENCES chat_inbox (tenant_id, id)
);

-- INV-2: at most one ACTIVE assignment per conversation, enforced by the database.
CREATE UNIQUE INDEX uq_assignment_one_active ON allocation_assignment (tenant_id, conversation_id)
    WHERE status = 'ACTIVE';
CREATE INDEX idx_assignment_agent_active ON allocation_assignment (tenant_id, agent_id)
    WHERE status = 'ACTIVE';
CREATE INDEX idx_assignment_conversation ON allocation_assignment (tenant_id, conversation_id, assigned_at DESC);
