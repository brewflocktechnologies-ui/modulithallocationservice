package com.javatechie.modulithallocationservice.chatallocation;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.simple.JdbcClient;

import java.time.Duration;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** FR-11 / FR-12: every state change writes exactly one audit row, in its own transaction, and rows never change. */
@SpringBootTest(properties = {
        "allocation.scheduling.enabled=false",
        "allocation.queue.enabled=true",
        "allocation.queue.dispatcher-enabled=false",
        "allocation.queue.max-attempts=1",
        "allocation.engine.cache-ttl=0s"})
@Import(ChatFixture.class)
class AuditTests extends PostgresIntegrationTest {

    @Autowired
    ChatAllocationService service;
    @Autowired
    QueueDispatcher dispatcher;
    @Autowired
    ChatFixture fx;
    @Autowired
    JdbcClient jdbc;

    private List<String> trail(long tenant, long conversation) {
        return jdbc.sql("SELECT event_type || '/' || actor_type FROM allocation_audit "
                        + "WHERE tenant_id = :t AND conversation_id = :c ORDER BY id")
                .param("t", tenant).param("c", conversation).query(String.class).list();
    }

    @Test
    void assignReleaseAndReassignEachLeaveOneRow() {
        long tenant = fx.tenant();
        long inbox = fx.inbox(tenant, null);
        long first = fx.onlineAgent(tenant, inbox);
        long second = fx.onlineAgent(tenant, inbox);
        long conversation = fx.openConversation(tenant, inbox);

        service.allocate(tenant, conversation);
        service.allocate(tenant, conversation);                          // already assigned: no change, no row
        service.reassign(tenant, conversation, second, false);
        service.reassign(tenant, conversation, second, false);           // unchanged: no row
        service.release(tenant, conversation, ReleaseReason.RESOLVED);
        service.release(tenant, conversation, ReleaseReason.RESOLVED);   // repeat: no row

        assertThat(trail(tenant, conversation)).containsExactly("ASSIGNED/API", "REASSIGNED/API", "RELEASED/API");
        assertThat(jdbc.sql("SELECT state_after::text FROM allocation_audit WHERE tenant_id = :t AND conversation_id = :c "
                        + "AND event_type = 'ASSIGNED'").param("t", tenant).param("c", conversation)
                .query(String.class).single())
                .contains("\"agentId\": " + first).contains("\"source\": \"api\"");
        assertThat(jdbc.sql("SELECT state_before::text || ' -> ' || state_after::text FROM allocation_audit "
                        + "WHERE tenant_id = :t AND conversation_id = :c AND event_type = 'REASSIGNED'")
                .param("t", tenant).param("c", conversation).query(String.class).single())
                .contains("\"agentId\": " + first).contains("\"agentId\": " + second);
        assertThat(jdbc.sql("SELECT state_after::text FROM allocation_audit WHERE tenant_id = :t AND conversation_id = :c "
                        + "AND event_type = 'RELEASED'").param("t", tenant).param("c", conversation)
                .query(String.class).single()).contains("RESOLVED");
    }

    @Test
    void refusalsAndPreviewsChangeNothingSoTheyLeaveNoRow() {
        long tenant = fx.tenant();
        long inbox = fx.inbox(tenant, null);
        long agent = fx.onlineAgent(tenant, inbox);
        fx.presence(tenant, agent, "OFFLINE", Duration.ZERO);
        fx.queuePolicy(tenant, "TENANT", tenant, false);
        long conversation = fx.openConversation(tenant, inbox);

        service.allocate(tenant, conversation);       // no eligible agent, queue off: refused
        service.preview(tenant, conversation);
        service.reassign(tenant, conversation, agent, false);

        assertThat(trail(tenant, conversation)).isEmpty();
    }

    @Test
    void aReassignThatRollsBackLeavesNoAuditRow() {
        long tenant = fx.tenant();
        long inbox = fx.inbox(tenant, null);
        long source = fx.onlineAgent(tenant, inbox);
        long full = fx.onlineAgent(tenant, inbox);
        fx.agentCapacity(tenant, full, null, 1);
        long moving = fx.openConversation(tenant, inbox);
        service.allocate(tenant, moving);                              // -> source
        service.allocate(tenant, fx.openConversation(tenant, inbox));  // -> full (0/1 beats 1/3), now at its limit

        assertThat(service.reassign(tenant, moving, full, false)).isInstanceOf(ReassignResult.TargetAtCapacity.class);

        assertThat(trail(tenant, moving)).containsExactly("ASSIGNED/API");
        assertThat(fx.assignee(tenant, moving)).isEqualTo(source);
    }

    @Test
    void theQueueLifecycleIsAudited() {
        long tenant = fx.tenant();
        long inbox = fx.inbox(tenant, null);
        long agent = fx.onlineAgent(tenant, inbox);
        fx.agentCapacity(tenant, agent, null, 1);
        long holder = fx.openConversation(tenant, inbox);
        service.allocate(tenant, holder);
        long served = fx.openConversation(tenant, inbox);
        long closing = fx.openConversation(tenant, inbox);
        long failing = fx.openConversation(tenant, inbox);
        service.allocate(tenant, served);
        service.allocate(tenant, closing);
        service.allocate(tenant, failing);

        fx.setConversationStatus(tenant, closing, "CLOSED");
        assertThat(service.cancelObsoleteQueued()).isEqualTo(1);         // the sweep alone cancels 'closing'
        service.release(tenant, holder, ReleaseReason.RESOLVED);
        dispatcher.dispatchInbox(tenant, inbox, true);                   // serves 'served'
        dispatcher.dispatchInbox(tenant, inbox, true);                   // 'failing' cannot be served: max-attempts=1
        assertThat(service.retryFailed(tenant, null)).isEqualTo(1);

        assertThat(trail(tenant, served)).containsExactly("QUEUED/API", "ASSIGNED/QUEUE");
        assertThat(trail(tenant, closing)).containsExactly("QUEUED/API", "QUEUE_CANCELLED/QUEUE");
        assertThat(trail(tenant, failing)).containsExactly("QUEUED/API", "QUEUE_FAILED/QUEUE", "QUEUE_RETRIED/API");
    }

    @Test
    void aClaimedRowThatTurnsObsoleteIsCancelledAndAudited() {
        long tenant = fx.tenant();
        long inbox = fx.inbox(tenant, null);
        long agent = fx.onlineAgent(tenant, inbox);
        fx.agentCapacity(tenant, agent, null, 1);
        long holder = fx.openConversation(tenant, inbox);
        service.allocate(tenant, holder);
        long waiting = fx.openConversation(tenant, inbox);
        service.allocate(tenant, waiting);
        service.release(tenant, holder, ReleaseReason.RESOLVED);
        fx.setConversationStatus(tenant, waiting, "RESOLVED");

        dispatcher.dispatchInbox(tenant, inbox, true);    // claimed, then found closed (the sweep did not run)

        assertThat(trail(tenant, waiting)).containsExactly("QUEUED/API", "QUEUE_CANCELLED/QUEUE");
    }

    @Test
    void auditRowsCannotBeChanged() {
        long tenant = fx.tenant();
        long inbox = fx.inbox(tenant, null);
        fx.onlineAgent(tenant, inbox);
        long conversation = fx.openConversation(tenant, inbox);
        service.allocate(tenant, conversation);

        assertThatThrownBy(() -> jdbc.sql("UPDATE allocation_audit SET actor_type = 'QUEUE' WHERE tenant_id = :t")
                .param("t", tenant).update()).hasMessageContaining("append only");
        assertThatThrownBy(() -> jdbc.sql("DELETE FROM allocation_audit WHERE tenant_id = :t")
                .param("t", tenant).update()).hasMessageContaining("append only");
    }
}
