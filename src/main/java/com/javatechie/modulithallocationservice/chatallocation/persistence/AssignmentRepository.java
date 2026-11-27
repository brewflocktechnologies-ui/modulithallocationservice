package com.javatechie.modulithallocationservice.chatallocation.persistence;

import com.javatechie.modulithallocationservice.chatallocation.AssignmentView;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;

import java.sql.Timestamp;
import java.util.List;
import java.util.Optional;

@Repository
public class AssignmentRepository {

    private static final String COLUMNS =
            "id, tenant_id, inbox_id, conversation_id, agent_id, status, assigned_at, released_at, "
                    + "release_reason, strategy";

    private static final RowMapper<AssignmentView> MAPPER = (rs, n) -> {
        Timestamp released = rs.getTimestamp("released_at");
        return new AssignmentView(
                rs.getLong("id"),
                rs.getLong("tenant_id"),
                rs.getLong("inbox_id"),
                rs.getLong("conversation_id"),
                rs.getLong("agent_id"),
                rs.getString("status"),
                rs.getTimestamp("assigned_at").toInstant(),
                released == null ? null : released.toInstant(),
                rs.getString("release_reason"),
                rs.getString("strategy"));
    };

    private final JdbcClient jdbc;

    public AssignmentRepository(JdbcClient jdbc) {
        this.jdbc = jdbc;
    }

    public Optional<AssignmentView> findActive(long tenantId, long conversationId) {
        return jdbc.sql("SELECT " + COLUMNS + " FROM allocation_assignment "
                        + "WHERE tenant_id = :tenantId AND conversation_id = :conversationId AND status = 'ACTIVE'")
                .param("tenantId", tenantId)
                .param("conversationId", conversationId)
                .query(MAPPER)
                .optional();
    }

    public Optional<AssignmentView> findLatest(long tenantId, long conversationId) {
        return jdbc.sql("SELECT " + COLUMNS + " FROM allocation_assignment "
                        + "WHERE tenant_id = :tenantId AND conversation_id = :conversationId "
                        + "ORDER BY assigned_at DESC, id DESC LIMIT 1")
                .param("tenantId", tenantId)
                .param("conversationId", conversationId)
                .query(MAPPER)
                .optional();
    }

    /** Latest episodes first. */
    public List<AssignmentView> history(long tenantId, long conversationId, int limit) {
        return jdbc.sql("SELECT " + COLUMNS + " FROM allocation_assignment "
                        + "WHERE tenant_id = :tenantId AND conversation_id = :conversationId "
                        + "ORDER BY assigned_at DESC, id DESC LIMIT :limit")
                .param("tenantId", tenantId)
                .param("conversationId", conversationId)
                .param("limit", limit)
                .query(MAPPER)
                .list();
    }

    /** Inserts the ACTIVE row; the partial unique index (INV-2) rejects a second one. */
    public AssignmentView insertActive(long tenantId, long inboxId, long conversationId, long agentId,
                                       String strategy, Long decisionId) {
        return jdbc.sql("INSERT INTO allocation_assignment "
                        + "(tenant_id, inbox_id, conversation_id, agent_id, status, strategy, decision_id) "
                        + "VALUES (:tenantId, :inboxId, :conversationId, :agentId, 'ACTIVE', :strategy, :decisionId) "
                        + "RETURNING " + COLUMNS)
                .param("tenantId", tenantId)
                .param("inboxId", inboxId)
                .param("conversationId", conversationId)
                .param("agentId", agentId)
                .param("strategy", strategy)
                .param("decisionId", decisionId)
                .query(MAPPER)
                .single();
    }

    /**
     * INV-5: the only way capacity is returned. Empty means there was nothing ACTIVE to release, so
     * the caller must not touch any counter.
     */
    public Optional<AssignmentView> releaseActive(long tenantId, long conversationId, String reason) {
        return jdbc.sql("UPDATE allocation_assignment SET status = 'RELEASED', released_at = now(), "
                        + "release_reason = :reason "
                        + "WHERE tenant_id = :tenantId AND conversation_id = :conversationId AND status = 'ACTIVE' "
                        + "RETURNING " + COLUMNS)
                .param("reason", reason)
                .param("tenantId", tenantId)
                .param("conversationId", conversationId)
                .query(MAPPER)
                .optional();
    }
}
