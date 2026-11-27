package com.javatechie.modulithallocationservice.chatallocation.persistence;

import org.slf4j.MDC;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;
import tools.jackson.databind.json.JsonMapper;

import java.util.Map;

/**
 * Append-only history of every allocation state change (FR-11, FR-12). Written in the same transaction as the change,
 * so it can never describe something that was rolled back. States are ids and reason codes only (SEC-3).
 */
@Repository
public class AuditRepository {

    public static final String API = "API";
    public static final String QUEUE = "QUEUE";

    private final JdbcClient jdbc;
    private final JsonMapper json;

    public AuditRepository(JdbcClient jdbc, JsonMapper json) {
        this.jdbc = jdbc;
        this.json = json;
    }

    /**
     * @param eventType ASSIGNED, QUEUED, RELEASED, REASSIGNED, QUEUE_CANCELLED, QUEUE_FAILED or QUEUE_RETRIED
     * @param actorType API or QUEUE
     * @param before    state before the change, or null when there was none
     */
    public void record(long tenantId, long conversationId, String eventType, String actorType,
                       Map<String, Object> before, Map<String, Object> after) {
        jdbc.sql("""
                        INSERT INTO allocation_audit
                            (tenant_id, conversation_id, event_type, actor_type, state_before, state_after, correlation_id, actor_id)
                        VALUES (:tenantId, :conversationId, :eventType, :actorType,
                                CAST(:before AS jsonb), CAST(:after AS jsonb), :correlationId, :actorId)
                        """)
                .param("tenantId", tenantId)
                .param("conversationId", conversationId)
                .param("eventType", eventType)
                .param("actorType", actorType)
                .param("before", before == null ? null : json.writeValueAsString(before))
                .param("after", after == null ? null : json.writeValueAsString(after))
                .param("correlationId", MDC.get("correlationId"))
                // SEC-5: the caller recorded by the API layer; the queue dispatcher runs outside a request, so it has none
                .param("actorId", MDC.get("actorId"))
                .update();
    }
}
