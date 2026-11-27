package com.javatechie.modulithallocationservice.chatallocation;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.context.annotation.Import;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.jdbc.core.simple.JdbcClient;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** The database itself, not the Java code, must forbid the states the spec calls impossible. */
@Import(ChatFixture.class)
class SchemaConstraintTests extends PostgresIntegrationTest {

    @Autowired
    JdbcClient jdbc;
    @Autowired
    ChatFixture fixture;

    private long insertAssignment(long tenant, long inbox, long conversation, long agent, String status) {
        String released = "RELEASED".equals(status) ? ", now(), 'MANUAL'" : ", NULL, NULL";
        return jdbc.sql("INSERT INTO allocation_assignment (tenant_id, inbox_id, conversation_id, agent_id, "
                        + "status, released_at, release_reason, strategy) "
                        + "VALUES (:t, :i, :c, :a, :s" + released + ", 'BALANCED') RETURNING id")
                .param("t", tenant).param("i", inbox).param("c", conversation).param("a", agent).param("s", status)
                .query(Long.class).single();
    }

    @Test
    void flywayAppliedBothMigrations() {
        long applied = jdbc.sql("SELECT count(*) FROM flyway_schema_history WHERE success AND version IN ('1', '2', '3', '4')")
                .query(Long.class).single();
        assertThat(applied).isEqualTo(4);
    }

    @Test
    void secondActiveAssignmentForTheSameConversationIsRejected() {
        long tenant = fixture.tenant();
        long inbox = fixture.inbox(tenant, null);
        long agentA = fixture.onlineAgent(tenant, inbox);
        long agentB = fixture.onlineAgent(tenant, inbox);
        long conversation = fixture.openConversation(tenant, inbox);
        insertAssignment(tenant, inbox, conversation, agentA, "ACTIVE");

        assertThatThrownBy(() -> insertAssignment(tenant, inbox, conversation, agentB, "ACTIVE"))
                .isInstanceOf(DuplicateKeyException.class);
    }

    @Test
    void releasedHistoryRowsAreUnlimited() {
        long tenant = fixture.tenant();
        long inbox = fixture.inbox(tenant, null);
        long agent = fixture.onlineAgent(tenant, inbox);
        long conversation = fixture.openConversation(tenant, inbox);
        insertAssignment(tenant, inbox, conversation, agent, "RELEASED");
        insertAssignment(tenant, inbox, conversation, agent, "RELEASED");
        insertAssignment(tenant, inbox, conversation, agent, "ACTIVE");

        assertThat(fixture.totalActiveAssignments(tenant)).isEqualTo(1);
    }

    @Test
    void counterCanNeverGoNegative() {
        long tenant = fixture.tenant();
        long inbox = fixture.inbox(tenant, null);
        long agent = fixture.onlineAgent(tenant, inbox);

        assertThatThrownBy(() -> fixture.setCounter(tenant, agent, -1))
                .isInstanceOf(DataIntegrityViolationException.class);
    }

    @Test
    void capacityOutsideOneToNinetyNineIsRejected() {
        long tenant = fixture.tenant();
        long inbox = fixture.inbox(tenant, null);
        assertThatThrownBy(() -> fixture.policy(tenant, "INBOX", inbox, 0, null))
                .isInstanceOf(DataIntegrityViolationException.class);
        assertThatThrownBy(() -> fixture.policy(tenant, "INBOX", inbox, 100, null))
                .isInstanceOf(DataIntegrityViolationException.class);
        fixture.policy(tenant, "INBOX", inbox, 99, null);
    }

    @Test
    void activeAssignmentCannotCarryReleaseData() {
        long tenant = fixture.tenant();
        long inbox = fixture.inbox(tenant, null);
        long agent = fixture.onlineAgent(tenant, inbox);
        long conversation = fixture.openConversation(tenant, inbox);

        assertThatThrownBy(() -> jdbc.sql("INSERT INTO allocation_assignment (tenant_id, inbox_id, conversation_id, "
                        + "agent_id, status, released_at, release_reason, strategy) "
                        + "VALUES (:t, :i, :c, :a, 'ACTIVE', now(), 'MANUAL', 'BALANCED')")
                .param("t", tenant).param("i", inbox).param("c", conversation).param("a", agent).update())
                .isInstanceOf(DataIntegrityViolationException.class);
    }

    @Test
    void assignmentCannotReferenceAnotherTenantsAgent() {
        long tenantOne = fixture.tenant();
        long inboxOne = fixture.inbox(tenantOne, null);
        long conversation = fixture.openConversation(tenantOne, inboxOne);
        long tenantTwo = fixture.tenant();
        long inboxTwo = fixture.inbox(tenantTwo, null);
        long foreignAgent = fixture.onlineAgent(tenantTwo, inboxTwo);

        assertThatThrownBy(() -> insertAssignment(tenantOne, inboxOne, conversation, foreignAgent, "ACTIVE"))
                .isInstanceOf(DataIntegrityViolationException.class);
    }
}
