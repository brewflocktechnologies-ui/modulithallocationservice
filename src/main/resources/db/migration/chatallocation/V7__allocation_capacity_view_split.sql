-- CAP-2, reshaped so the flag allocation.agent-capacity.enabled can switch agent overrides off (spec section 12).
-- The precedence is unchanged; the two agent override levels and the three policy levels are now reported
-- separately and the application combines them:
--   effective = (overrides enabled ? agent_override : none) ?? policy_capacity ?? system default
DROP VIEW allocation_configured_capacity;

CREATE VIEW allocation_configured_capacity AS
SELECT m.tenant_id,
       m.agent_id,
       m.inbox_id,
       COALESCE(
         (SELECT c.max_active_chats FROM allocation_agent_capacity c
           WHERE c.tenant_id = m.tenant_id AND c.agent_id = m.agent_id AND c.inbox_id = m.inbox_id),
         (SELECT c.max_active_chats FROM allocation_agent_capacity c
           WHERE c.tenant_id = m.tenant_id AND c.agent_id = m.agent_id AND c.inbox_id IS NULL)
       ) AS agent_override,
       COALESCE(
         (SELECT p.max_active_chats FROM allocation_policy p
           WHERE p.tenant_id = m.tenant_id AND p.scope_type = 'INBOX' AND p.scope_id = m.inbox_id),
         (SELECT p.max_active_chats FROM allocation_policy p
             JOIN chat_inbox i ON i.tenant_id = p.tenant_id AND i.team_id = p.scope_id
           WHERE p.tenant_id = m.tenant_id AND p.scope_type = 'TEAM' AND i.id = m.inbox_id),
         (SELECT p.max_active_chats FROM allocation_policy p
           WHERE p.tenant_id = m.tenant_id AND p.scope_type = 'TENANT' AND p.scope_id = m.tenant_id)
       ) AS policy_capacity
  FROM chat_agent_inbox m;
