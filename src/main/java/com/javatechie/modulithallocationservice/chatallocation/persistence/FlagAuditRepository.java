package com.javatechie.modulithallocationservice.chatallocation.persistence;

import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;

/** Append-only history of who changed which flag (spec entity FlagAuditEvent, SEC-5). */
@Repository
public class FlagAuditRepository {

    private final JdbcClient jdbc;

    public FlagAuditRepository(JdbcClient jdbc) {
        this.jdbc = jdbc;
    }

    public void record(long tenantId, String flagKey, String scopeType, long scopeId, String oldValue,
                       String newValue, String actorId) {
        jdbc.sql("""
                        INSERT INTO allocation_flag_audit
                            (tenant_id, flag_key, scope_type, scope_id, old_value, new_value, actor_id)
                        VALUES (:tenantId, :flagKey, :scopeType, :scopeId, :oldValue, :newValue, :actorId)
                        """)
                .param("tenantId", tenantId)
                .param("flagKey", flagKey)
                .param("scopeType", scopeType)
                .param("scopeId", scopeId)
                .param("oldValue", oldValue)
                .param("newValue", newValue)
                .param("actorId", actorId)
                .update();
    }
}
