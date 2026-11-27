package com.javatechie.modulithallocationservice.chatallocation;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.context.annotation.Import;
import org.springframework.transaction.support.TransactionTemplate;

import java.time.Duration;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;

/**
 * The dispatcher's own triggers: a released slot is filled by a background thread shortly after the releasing
 * transaction commits, and never by one that rolls back.
 */
@SpringBootTest(properties = {
        "allocation.scheduling.enabled=false",       // no polling: only the wake-up can move the queue
        "allocation.queue.enabled=true",
        "allocation.queue.dispatcher-enabled=true"})
@Import(ChatFixture.class)
class QueueWakeTests extends PostgresIntegrationTest {

    @Autowired
    ChatAllocationService service;
    @Autowired
    ChatFixture fx;
    @Autowired
    ApplicationEventPublisher publisher;
    @Autowired
    TransactionTemplate transactions;
    @Autowired
    QueueDispatcher dispatcher;
    @Autowired
    org.springframework.jdbc.core.simple.JdbcClient jdbc;

    private long fullInbox(long tenant, long inbox, long agent) {
        fx.agentCapacity(tenant, agent, null, 1);
        long holder = fx.openConversation(tenant, inbox);
        service.allocate(tenant, holder);
        return holder;
    }

    @Test
    void releasingACommittedSlotFillsTheQueueInTheBackground() {
        long tenant = fx.tenant();
        long inbox = fx.inbox(tenant, null);
        long agent = fx.onlineAgent(tenant, inbox);
        long holder = fullInbox(tenant, inbox, agent);
        long waiting = fx.openConversation(tenant, inbox);
        assertThat(service.allocate(tenant, waiting)).isInstanceOf(AllocationResult.Queued.class);

        service.release(tenant, holder, ReleaseReason.RESOLVED);

        await().atMost(Duration.ofSeconds(10)).untilAsserted(() ->
                assertThat(fx.queueStatus(tenant, waiting)).isEqualTo("ASSIGNED"));
        assertThat(fx.assignee(tenant, waiting)).isEqualTo(agent);
        assertThat(fx.counter(tenant, agent)).isEqualTo(1);
    }

    private int registryRows(long conversationId, boolean completedOnly) {
        return jdbc.sql("SELECT count(*) FROM event_publication WHERE serializedevent LIKE :marker"
                        + (completedOnly ? " AND completiondate IS NOT NULL" : ""))
                .param("marker", "%\"conversationId\":" + conversationId + ",%").query(Integer.class).single();
    }

    @Test
    void aRolledBackTransactionNeverWakesTheDispatcherAndLeavesNoPublication() throws Exception {
        long tenant = fx.tenant();
        long inbox = fx.inbox(tenant, null);
        long agent = fx.onlineAgent(tenant, inbox);
        fullInbox(tenant, inbox, agent);
        long waiting = fx.openConversation(tenant, inbox);
        service.allocate(tenant, waiting);

        transactions.executeWithoutResult(status -> {
            publisher.publishEvent(new AssignmentReleased(tenant, inbox, waiting, 1, agent, "RESOLVED"));
            status.setRollbackOnly();
        });
        Thread.sleep(1_000);   // a wake-up that wrongly fired would have spent an attempt by now

        assertThat(fx.queueAttempts(tenant, waiting)).isZero();
        assertThat(fx.queueStatus(tenant, waiting)).isEqualTo("PENDING");
        assertThat(registryRows(waiting, false)).as("DUR-1: a rollback publishes nothing").isZero();
    }

    @Test
    void aCommittedPublicationWakesTheDispatcherAndIsMarkedCompleteInTheRegistry() {
        long tenant = fx.tenant();
        long inbox = fx.inbox(tenant, null);
        long agent = fx.onlineAgent(tenant, inbox);
        long holder = fullInbox(tenant, inbox, agent);
        long waiting = fx.openConversation(tenant, inbox);
        service.allocate(tenant, waiting);
        // free the slot behind the engine's back so that only the published event can wake the dispatcher
        jdbc.sql("UPDATE allocation_assignment SET status = 'RELEASED', released_at = now(), release_reason = 'MANUAL' "
                + "WHERE tenant_id = :t AND conversation_id = :c").param("t", tenant).param("c", holder).update();
        jdbc.sql("UPDATE allocation_agent_state SET active_chat_count = 0 WHERE tenant_id = :t AND agent_id = :a")
                .param("t", tenant).param("a", agent).update();
        jdbc.sql("UPDATE chat_conversation SET assignee_agent_id = NULL WHERE tenant_id = :t AND id = :c")
                .param("t", tenant).param("c", holder).update();

        transactions.executeWithoutResult(status ->
                publisher.publishEvent(new AssignmentReleased(tenant, inbox, holder, 1, agent, "MANUAL")));

        await().atMost(Duration.ofSeconds(10)).untilAsserted(() ->
                assertThat(fx.queueStatus(tenant, waiting)).isEqualTo("ASSIGNED"));
        await().atMost(Duration.ofSeconds(10)).untilAsserted(() ->
                assertThat(registryRows(holder, true)).as("the registry marks the delivery complete").isEqualTo(1));
    }

    @Test
    void freeingAnAgentInOneInboxServesTheQueueOfAnother() {
        long tenant = fx.tenant();
        long shared = fx.inbox(tenant, null);                    // where the chat being moved lives
        long other = fx.inbox(tenant, null);                     // where somebody is waiting
        long agent = fx.onlineAgent(tenant, shared);
        fx.join(tenant, agent, other);
        long colleague = fx.onlineAgent(tenant, shared);
        fx.agentCapacity(tenant, agent, null, 1);
        long moving = fx.openConversation(tenant, shared);
        service.allocate(tenant, moving);                        // lowest id and 0/1 vs 0/3: 'agent' takes it, now full
        long waiting = fx.openConversation(tenant, other);       // only 'agent' belongs to this inbox
        assertThat(service.allocate(tenant, waiting)).isInstanceOf(AllocationResult.Queued.class);

        // CAP-3: the counter is global, so moving the chat to the colleague frees 'agent' for the OTHER inbox's queue
        assertThat(service.reassign(tenant, moving, colleague, false)).isInstanceOf(ReassignResult.Reassigned.class);

        await().atMost(Duration.ofSeconds(10)).untilAsserted(() ->
                assertThat(fx.queueStatus(tenant, waiting)).isEqualTo("ASSIGNED"));
        assertThat(fx.assignee(tenant, waiting)).isEqualTo(agent);
    }

    @Test
    void releasingInOneInboxAlsoServesTheQueueOfAnother() {
        long tenant = fx.tenant();
        long shared = fx.inbox(tenant, null);
        long other = fx.inbox(tenant, null);
        long agent = fx.onlineAgent(tenant, shared);
        fx.join(tenant, agent, other);
        fx.agentCapacity(tenant, agent, null, 1);
        long holder = fx.openConversation(tenant, shared);
        service.allocate(tenant, holder);
        long waiting = fx.openConversation(tenant, other);
        service.allocate(tenant, waiting);

        service.release(tenant, holder, ReleaseReason.RESOLVED);

        await().atMost(Duration.ofSeconds(10)).untilAsserted(() ->
                assertThat(fx.queueStatus(tenant, waiting)).isEqualTo("ASSIGNED"));
    }

    @Test
    void pollIsAnIdleNoOpWhileSchedulingIsOff() {
        long tenant = fx.tenant();
        long inbox = fx.inbox(tenant, null);
        long agent = fx.onlineAgent(tenant, inbox);
        long holder = fullInbox(tenant, inbox, agent);
        long waiting = fx.openConversation(tenant, inbox);
        service.allocate(tenant, waiting);
        service.release(tenant, holder, ReleaseReason.CLOSED);
        await().atMost(Duration.ofSeconds(10)).untilAsserted(() ->
                assertThat(fx.queueStatus(tenant, waiting)).isEqualTo("ASSIGNED"));

        dispatcher.poll();                                      // scheduling is off in this context, so nothing happens

        assertThat(fx.counter(tenant, agent)).isEqualTo(1);
    }
}
