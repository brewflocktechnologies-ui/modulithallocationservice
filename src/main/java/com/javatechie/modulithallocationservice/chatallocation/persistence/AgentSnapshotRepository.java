package com.javatechie.modulithallocationservice.chatallocation.persistence;

import com.javatechie.modulithallocationservice.chatallocation.AgentCapacityView.InboxCapacity;
import com.javatechie.modulithallocationservice.chatallocation.domain.AgentSnapshot;
import com.javatechie.modulithallocationservice.chatallocation.domain.EffectivePolicy;
import com.javatechie.modulithallocationservice.chatallocation.domain.PresenceStatus;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;

import java.sql.Timestamp;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

/**
 * Decision-time reads (FR-2): membership, presence, counters and effective capacity in one statement.
 * The capacity precedence of CAP-2 lives in the {@code allocation_configured_capacity} view (agent override, then
 * policy). The system default, and the switch that turns agent overrides off, come from application configuration
 * and are applied here.
 */
@Repository
public class AgentSnapshotRepository {

    private static final String SNAPSHOT_SQL = """
            SELECT a.id AS agent_id, a.active, a.can_receive_chats,
                   p.status AS presence, p.last_seen_at,
                   COALESCE(s.active_chat_count, 0) AS active_chat_count,
                   s.last_assigned_at,
                   EXISTS (SELECT 1 FROM allocation_routing_exclusion x
                            WHERE x.tenant_id = m.tenant_id AND x.inbox_id = m.inbox_id AND x.agent_id = m.agent_id)
                     AS excluded,
                   COALESCE(CASE WHEN :agentOverrides THEN c.agent_override END, c.policy_capacity, :defaultCapacity)
                     AS effective_capacity
              FROM chat_agent_inbox m
              JOIN chat_agent a ON a.tenant_id = m.tenant_id AND a.id = m.agent_id
              JOIN allocation_configured_capacity c
                ON c.tenant_id = m.tenant_id AND c.agent_id = m.agent_id AND c.inbox_id = m.inbox_id
              LEFT JOIN chat_agent_presence p ON p.tenant_id = a.tenant_id AND p.agent_id = a.id
              LEFT JOIN allocation_agent_state s ON s.tenant_id = a.tenant_id AND s.agent_id = a.id
             WHERE m.tenant_id = :tenantId AND m.inbox_id = :inboxId
             ORDER BY a.id
            """;

    private static final String CAPACITY_BY_INBOX_SQL = """
            SELECT m.inbox_id, COALESCE(s.active_chat_count, 0) AS active_chat_count,
                   COALESCE(CASE WHEN :agentOverrides THEN c.agent_override END, c.policy_capacity, :defaultCapacity)
                     AS effective_capacity
              FROM chat_agent_inbox m
              JOIN allocation_configured_capacity c
                ON c.tenant_id = m.tenant_id AND c.agent_id = m.agent_id AND c.inbox_id = m.inbox_id
              LEFT JOIN allocation_agent_state s ON s.tenant_id = m.tenant_id AND s.agent_id = m.agent_id
             WHERE m.tenant_id = :tenantId AND m.agent_id = :agentId
             ORDER BY m.inbox_id
            """;

    private final JdbcClient jdbc;

    public AgentSnapshotRepository(JdbcClient jdbc) {
        this.jdbc = jdbc;
    }

    public List<AgentSnapshot> loadInboxMembers(long tenantId, long inboxId, int defaultCapacity,
                                                boolean agentOverrides) {
        return jdbc.sql(SNAPSHOT_SQL)
                .param("tenantId", tenantId)
                .param("inboxId", inboxId)
                .param("defaultCapacity", defaultCapacity)
                .param("agentOverrides", agentOverrides)
                .query((rs, n) -> {
                    String presence = rs.getString("presence");
                    Timestamp lastSeen = rs.getTimestamp("last_seen_at");
                    Timestamp lastAssigned = rs.getTimestamp("last_assigned_at");
                    return new AgentSnapshot(
                            rs.getLong("agent_id"),
                            rs.getBoolean("active"),
                            rs.getBoolean("can_receive_chats"),
                            presence == null ? null : PresenceStatus.valueOf(presence),
                            lastSeen == null ? null : lastSeen.toInstant(),
                            rs.getInt("active_chat_count"),
                            rs.getInt("effective_capacity"),
                            lastAssigned == null ? null : lastAssigned.toInstant(),
                            rs.getBoolean("excluded"),
                            Map.of());
                })
                .list();
    }

    /** API-6: the agent's limit and the shared counter, one row per inbox they belong to. */
    public List<InboxCapacity> capacityByInbox(long tenantId, long agentId, int defaultCapacity,
                                               boolean agentOverrides) {
        return jdbc.sql(CAPACITY_BY_INBOX_SQL)
                .param("tenantId", tenantId)
                .param("agentId", agentId)
                .param("defaultCapacity", defaultCapacity)
                .param("agentOverrides", agentOverrides)
                .query((rs, n) -> new InboxCapacity(rs.getLong("inbox_id"), rs.getInt("effective_capacity"),
                        rs.getInt("active_chat_count")))
                .list();
    }

    /**
     * The policy that applies to an inbox, one statement for everything the allocation path needs (FR-9): for each
     * setting the inbox policy wins over the tenant policy; a setting that is null at both levels means "use the system
     * default".
     */
    public EffectivePolicy findEffectivePolicy(long tenantId, long inboxId) {
        List<EffectivePolicy> rows = jdbc.sql("""
                        SELECT scope_type, strategy, queue_enabled, skill_routing_enabled FROM allocation_policy
                         WHERE tenant_id = :tenantId
                           AND ((scope_type = 'INBOX' AND scope_id = :inboxId)
                             OR (scope_type = 'TENANT' AND scope_id = :tenantId))
                         ORDER BY CASE scope_type WHEN 'INBOX' THEN 0 ELSE 1 END
                        """)
                .param("tenantId", tenantId)
                .param("inboxId", inboxId)
                .query((rs, n) -> new EffectivePolicy(rs.getString("strategy"),
                        (Boolean) rs.getObject("queue_enabled"), (Boolean) rs.getObject("skill_routing_enabled")))
                .list();
        EffectivePolicy merged = EffectivePolicy.NONE;
        for (int i = rows.size() - 1; i >= 0; i--) {   // tenant first, then the inbox on top of it
            merged = merged.overriddenBy(rows.get(i));
        }
        return merged;
    }

    /** The skills a conversation needs (filter 7); empty when it needs none. */
    public Set<Long> requiredSkills(long tenantId, long conversationId) {
        return Set.copyOf(jdbc.sql("SELECT skill_id FROM chat_conversation_skill "
                        + "WHERE tenant_id = :tenantId AND conversation_id = :conversationId")
                .param("tenantId", tenantId)
                .param("conversationId", conversationId)
                .query(Long.class)
                .list());
    }

    /** Skill proficiencies of the members of one inbox, by agent then skill. */
    public Map<Long, Map<Long, Integer>> memberSkills(long tenantId, long inboxId) {
        Map<Long, Map<Long, Integer>> byAgent = new HashMap<>();
        jdbc.sql("""
                        SELECT s.agent_id, s.skill_id, s.level FROM chat_agent_skill s
                          JOIN chat_agent_inbox m ON m.tenant_id = s.tenant_id AND m.agent_id = s.agent_id
                         WHERE m.tenant_id = :tenantId AND m.inbox_id = :inboxId
                        """)
                .param("tenantId", tenantId)
                .param("inboxId", inboxId)
                .query((rs, n) -> {
                    byAgent.computeIfAbsent(rs.getLong("agent_id"), k -> new HashMap<>())
                            .put(rs.getLong("skill_id"), rs.getInt("level"));
                    return 0;
                })
                .list();
        return byAgent;
    }

    /** SEC-2: an agent may act on conversations of the inboxes they belong to. */
    public boolean isMember(long tenantId, long agentId, long inboxId) {
        return jdbc.sql("SELECT count(*) FROM chat_agent_inbox "
                        + "WHERE tenant_id = :tenantId AND agent_id = :agentId AND inbox_id = :inboxId")
                .param("tenantId", tenantId)
                .param("agentId", agentId)
                .param("inboxId", inboxId)
                .query(Long.class)
                .list().stream().mapToLong(Long::longValue).sum() > 0;
    }

    /** INV-3: an agent id from another tenant simply does not exist for this caller. */
    public boolean agentExists(long tenantId, long agentId) {
        return jdbc.sql("SELECT count(*) FROM chat_agent WHERE tenant_id = :tenantId AND id = :agentId")
                .param("tenantId", tenantId)
                .param("agentId", agentId)
                .query(Long.class)
                .single() > 0;
    }
}
