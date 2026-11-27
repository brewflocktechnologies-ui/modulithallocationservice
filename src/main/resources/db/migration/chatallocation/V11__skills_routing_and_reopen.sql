-- Skill routing (spec FR-1 filter 7, FR-7), routing exclusions (FR-1 filter 6), queue order by waiting time (Q-queue
-- order LONGEST_WAITING) and sticky re-entry of reopened conversations (FR-11, Q3).

-- Stand-ins for a future skills module, like the other chat_* tables.
CREATE TABLE chat_skill (
    id        BIGINT GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
    tenant_id BIGINT       NOT NULL REFERENCES chat_tenant (id),
    name      VARCHAR(100) NOT NULL,
    UNIQUE (tenant_id, id),
    UNIQUE (tenant_id, name)
);

-- An agent's proficiency (1 to 10) in a skill; SKILL_BASED ranks by the sum over the skills a conversation needs.
CREATE TABLE chat_agent_skill (
    tenant_id BIGINT   NOT NULL,
    agent_id  BIGINT   NOT NULL,
    skill_id  BIGINT   NOT NULL,
    level     SMALLINT NOT NULL DEFAULT 1 CHECK (level BETWEEN 1 AND 10),
    PRIMARY KEY (tenant_id, agent_id, skill_id),
    FOREIGN KEY (tenant_id, agent_id) REFERENCES chat_agent (tenant_id, id),
    FOREIGN KEY (tenant_id, skill_id) REFERENCES chat_skill (tenant_id, id)
);
CREATE INDEX idx_agent_skill_skill ON chat_agent_skill (tenant_id, skill_id);

-- The skills a conversation needs (set by the conversation module or a routing rule).
CREATE TABLE chat_conversation_skill (
    tenant_id       BIGINT NOT NULL,
    conversation_id BIGINT NOT NULL,
    skill_id        BIGINT NOT NULL,
    PRIMARY KEY (tenant_id, conversation_id, skill_id),
    FOREIGN KEY (tenant_id, conversation_id) REFERENCES chat_conversation (tenant_id, id),
    FOREIGN KEY (tenant_id, skill_id) REFERENCES chat_skill (tenant_id, id)
);

-- Routing rule: this agent never receives conversations of this inbox (for example a trainee, or a conflict of interest).
CREATE TABLE allocation_routing_exclusion (
    tenant_id BIGINT      NOT NULL,
    inbox_id  BIGINT      NOT NULL,
    agent_id  BIGINT      NOT NULL,
    reason    VARCHAR(100),
    PRIMARY KEY (tenant_id, inbox_id, agent_id),
    FOREIGN KEY (tenant_id, inbox_id) REFERENCES chat_inbox (tenant_id, id),
    FOREIGN KEY (tenant_id, agent_id) REFERENCES chat_agent (tenant_id, id)
);

-- When the customer last wrote; the queue can order by it (allocation.queue.order=LONGEST_WAITING).
ALTER TABLE chat_conversation ADD COLUMN last_customer_message_at TIMESTAMPTZ;

-- A reopened conversation is served by its previous agent until preferred_until, then by anyone (Q3: head of queue).
ALTER TABLE allocation_queue
    ADD COLUMN preferred_agent_id BIGINT,
    ADD COLUMN preferred_until    TIMESTAMPTZ,
    ADD FOREIGN KEY (tenant_id, preferred_agent_id) REFERENCES chat_agent (tenant_id, id);
