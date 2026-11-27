-- Found by the query-plan evidence (INV-11): the "is this conversation already assigned?" lookup, run on every allocation,
-- was planned on idx_assignment_agent_active (tenant_id, agent_id) with a filter on conversation_id, i.e. a walk over every
-- ACTIVE assignment of the tenant, instead of the unique index uq_assignment_one_active (tenant_id, conversation_id).
-- With few ACTIVE rows the planner sees a tie and may pick either. With agent_id first this index can no longer serve a
-- conversation lookup, so the unique index is the only candidate. Lookups by agent (both columns) are unaffected.
DROP INDEX idx_assignment_agent_active;
CREATE INDEX idx_assignment_agent_active ON allocation_assignment (agent_id, tenant_id) WHERE status = 'ACTIVE';
