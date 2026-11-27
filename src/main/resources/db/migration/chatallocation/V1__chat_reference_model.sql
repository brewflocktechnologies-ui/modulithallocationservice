-- Minimal stand-ins for the entities the allocation engine consumes by reference
-- (spec section 2: tenant, inbox, agent, membership, presence, conversation).
-- A real conversation/agent module would own these; the engine only reads them,
-- except chat_conversation.assignee_agent_id, which it writes in the allocation
-- transaction (spec Q2).

CREATE TABLE chat_tenant (
    id   BIGINT GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
    name VARCHAR(100) NOT NULL
);

CREATE TABLE chat_inbox (
    id        BIGINT GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
    tenant_id BIGINT       NOT NULL REFERENCES chat_tenant (id),
    team_id   BIGINT,
    name      VARCHAR(100) NOT NULL,
    UNIQUE (tenant_id, id)
);

CREATE TABLE chat_agent (
    id                BIGINT GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
    tenant_id         BIGINT       NOT NULL REFERENCES chat_tenant (id),
    name              VARCHAR(100) NOT NULL,
    active            BOOLEAN      NOT NULL DEFAULT TRUE,
    can_receive_chats BOOLEAN      NOT NULL DEFAULT TRUE,
    UNIQUE (tenant_id, id)
);

CREATE TABLE chat_agent_inbox (
    tenant_id BIGINT NOT NULL,
    agent_id  BIGINT NOT NULL,
    inbox_id  BIGINT NOT NULL,
    PRIMARY KEY (tenant_id, agent_id, inbox_id),
    FOREIGN KEY (tenant_id, agent_id) REFERENCES chat_agent (tenant_id, id),
    FOREIGN KEY (tenant_id, inbox_id) REFERENCES chat_inbox (tenant_id, id)
);
CREATE INDEX idx_chat_agent_inbox_inbox ON chat_agent_inbox (tenant_id, inbox_id);

CREATE TABLE chat_agent_presence (
    tenant_id    BIGINT      NOT NULL,
    agent_id     BIGINT      NOT NULL,
    status       VARCHAR(10) NOT NULL CHECK (status IN ('ONLINE', 'AWAY', 'OFFLINE')),
    last_seen_at TIMESTAMPTZ NOT NULL,
    PRIMARY KEY (tenant_id, agent_id),
    FOREIGN KEY (tenant_id, agent_id) REFERENCES chat_agent (tenant_id, id)
);

CREATE TABLE chat_conversation (
    id                BIGINT GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
    tenant_id         BIGINT      NOT NULL,
    inbox_id          BIGINT      NOT NULL,
    status            VARCHAR(20) NOT NULL
        CHECK (status IN ('OPEN', 'PENDING', 'IN_PROGRESS', 'SNOOZED', 'RESOLVED', 'CLOSED')),
    assignee_agent_id BIGINT,
    created_at        TIMESTAMPTZ NOT NULL DEFAULT now(),
    UNIQUE (tenant_id, id),
    FOREIGN KEY (tenant_id, inbox_id) REFERENCES chat_inbox (tenant_id, id),
    FOREIGN KEY (tenant_id, assignee_agent_id) REFERENCES chat_agent (tenant_id, id)
);
