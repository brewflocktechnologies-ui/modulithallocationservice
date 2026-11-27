package com.javatechie.modulithallocationservice.chatallocation.persistence;

import org.springframework.jdbc.core.RowMapper;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;

import java.util.List;
import java.util.Optional;

/** allocation_policy rows (strategy, capacity, queue and rollout flags) and per-agent capacity overrides. */
@Repository
public class PolicyRepository {

    /** Every field except the scope is null when "not set at this level". */
    public record PolicyRow(String scopeType, long scopeId, String strategy, Integer maxActiveChats,
                            Boolean queueEnabled, Boolean skillRoutingEnabled, String engineMode,
                            Integer rolloutPercent, Boolean rolloutAllowlisted, long version) {
    }

    private static final String COLUMNS = "scope_type, scope_id, strategy, max_active_chats, queue_enabled, "
            + "skill_routing_enabled, engine_mode, rollout_percent, rollout_allowlisted, version";

    private static final RowMapper<PolicyRow> MAPPER = (rs, n) -> new PolicyRow(
            rs.getString("scope_type"),
            rs.getLong("scope_id"),
            rs.getString("strategy"),
            (Integer) rs.getObject("max_active_chats"),
            (Boolean) rs.getObject("queue_enabled"),
            (Boolean) rs.getObject("skill_routing_enabled"),
            rs.getString("engine_mode"),
            (Integer) rs.getObject("rollout_percent"),
            (Boolean) rs.getObject("rollout_allowlisted"),
            rs.getLong("version"));

    private final JdbcClient jdbc;

    public PolicyRepository(JdbcClient jdbc) {
        this.jdbc = jdbc;
    }

    public Optional<PolicyRow> find(long tenantId, String scopeType, long scopeId) {
        return jdbc.sql("SELECT " + COLUMNS + " FROM allocation_policy WHERE tenant_id = :tenantId "
                        + "AND scope_type = :scopeType AND scope_id = :scopeId")
                .param("tenantId", tenantId)
                .param("scopeType", scopeType)
                .param("scopeId", scopeId)
                .query(MAPPER)
                .optional();
    }

    /** Replaces the whole policy at that scope; fields left null are cleared. The version counts the changes. */
    public PolicyRow upsert(long tenantId, PolicyRow p) {
        return jdbc.sql("""
                        INSERT INTO allocation_policy
                            (tenant_id, scope_type, scope_id, strategy, max_active_chats, queue_enabled,
                             skill_routing_enabled, engine_mode, rollout_percent, rollout_allowlisted)
                        VALUES (:tenantId, :scopeType, :scopeId, :strategy, :max, :queue, :skills, :mode,
                                :percent, :allowlisted)
                        ON CONFLICT (tenant_id, scope_type, scope_id) DO UPDATE
                           SET strategy = EXCLUDED.strategy, max_active_chats = EXCLUDED.max_active_chats,
                               queue_enabled = EXCLUDED.queue_enabled,
                               skill_routing_enabled = EXCLUDED.skill_routing_enabled,
                               engine_mode = EXCLUDED.engine_mode, rollout_percent = EXCLUDED.rollout_percent,
                               rollout_allowlisted = EXCLUDED.rollout_allowlisted,
                               version = allocation_policy.version + 1
                        RETURNING scope_type, scope_id, strategy, max_active_chats, queue_enabled,
                                  skill_routing_enabled, engine_mode, rollout_percent, rollout_allowlisted, version
                        """)
                .param("tenantId", tenantId)
                .param("scopeType", p.scopeType())
                .param("scopeId", p.scopeId())
                .param("strategy", p.strategy())
                .param("max", p.maxActiveChats())
                .param("queue", p.queueEnabled())
                .param("skills", p.skillRoutingEnabled())
                .param("mode", p.engineMode())
                .param("percent", p.rolloutPercent())
                .param("allowlisted", p.rolloutAllowlisted())
                .query(MAPPER)
                .list()
                .get(0);
    }

    // ------------------------------------------------------------------ scope existence (INV-3)

    public boolean inboxExists(long tenantId, long inboxId) {
        return !jdbc.sql("SELECT id FROM chat_inbox WHERE tenant_id = :tenantId AND id = :inboxId")
                .param("tenantId", tenantId)
                .param("inboxId", inboxId)
                .query(Long.class)
                .list()
                .isEmpty();
    }

    /** Teams have no table of their own; a team exists for a tenant when one of its inboxes belongs to it. */
    public boolean teamExists(long tenantId, long teamId) {
        return !jdbc.sql("SELECT id FROM chat_inbox WHERE tenant_id = :tenantId AND team_id = :teamId LIMIT 1")
                .param("tenantId", tenantId)
                .param("teamId", teamId)
                .query(Long.class)
                .list()
                .isEmpty();
    }

    // ------------------------------------------------------------------ per-agent capacity overrides (API-9)

    public Optional<Integer> findOverride(long tenantId, long agentId, Long inboxId) {
        return jdbc.sql("""
                        SELECT max_active_chats FROM allocation_agent_capacity
                         WHERE tenant_id = :tenantId AND agent_id = :agentId
                           AND inbox_id IS NOT DISTINCT FROM CAST(:inboxId AS BIGINT)
                        """)
                .param("tenantId", tenantId)
                .param("agentId", agentId)
                .param("inboxId", inboxId)
                .query(Integer.class)
                .optional();
    }

    public void upsertOverride(long tenantId, long agentId, Long inboxId, int maxActiveChats) {
        if (inboxId == null) {
            jdbc.sql("""
                            INSERT INTO allocation_agent_capacity (tenant_id, agent_id, max_active_chats)
                            VALUES (:tenantId, :agentId, :max)
                            ON CONFLICT (tenant_id, agent_id) WHERE inbox_id IS NULL
                            DO UPDATE SET max_active_chats = EXCLUDED.max_active_chats
                            """)
                    .param("tenantId", tenantId)
                    .param("agentId", agentId)
                    .param("max", maxActiveChats)
                    .update();
        } else {
            jdbc.sql("""
                            INSERT INTO allocation_agent_capacity (tenant_id, agent_id, inbox_id, max_active_chats)
                            VALUES (:tenantId, :agentId, :inboxId, :max)
                            ON CONFLICT (tenant_id, agent_id, inbox_id) WHERE inbox_id IS NOT NULL
                            DO UPDATE SET max_active_chats = EXCLUDED.max_active_chats
                            """)
                    .param("tenantId", tenantId)
                    .param("agentId", agentId)
                    .param("inboxId", inboxId)
                    .param("max", maxActiveChats)
                    .update();
        }
    }

    public boolean deleteOverride(long tenantId, long agentId, Long inboxId) {
        return jdbc.sql("""
                        DELETE FROM allocation_agent_capacity
                         WHERE tenant_id = :tenantId AND agent_id = :agentId
                           AND inbox_id IS NOT DISTINCT FROM CAST(:inboxId AS BIGINT)
                        """)
                .param("tenantId", tenantId)
                .param("agentId", agentId)
                .param("inboxId", inboxId)
                .update() > 0;
    }

    /** Policy rows of a tenant in a stable order; used by tests and by operators reading the configuration. */
    public List<PolicyRow> all(long tenantId) {
        return jdbc.sql("SELECT " + COLUMNS + " FROM allocation_policy WHERE tenant_id = :tenantId "
                        + "ORDER BY scope_type, scope_id")
                .param("tenantId", tenantId)
                .query(MAPPER)
                .list();
    }
}
