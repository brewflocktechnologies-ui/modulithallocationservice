package com.javatechie.modulithallocationservice.chatallocation.persistence;

import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;

import java.util.List;
import java.util.Optional;

/** INV-9 support: find counters that disagree with ACTIVE rows, then fix them under the row lock. */
@Repository
public class ReconciliationRepository {

    public record AgentKey(long tenantId, long agentId) {
    }

    public record Correction(AgentKey key, int counterWas, int activeRows) {
    }

    private final JdbcClient jdbc;

    public ReconciliationRepository(JdbcClient jdbc) {
        this.jdbc = jdbc;
    }

    /**
     * Cheap unlocked scan. It can be momentarily wrong while a transaction is in flight, so every
     * hit is re-checked under a row lock before anything is changed.
     */
    public List<AgentKey> findSuspects() {
        return jdbc.sql("""
                        SELECT s.tenant_id, s.agent_id
                          FROM allocation_agent_state s
                          LEFT JOIN (SELECT tenant_id, agent_id, count(*) AS n
                                       FROM allocation_assignment WHERE status = 'ACTIVE'
                                      GROUP BY tenant_id, agent_id) a
                            ON a.tenant_id = s.tenant_id AND a.agent_id = s.agent_id
                         WHERE s.active_chat_count <> COALESCE(a.n, 0)
                        """)
                .query((rs, n) -> new AgentKey(rs.getLong("tenant_id"), rs.getLong("agent_id")))
                .list();
    }

    private record Counts(int counter, int active) {
    }

    /**
     * Locks the counter row (so no allocation can interleave), recounts ACTIVE rows and corrects the
     * counter if they differ. Empty means there was no drift after all.
     */
    public Optional<Correction> correctUnderLock(AgentKey key) {
        return jdbc.sql("""
                        SELECT s.active_chat_count AS counter,
                               (SELECT count(*) FROM allocation_assignment a
                                 WHERE a.tenant_id = s.tenant_id AND a.agent_id = s.agent_id
                                   AND a.status = 'ACTIVE') AS active
                          FROM allocation_agent_state s
                         WHERE s.tenant_id = :tenantId AND s.agent_id = :agentId
                           FOR UPDATE OF s
                        """)
                .param("tenantId", key.tenantId())
                .param("agentId", key.agentId())
                .query((rs, n) -> new Counts(rs.getInt("counter"), rs.getInt("active")))
                .optional()
                .filter(counts -> counts.counter() != counts.active())
                .map(counts -> {
                    jdbc.sql("UPDATE allocation_agent_state SET active_chat_count = :active, version = version + 1 "
                                    + "WHERE tenant_id = :tenantId AND agent_id = :agentId")
                            .param("active", counts.active())
                            .param("tenantId", key.tenantId())
                            .param("agentId", key.agentId())
                            .update();
                    return new Correction(key, counts.counter(), counts.active());
                });
    }
}
