-- CAP-2: the single definition of capacity precedence, first non-null wins:
--   agent+inbox override, agent global override, inbox policy, team policy, tenant policy.
-- NULL means "nothing configured": the caller falls back to the system default
-- (allocation.default.max-active-chats), which lives in application config, not in the database.
CREATE VIEW allocation_configured_capacity AS
SELECT m.tenant_id,
       m.agent_id,
       m.inbox_id,
       COALESCE(
         (SELECT c.max_active_chats FROM allocation_agent_capacity c
           WHERE c.tenant_id = m.tenant_id AND c.agent_id = m.agent_id AND c.inbox_id = m.inbox_id),
         (SELECT c.max_active_chats FROM allocation_agent_capacity c
           WHERE c.tenant_id = m.tenant_id AND c.agent_id = m.agent_id AND c.inbox_id IS NULL),
         (SELECT p.max_active_chats FROM allocation_policy p
           WHERE p.tenant_id = m.tenant_id AND p.scope_type = 'INBOX' AND p.scope_id = m.inbox_id),
         (SELECT p.max_active_chats FROM allocation_policy p
             JOIN chat_inbox i ON i.tenant_id = p.tenant_id AND i.team_id = p.scope_id
           WHERE p.tenant_id = m.tenant_id AND p.scope_type = 'TEAM' AND i.id = m.inbox_id),
         (SELECT p.max_active_chats FROM allocation_policy p
           WHERE p.tenant_id = m.tenant_id AND p.scope_type = 'TENANT' AND p.scope_id = m.tenant_id)
       ) AS configured_capacity
  FROM chat_agent_inbox m;
