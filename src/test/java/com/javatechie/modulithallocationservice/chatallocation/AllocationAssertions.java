package com.javatechie.modulithallocationservice.chatallocation;

import org.springframework.jdbc.core.simple.JdbcClient;

import static org.assertj.core.api.Assertions.assertThat;

/** The post-run database assertions of spec TST-3, scoped to one tenant. Every concurrency run ends here. */
public final class AllocationAssertions {

    private AllocationAssertions() {
    }

    public static void assertInvariants(JdbcClient jdbc, long tenantId, int maxCapacity) {
        // 1. no capacity violation
        assertThat(jdbc.sql("SELECT count(*) FROM allocation_agent_state "
                        + "WHERE tenant_id = :t AND active_chat_count > :cap")
                .param("t", tenantId).param("cap", maxCapacity).query(Long.class).single())
                .as("agents above capacity").isZero();
        // 2. no conversation with two ACTIVE assignments
        assertThat(jdbc.sql("SELECT conversation_id FROM allocation_assignment "
                        + "WHERE tenant_id = :t AND status = 'ACTIVE' GROUP BY conversation_id HAVING count(*) > 1")
                .param("t", tenantId).query(Long.class).list())
                .as("conversations with duplicate ACTIVE assignments").isEmpty();
        // 3. no drift between the counter and the ACTIVE rows
        assertThat(jdbc.sql("SELECT s.agent_id FROM allocation_agent_state s "
                        + "LEFT JOIN (SELECT agent_id, count(*) n FROM allocation_assignment "
                        + "            WHERE tenant_id = :t AND status = 'ACTIVE' GROUP BY agent_id) a "
                        + "  ON a.agent_id = s.agent_id "
                        + "WHERE s.tenant_id = :t AND s.active_chat_count <> coalesce(a.n, 0)")
                .param("t", tenantId).query(Long.class).list())
                .as("agents whose counter disagrees with their ACTIVE rows").isEmpty();
        // 4. no cross-tenant reference
        assertThat(jdbc.sql("SELECT count(*) FROM allocation_assignment a "
                        + "JOIN chat_agent g ON g.id = a.agent_id WHERE a.tenant_id = :t AND g.tenant_id <> a.tenant_id")
                .param("t", tenantId).query(Long.class).single())
                .as("assignments pointing at another tenant's agent").isZero();
        // the denormalised assignee on the conversation never disagrees with the ACTIVE row
        assertThat(jdbc.sql("SELECT count(*) FROM chat_conversation c "
                        + "LEFT JOIN allocation_assignment a ON a.tenant_id = c.tenant_id "
                        + " AND a.conversation_id = c.id AND a.status = 'ACTIVE' "
                        + "WHERE c.tenant_id = :t AND c.assignee_agent_id IS DISTINCT FROM a.agent_id")
                .param("t", tenantId).query(Long.class).single())
                .as("conversations whose assignee disagrees with the ACTIVE assignment").isZero();
    }
}
