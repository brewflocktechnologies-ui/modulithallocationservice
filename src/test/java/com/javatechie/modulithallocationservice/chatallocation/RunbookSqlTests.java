package com.javatechie.modulithallocationservice.chatallocation;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.context.annotation.Import;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.jdbc.core.simple.JdbcClient;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * The SQL that OPERATIONS.md tells an operator to run. If the schema changes under it, this fails instead of the runbook
 * going stale. Keep the statements in step with the document.
 */
@Import(ChatFixture.class)
class RunbookSqlTests extends PostgresIntegrationTest {

    @Autowired
    JdbcClient jdbc;
    @Autowired
    ChatFixture fx;

    @AfterEach
    void cleanUp() {
        fx.clearSystemFlags();
    }

    @Test
    void theKillSwitchAndTheSystemFlagStatementsWork() {
        jdbc.sql("INSERT INTO allocation_system_flag (flag_key, flag_value) VALUES ('engine.enabled', 'false') "
                + "ON CONFLICT (flag_key) DO UPDATE SET flag_value = 'false', updated_at = now()").update();
        jdbc.sql("INSERT INTO allocation_system_flag (flag_key, flag_value) VALUES ('engine.tenant-allowlist', '12,57') "
                + "ON CONFLICT (flag_key) DO UPDATE SET flag_value = '12,57', updated_at = now()").update();
        jdbc.sql("INSERT INTO allocation_system_flag (flag_key, flag_value) VALUES ('engine.mode', 'SHADOW') "
                + "ON CONFLICT (flag_key) DO UPDATE SET flag_value = 'SHADOW', updated_at = now()").update();

        assertThat(jdbc.sql("SELECT flag_key, flag_value, updated_at FROM allocation_system_flag ORDER BY flag_key")
                .query().listOfRows()).hasSize(3);
        assertThat(jdbc.sql("DELETE FROM allocation_system_flag WHERE flag_key = 'engine.enabled'").update()).isEqualTo(1);
        // an empty allowlist means no restriction and is a valid row
        jdbc.sql("UPDATE allocation_system_flag SET flag_value = '' WHERE flag_key = 'engine.tenant-allowlist'").update();
        assertThatThrownBy(() -> jdbc.sql("UPDATE allocation_system_flag SET flag_value = 'maybe' WHERE flag_key = 'engine.mode'").update())
                .isInstanceOf(DataIntegrityViolationException.class);
    }

    @Test
    void theAuditQueryNamesWhoChangedTheSystemFlags() {
        fx.setSystemFlag("engine.enabled", "false");

        assertThat(jdbc.sql("""
                        SELECT changed_at, flag_key, old_value, new_value, actor_id
                          FROM allocation_flag_audit WHERE scope_type = 'SYSTEM' ORDER BY id DESC LIMIT 20
                        """).query().listOfRows()).isNotEmpty();
    }

    @Test
    void theShadowAgreementQueryRuns() {
        assertThat(jdbc.sql("""
                        SELECT count(*) FILTER (WHERE selected_agent_id = legacy_agent_id) AS agreed, count(*) AS compared
                          FROM allocation_decision
                         WHERE tenant_id = 1 AND mode = 'SHADOW' AND legacy_agent_id IS NOT NULL
                           AND created_at > now() - interval '24 hours'
                        """).query().singleRow()).containsKeys("agreed", "compared");
    }

    @Test
    void theUnadoptedConversationsQueryCountsChatsAssignedByHand() {
        long tenant = fx.tenant();
        long inbox = fx.inbox(tenant, null);
        long agent = fx.onlineAgent(tenant, inbox);
        fx.assignByHand(tenant, fx.openConversation(tenant, inbox), agent);

        Long unadopted = jdbc.sql("""
                        SELECT count(*) FROM chat_conversation c
                         WHERE c.tenant_id = :t AND c.assignee_agent_id IS NOT NULL AND c.status IN ('OPEN', 'PENDING', 'IN_PROGRESS')
                           AND NOT EXISTS (SELECT 1 FROM allocation_assignment a
                                            WHERE a.tenant_id = c.tenant_id AND a.conversation_id = c.id AND a.status = 'ACTIVE')
                        """).param("t", tenant).query(Long.class).single();

        assertThat(unadopted).isEqualTo(1);
    }

    @Test
    void theDriftQueryFindsACounterThatDisagreesWithItsAssignmentsAndNothingElse() {
        long tenant = fx.tenant();
        long inbox = fx.inbox(tenant, null);
        long agent = fx.onlineAgent(tenant, inbox);
        fx.setCounter(tenant, agent, 2);

        String drift = """
                SELECT s.tenant_id, s.agent_id, s.active_chat_count AS counter, count(a.id) AS active_rows
                  FROM allocation_agent_state s
                  LEFT JOIN allocation_assignment a
                         ON a.tenant_id = s.tenant_id AND a.agent_id = s.agent_id AND a.status = 'ACTIVE'
                 WHERE s.tenant_id = :t
                 GROUP BY s.tenant_id, s.agent_id, s.active_chat_count
                HAVING s.active_chat_count <> count(a.id)
                """;
        assertThat(jdbc.sql(drift).param("t", tenant).query().listOfRows())
                .singleElement().satisfies(row -> assertThat(row.get("counter")).isEqualTo(2));

        fx.setCounter(tenant, agent, 0);
        assertThat(jdbc.sql(drift).param("t", tenant).query().listOfRows()).isEmpty();
    }

    @Test
    void theQueueStatusQueryRuns() {
        assertThat(jdbc.sql("SELECT status, count(*) FROM allocation_queue WHERE tenant_id = 1 GROUP BY status")
                .query().listOfRows()).isNotNull();
    }
}
