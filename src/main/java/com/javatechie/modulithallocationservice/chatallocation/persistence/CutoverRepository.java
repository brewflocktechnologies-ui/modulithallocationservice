package com.javatechie.modulithallocationservice.chatallocation.persistence;

import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;

/**
 * FLAG-3: when a tenant moves to NEW, conversations already assigned by hand (legacy) become ACTIVE assignments
 * and the agents' counters are brought in line, so the first NEW request respects the capacity they already use.
 */
@Repository
public class CutoverRepository {

    private final JdbcClient jdbc;

    public CutoverRepository(JdbcClient jdbc) {
        this.jdbc = jdbc;
    }

    /**
     * FLAG-3 as one step for one tenant: takes a per-tenant lock so that two instances (or an API-8 call and a request)
     * never import at the same time, imports the conversations assigned by hand and aligns the agents' counters.
     * Safe to repeat: the second run finds nothing left to import.
     *
     * @return how many conversations were imported
     */
    public int seedTenant(long tenantId) {
        jdbc.sql("SELECT pg_advisory_xact_lock(hashtextextended('cutover:' || CAST(:tenantId AS text), 0)) AS tenant_id")
                .param("tenantId", tenantId)
                .query().singleRow();
        int imported = importLegacyAssignments(tenantId);
        alignCounters(tenantId);
        return imported;
    }

    /**
     * Imports every open conversation that has an assignee but no ACTIVE assignment row. Safe to repeat: a second
     * run finds nothing left to import.
     *
     * @return how many conversations were imported
     */
    public int importLegacyAssignments(long tenantId) {
        return jdbc.sql("""
                        WITH legacy AS (
                            SELECT c.id, c.inbox_id, c.assignee_agent_id
                              FROM chat_conversation c
                             WHERE c.tenant_id = :tenantId AND c.assignee_agent_id IS NOT NULL
                               AND c.status IN ('OPEN', 'PENDING', 'IN_PROGRESS')
                               AND NOT EXISTS (SELECT 1 FROM allocation_assignment a
                                                WHERE a.tenant_id = c.tenant_id AND a.conversation_id = c.id
                                                  AND a.status = 'ACTIVE')
                             ORDER BY c.id
                               FOR UPDATE OF c)
                        INSERT INTO allocation_assignment (tenant_id, inbox_id, conversation_id, agent_id, status, strategy)
                        SELECT :tenantId, inbox_id, id, assignee_agent_id, 'ACTIVE', 'LEGACY_IMPORT' FROM legacy
                        """)
                .param("tenantId", tenantId)
                .update();
    }

    /**
     * Sets each agent's counter to its number of ACTIVE rows, locking the counter rows in ascending agent id
     * (INV-7). Agents without ACTIVE rows keep their counter, which the reconciler verifies.
     */
    public void alignCounters(long tenantId) {
        jdbc.sql("""
                        INSERT INTO allocation_agent_state (tenant_id, agent_id, active_chat_count)
                        SELECT tenant_id, agent_id, count(*)
                          FROM allocation_assignment
                         WHERE tenant_id = :tenantId AND status = 'ACTIVE'
                         GROUP BY tenant_id, agent_id
                         ORDER BY agent_id
                        ON CONFLICT (tenant_id, agent_id) DO UPDATE
                           SET active_chat_count = EXCLUDED.active_chat_count,
                               version = allocation_agent_state.version + 1
                        """)
                .param("tenantId", tenantId)
                .update();
    }
}
