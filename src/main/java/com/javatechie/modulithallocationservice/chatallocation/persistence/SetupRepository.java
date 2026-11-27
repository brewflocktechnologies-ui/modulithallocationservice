package com.javatechie.modulithallocationservice.chatallocation.persistence;

import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;

import java.sql.Timestamp;
import java.time.Instant;
import java.util.Collection;
import java.util.HashSet;
import java.util.List;
import java.util.Objects;
import java.util.Set;

/**
 * Writes and reads the stand-in reference tables (tenant, inbox, agent, membership, presence, skill, conversation) that a
 * future agent and conversation module will own. Only the development setup API uses it; the allocation engine itself
 * only reads these tables.
 */
@Repository
public class SetupRepository {

    public record Named(long id, String name) {
    }

    public record AgentRow(long id, String name, String presence, Instant lastSeenAt) {
    }

    public record Membership(long agentId, long inboxId) {
    }

    public record AgentSkill(long agentId, long skillId, int level) {
    }

    public record ConversationRow(long id, long inboxId, String status, Long assigneeAgentId, Instant createdAt) {
    }

    private final JdbcClient jdbc;

    public SetupRepository(JdbcClient jdbc) {
        this.jdbc = jdbc;
    }

    // ------------------------------------------------------------------ tenant, inbox, skill

    /** The alias names the column tenant_id on purpose: the row is addressed by the caller's own tenant. */
    public boolean tenantExists(long tenantId) {
        return jdbc.sql("SELECT id AS tenant_id FROM chat_tenant WHERE id = :tenantId")
                .param("tenantId", tenantId)
                .query(Long.class).optional().isPresent();
    }

    public long createTenant(String name) {
        return id(jdbc.sql("INSERT INTO chat_tenant(name) VALUES (:name) RETURNING id")
                .param("name", name)
                .query(Long.class).single());
    }

    public long createInbox(long tenantId, String name) {
        return id(jdbc.sql("INSERT INTO chat_inbox(tenant_id, name) VALUES (:tenantId, :name) RETURNING id")
                .param("tenantId", tenantId).param("name", name)
                .query(Long.class).single());
    }

    public List<Named> inboxes(long tenantId) {
        return jdbc.sql("SELECT id, name FROM chat_inbox WHERE tenant_id = :tenantId ORDER BY id LIMIT 500")
                .param("tenantId", tenantId)
                .query((rs, n) -> new Named(rs.getLong("id"), rs.getString("name"))).list();
    }

    public long createSkill(long tenantId, String name) {
        return id(jdbc.sql("INSERT INTO chat_skill(tenant_id, name) VALUES (:tenantId, :name) RETURNING id")
                .param("tenantId", tenantId).param("name", name)
                .query(Long.class).single());
    }

    public List<Named> skills(long tenantId) {
        return jdbc.sql("SELECT id, name FROM chat_skill WHERE tenant_id = :tenantId ORDER BY id LIMIT 500")
                .param("tenantId", tenantId)
                .query((rs, n) -> new Named(rs.getLong("id"), rs.getString("name"))).list();
    }

    /** Which of the given inbox ids exist in the tenant. */
    public Set<Long> existingInboxes(long tenantId, Collection<Long> ids) {
        return ids.isEmpty() ? Set.of() : new HashSet<>(jdbc.sql(
                        "SELECT id FROM chat_inbox WHERE tenant_id = :tenantId AND id IN (:ids)")
                .param("tenantId", tenantId).param("ids", ids)
                .query(Long.class).list());
    }

    /** Which of the given skill ids exist in the tenant. */
    public Set<Long> existingSkills(long tenantId, Collection<Long> ids) {
        return ids.isEmpty() ? Set.of() : new HashSet<>(jdbc.sql(
                        "SELECT id FROM chat_skill WHERE tenant_id = :tenantId AND id IN (:ids)")
                .param("tenantId", tenantId).param("ids", ids)
                .query(Long.class).list());
    }

    // ------------------------------------------------------------------ agents

    public long createAgent(long tenantId, String name) {
        return id(jdbc.sql("INSERT INTO chat_agent(tenant_id, name) VALUES (:tenantId, :name) RETURNING id")
                .param("tenantId", tenantId).param("name", name)
                .query(Long.class).single());
    }

    public boolean agentExists(long tenantId, long agentId) {
        return jdbc.sql("SELECT id FROM chat_agent WHERE tenant_id = :tenantId AND id = :agentId")
                .param("tenantId", tenantId).param("agentId", agentId)
                .query(Long.class).optional().isPresent();
    }

    public boolean inboxExists(long tenantId, long inboxId) {
        return jdbc.sql("SELECT id FROM chat_inbox WHERE tenant_id = :tenantId AND id = :inboxId")
                .param("tenantId", tenantId).param("inboxId", inboxId)
                .query(Long.class).optional().isPresent();
    }

    public List<AgentRow> agents(long tenantId) {
        return jdbc.sql("""
                        SELECT a.id, a.name, p.status, p.last_seen_at
                          FROM chat_agent a
                          LEFT JOIN chat_agent_presence p ON p.tenant_id = a.tenant_id AND p.agent_id = a.id
                         WHERE a.tenant_id = :tenantId
                         ORDER BY a.id
                         LIMIT 500
                        """)
                .param("tenantId", tenantId)
                .query((rs, n) -> new AgentRow(rs.getLong("id"), rs.getString("name"), rs.getString("status"),
                        rs.getTimestamp("last_seen_at") == null ? null : rs.getTimestamp("last_seen_at").toInstant()))
                .list();
    }

    public List<Membership> memberships(long tenantId) {
        return jdbc.sql("SELECT agent_id, inbox_id FROM chat_agent_inbox WHERE tenant_id = :tenantId ORDER BY agent_id, inbox_id")
                .param("tenantId", tenantId)
                .query((rs, n) -> new Membership(rs.getLong("agent_id"), rs.getLong("inbox_id"))).list();
    }

    public List<AgentSkill> agentSkills(long tenantId) {
        return jdbc.sql("SELECT agent_id, skill_id, level FROM chat_agent_skill WHERE tenant_id = :tenantId ORDER BY agent_id, skill_id")
                .param("tenantId", tenantId)
                .query((rs, n) -> new AgentSkill(rs.getLong("agent_id"), rs.getLong("skill_id"), rs.getInt("level"))).list();
    }

    /** Replaces the inboxes an agent belongs to. Counters and assignments are not touched (spec section 9). */
    public void replaceMemberships(long tenantId, long agentId, Collection<Long> inboxIds) {
        jdbc.sql("DELETE FROM chat_agent_inbox WHERE tenant_id = :tenantId AND agent_id = :agentId")
                .param("tenantId", tenantId).param("agentId", agentId).update();
        for (Long inboxId : inboxIds) {
            jdbc.sql("INSERT INTO chat_agent_inbox(tenant_id, agent_id, inbox_id) VALUES (:tenantId, :agentId, :inboxId)")
                    .param("tenantId", tenantId).param("agentId", agentId).param("inboxId", inboxId).update();
        }
    }

    /**
     * Sets the presence and stamps the heartbeat with the database clock, dated {@code aheadSeconds} into the future so
     * that a hand-driven test session is not read as stale (0 for an ordinary heartbeat). Returns the stored heartbeat.
     */
    public Instant upsertPresence(long tenantId, long agentId, String status, int aheadSeconds) {
        return jdbc.sql("""
                        INSERT INTO chat_agent_presence(tenant_id, agent_id, status, last_seen_at)
                        VALUES (:tenantId, :agentId, :status, now() + make_interval(secs => :ahead))
                        ON CONFLICT (tenant_id, agent_id)
                        DO UPDATE SET status = EXCLUDED.status, last_seen_at = EXCLUDED.last_seen_at
                        RETURNING last_seen_at
                        """)
                .param("tenantId", tenantId).param("agentId", agentId).param("status", status)
                .param("ahead", aheadSeconds)
                .query((rs, n) -> rs.getTimestamp("last_seen_at").toInstant()).single();
    }

    /** Replaces the skills of an agent. */
    public void replaceAgentSkills(long tenantId, long agentId, List<AgentSkill> skills) {
        jdbc.sql("DELETE FROM chat_agent_skill WHERE tenant_id = :tenantId AND agent_id = :agentId")
                .param("tenantId", tenantId).param("agentId", agentId).update();
        for (AgentSkill skill : skills) {
            jdbc.sql("INSERT INTO chat_agent_skill(tenant_id, agent_id, skill_id, level) VALUES (:tenantId, :agentId, :skillId, :level)")
                    .param("tenantId", tenantId).param("agentId", agentId)
                    .param("skillId", skill.skillId()).param("level", skill.level()).update();
        }
    }

    public void addExclusion(long tenantId, long inboxId, long agentId, String reason) {
        jdbc.sql("""
                        INSERT INTO allocation_routing_exclusion(tenant_id, inbox_id, agent_id, reason)
                        VALUES (:tenantId, :inboxId, :agentId, :reason)
                        ON CONFLICT (tenant_id, inbox_id, agent_id) DO UPDATE SET reason = EXCLUDED.reason
                        """)
                .param("tenantId", tenantId).param("inboxId", inboxId).param("agentId", agentId).param("reason", reason)
                .update();
    }

    /** @return how many exclusions were removed (0 or 1) */
    public int removeExclusion(long tenantId, long inboxId, long agentId) {
        return jdbc.sql("""
                        DELETE FROM allocation_routing_exclusion
                         WHERE tenant_id = :tenantId AND inbox_id = :inboxId AND agent_id = :agentId
                        """)
                .param("tenantId", tenantId).param("inboxId", inboxId).param("agentId", agentId).update();
    }

    // ------------------------------------------------------------------ conversations

    public long createConversation(long tenantId, long inboxId, Instant lastCustomerMessageAt) {
        return id(jdbc.sql("""
                        INSERT INTO chat_conversation(tenant_id, inbox_id, status, last_customer_message_at)
                        VALUES (:tenantId, :inboxId, 'OPEN', :lastMessage)
                        RETURNING id
                        """)
                .param("tenantId", tenantId).param("inboxId", inboxId)
                .param("lastMessage", lastCustomerMessageAt == null ? null : Timestamp.from(lastCustomerMessageAt))
                .query(Long.class).single());
    }

    public void addConversationSkills(long tenantId, long conversationId, Collection<Long> skillIds) {
        for (Long skillId : skillIds) {
            jdbc.sql("INSERT INTO chat_conversation_skill(tenant_id, conversation_id, skill_id) VALUES (:tenantId, :conversationId, :skillId)")
                    .param("tenantId", tenantId).param("conversationId", conversationId).param("skillId", skillId).update();
        }
    }

    public List<ConversationRow> conversations(long tenantId, Long inboxId, String status, int limit) {
        return jdbc.sql("""
                        SELECT id, inbox_id, status, assignee_agent_id, created_at
                          FROM chat_conversation
                         WHERE tenant_id = :tenantId
                           AND (CAST(:inboxId AS BIGINT) IS NULL OR inbox_id = CAST(:inboxId AS BIGINT))
                           AND (CAST(:status AS VARCHAR) IS NULL OR status = CAST(:status AS VARCHAR))
                         ORDER BY id DESC
                         LIMIT :limit
                        """)
                .param("tenantId", tenantId).param("inboxId", inboxId).param("status", status).param("limit", limit)
                .query((rs, n) -> new ConversationRow(rs.getLong("id"), rs.getLong("inbox_id"), rs.getString("status"),
                        (Long) rs.getObject("assignee_agent_id"), rs.getTimestamp("created_at").toInstant()))
                .list();
    }

    /** The id an INSERT ... RETURNING id gave back; a missing one is a failure, not a null to unbox. */
    private static long id(Long returned) {
        return Objects.requireNonNull(returned, "INSERT ... RETURNING id returned no row");
    }
}
