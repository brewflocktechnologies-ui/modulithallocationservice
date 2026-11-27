package com.javatechie.modulithallocationservice.chatallocation.persistence;

import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;

import java.util.Optional;

/** Access to the conversation row the engine consumes by reference. */
@Repository
public class ConversationRepository {

    public record ConversationRow(long tenantId, long id, long inboxId, String status, java.time.Instant createdAt,
                                  Long assigneeAgentId, java.time.Instant lastCustomerMessageAt) {
    }

    private final JdbcClient jdbc;

    public ConversationRepository(JdbcClient jdbc) {
        this.jdbc = jdbc;
    }

    /** First lock in the global order (INV-7); serialises every operation on one conversation. */
    public Optional<ConversationRow> lockForUpdate(long tenantId, long conversationId) {
        return jdbc.sql("""
                        SELECT tenant_id, id, inbox_id, status, created_at, assignee_agent_id, last_customer_message_at
                          FROM chat_conversation
                         WHERE tenant_id = :tenantId AND id = :conversationId
                           FOR UPDATE
                        """)
                .param("tenantId", tenantId)
                .param("conversationId", conversationId)
                .query(this::map)
                .optional();
    }

    /** Plain read for the side-effect-free endpoints (status, preview). */
    public Optional<ConversationRow> find(long tenantId, long conversationId) {
        return jdbc.sql("""
                        SELECT tenant_id, id, inbox_id, status, created_at, assignee_agent_id, last_customer_message_at
                          FROM chat_conversation
                         WHERE tenant_id = :tenantId AND id = :conversationId
                        """)
                .param("tenantId", tenantId)
                .param("conversationId", conversationId)
                .query(this::map)
                .optional();
    }

    private ConversationRow map(java.sql.ResultSet rs, int rowNum) throws java.sql.SQLException {
        return new ConversationRow(rs.getLong("tenant_id"), rs.getLong("id"), rs.getLong("inbox_id"),
                rs.getString("status"), rs.getTimestamp("created_at").toInstant(),
                (Long) rs.getObject("assignee_agent_id"),
                rs.getTimestamp("last_customer_message_at") == null ? null
                        : rs.getTimestamp("last_customer_message_at").toInstant());
    }

    /** Snooze and reopen change the status in the same transaction as the assignment (stand-in for the conversation module). */
    public void setStatus(long tenantId, long conversationId, String status) {
        jdbc.sql("UPDATE chat_conversation SET status = :status WHERE tenant_id = :tenantId AND id = :conversationId")
                .param("status", status)
                .param("tenantId", tenantId)
                .param("conversationId", conversationId)
                .update();
    }

    /** Written in the allocation transaction so assignee and ACTIVE row can never disagree (Q2). */
    public void setAssignee(long tenantId, long conversationId, Long agentId) {
        jdbc.sql("""
                        UPDATE chat_conversation SET assignee_agent_id = :agentId
                         WHERE tenant_id = :tenantId AND id = :conversationId
                        """)
                .param("agentId", agentId)
                .param("tenantId", tenantId)
                .param("conversationId", conversationId)
                .update();
    }
}
