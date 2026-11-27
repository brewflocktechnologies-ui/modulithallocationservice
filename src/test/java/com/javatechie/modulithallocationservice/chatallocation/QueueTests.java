package com.javatechie.modulithallocationservice.chatallocation;

import com.javatechie.modulithallocationservice.chatallocation.persistence.QueueRepository;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.simple.JdbcClient;

import javax.sql.DataSource;
import java.sql.Connection;
import java.sql.Statement;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

/** Spec section 8: the durable queue and its dispatcher, driven step by step (the background triggers are off). */
@SpringBootTest(properties = {
        "allocation.scheduling.enabled=false",
        "allocation.queue.enabled=true",
        "allocation.queue.dispatcher-enabled=false",
        "allocation.queue.max-attempts=2",
        "allocation.queue.max-depth=5",
        "allocation.queue.depth-cache-ttl=0s",
        "allocation.queue.sweep-interval=0s",
        "allocation.engine.cache-ttl=0s"})
@Import(ChatFixture.class)
class QueueTests extends PostgresIntegrationTest {

    @Autowired
    ChatAllocationService service;
    @Autowired
    QueueDispatcher dispatcher;
    @Autowired
    QueueRepository queueRepository;
    @Autowired
    ChatFixture fx;
    @Autowired
    JdbcClient jdbc;
    @Autowired
    DataSource dataSource;

    /** Tenant with one inbox and one online agent who can hold {@code capacity} chats. */
    private record Setup(long tenant, long inbox, long agent) {
    }

    private Setup setup(int capacity) {
        long tenant = fx.tenant();
        long inbox = fx.inbox(tenant, null);
        long agent = fx.onlineAgent(tenant, inbox);
        fx.agentCapacity(tenant, agent, null, capacity);
        return new Setup(tenant, inbox, agent);
    }

    private long assign(Setup s) {
        long conversation = fx.openConversation(s.tenant(), s.inbox());
        assertThat(service.allocate(s.tenant(), conversation)).isInstanceOf(AllocationResult.Assigned.class);
        return conversation;
    }

    private AllocationResult.Queued queue(Setup s, long conversation) {
        AllocationResult result = service.allocate(s.tenant(), conversation);
        assertThat(result).isInstanceOf(AllocationResult.Queued.class);
        return (AllocationResult.Queued) result;
    }

    private long queuedConversation(Setup s) {
        long conversation = fx.openConversation(s.tenant(), s.inbox());
        queue(s, conversation);
        return conversation;
    }

    // ------------------------------------------------------------------ enqueue (FR-13)

    @Test
    void aFullInboxQueuesConversationsInArrivalOrder() {
        Setup s = setup(1);
        assign(s);
        long second = fx.openConversation(s.tenant(), s.inbox());
        long third = fx.openConversation(s.tenant(), s.inbox());

        AllocationResult.Queued first = queue(s, second);
        AllocationResult.Queued next = queue(s, third);

        assertThat(first.position()).isEqualTo(1);
        assertThat(next.position()).isEqualTo(2);
        assertThat(first.entry().status()).isEqualTo("PENDING");
        assertThat(first.decision().rejections()).extracting(r -> r.reason().name()).containsExactly("AT_CAPACITY");
        assertThat(fx.queueRows(s.tenant(), "PENDING")).isEqualTo(2);
        assertThat(fx.totalActiveAssignments(s.tenant())).isEqualTo(1);
        // FIFO key is the conversation's creation time
        assertThat(first.entry().orderKey()).isBefore(next.entry().orderKey());
    }

    @Test
    void anInboxWithNobodyAvailableQueuesToo() {
        long tenant = fx.tenant();
        long inbox = fx.inbox(tenant, null);
        long agent = fx.onlineAgent(tenant, inbox);
        fx.presence(tenant, agent, "OFFLINE", Duration.ZERO);

        AllocationResult result = service.allocate(tenant, fx.openConversation(tenant, inbox));

        assertThat(result).isInstanceOf(AllocationResult.Queued.class);
        assertThat(((AllocationResult.Queued) result).decision().rejections()).hasSize(1);
    }

    @Test
    void anAlreadyWaitingConversationKeepsItsPlaceAndDoesNotJumpTheLine() {
        Setup s = setup(1);
        long holder = assign(s);
        long waiting = fx.openConversation(s.tenant(), s.inbox());
        AllocationResult.Queued first = queue(s, waiting);
        service.release(s.tenant(), holder, ReleaseReason.RESOLVED);   // a slot is free, but the dispatcher is off

        AllocationResult again = service.allocate(s.tenant(), waiting);

        assertThat(again).isInstanceOf(AllocationResult.Queued.class);
        assertThat(((AllocationResult.Queued) again).entry().id()).isEqualTo(first.entry().id());
        assertThat(((AllocationResult.Queued) again).decision()).isNull();
        assertThat(fx.queueRows(s.tenant(), "PENDING")).isEqualTo(1);
        assertThat(fx.totalActiveAssignments(s.tenant())).isZero();
    }

    @Test
    void thePolicyDecidesWhetherAnInboxQueuesInboxBeforeTenant() {
        Setup s = setup(1);
        assign(s);
        fx.queuePolicy(s.tenant(), "INBOX", s.inbox(), false);

        assertThat(service.allocate(s.tenant(), fx.openConversation(s.tenant(), s.inbox())))
                .as("inbox policy switches the queue off").isInstanceOf(AllocationResult.NoCapacity.class);

        Setup other = setup(1);
        assign(other);
        fx.queuePolicy(other.tenant(), "TENANT", other.tenant(), false);
        assertThat(service.allocate(other.tenant(), fx.openConversation(other.tenant(), other.inbox())))
                .as("tenant policy switches it off").isInstanceOf(AllocationResult.NoCapacity.class);
        fx.queuePolicy(other.tenant(), "INBOX", other.inbox(), true);
        assertThat(service.allocate(other.tenant(), fx.openConversation(other.tenant(), other.inbox())))
                .as("inbox beats tenant").isInstanceOf(AllocationResult.Queued.class);
    }

    @Test
    void aFullQueueRefusesNewEntriesAndWritesNothing() {
        Setup s = setup(1);
        assign(s);
        for (int i = 0; i < 5; i++) {
            queuedConversation(s);
        }

        AllocationResult result = service.allocate(s.tenant(), fx.openConversation(s.tenant(), s.inbox()));

        assertThat(result).isInstanceOf(AllocationResult.QueueFull.class);
        assertThat(fx.queueRows(s.tenant(), "PENDING")).isEqualTo(5);
    }

    // ------------------------------------------------------------------ dispatch (FR-14)

    @Test
    void aFreedSlotGoesToTheOldestWaitingConversation() {
        Setup s = setup(1);
        long holder = assign(s);
        long oldest = queuedConversation(s);
        long newest = queuedConversation(s);

        service.release(s.tenant(), holder, ReleaseReason.RESOLVED);
        int assigned = dispatcher.dispatchInbox(s.tenant(), s.inbox(), true);

        assertThat(assigned).isEqualTo(1);
        assertThat(fx.queueStatus(s.tenant(), oldest)).isEqualTo("ASSIGNED");
        assertThat(fx.queueStatus(s.tenant(), newest)).isEqualTo("PENDING");
        assertThat(fx.assignee(s.tenant(), oldest)).isEqualTo(s.agent());
        assertThat(fx.counter(s.tenant(), s.agent())).isEqualTo(1);
    }

    @Test
    void severalFreedSlotsAreFilledInOrderAndTheFirstFailureStopsTheInbox() {
        Setup s = setup(3);
        List<Long> holders = new ArrayList<>();
        for (int i = 0; i < 3; i++) {
            holders.add(assign(s));
        }
        List<Long> waiting = new ArrayList<>();
        for (int i = 0; i < 5; i++) {
            waiting.add(queuedConversation(s));
        }
        service.release(s.tenant(), holders.get(0), ReleaseReason.CLOSED);
        service.release(s.tenant(), holders.get(1), ReleaseReason.CLOSED);

        int assigned = dispatcher.dispatchInbox(s.tenant(), s.inbox(), true);

        assertThat(assigned).isEqualTo(2);
        assertThat(fx.queueStatus(s.tenant(), waiting.get(0))).isEqualTo("ASSIGNED");
        assertThat(fx.queueStatus(s.tenant(), waiting.get(1))).isEqualTo("ASSIGNED");
        // the third cannot be served: it is the one that pays the attempt, nobody behind it is touched
        assertThat(fx.queueStatus(s.tenant(), waiting.get(2))).isEqualTo("PENDING");
        assertThat(fx.queueAttempts(s.tenant(), waiting.get(2))).isEqualTo(1);
        assertThat(fx.queueAttempts(s.tenant(), waiting.get(3))).isZero();
        assertThat(fx.queueAttempts(s.tenant(), waiting.get(4))).isZero();
        assertThat(fx.queueRows(s.tenant(), "CLAIMED")).isZero();
        // no starvation: assignment order equals arrival order
        List<Long> assignedOrder = jdbc.sql("SELECT conversation_id FROM allocation_assignment WHERE tenant_id = :t "
                        + "AND status = 'ACTIVE' AND conversation_id IN (:ids) ORDER BY assigned_at, id")
                .param("t", s.tenant()).param("ids", waiting).query(Long.class).list();
        assertThat(assignedOrder).containsExactly(waiting.get(0), waiting.get(1));
    }

    @Test
    void aHeadRowInBackoffBlocksTheInboxUntilCapacityWakesIt() {
        Setup s = setup(1);
        long holder = assign(s);
        long head = queuedConversation(s);
        long behind = queuedConversation(s);
        assertThat(dispatcher.dispatchInbox(s.tenant(), s.inbox(), true)).as("no capacity yet").isZero();
        assertThat(fx.queueAttempts(s.tenant(), head)).isEqualTo(1);
        jdbc.sql("UPDATE allocation_queue SET next_attempt_at = now() + interval '1 hour' "
                + "WHERE tenant_id = :t AND conversation_id = :c").param("t", s.tenant()).param("c", head).update();

        // the head is in backoff, so the inbox is not worked at all: 'behind' may not overtake it
        assertThat(dispatcher.dispatchInbox(s.tenant(), s.inbox(), false)).isZero();
        dispatcher.dispatchDue();                                       // a poll must not claim it either
        assertThat(fx.queueAttempts(s.tenant(), head)).isEqualTo(1);
        assertThat(fx.queueAttempts(s.tenant(), behind)).isZero();
        assertThat(fx.queueStatus(s.tenant(), behind)).isEqualTo("PENDING");

        service.release(s.tenant(), holder, ReleaseReason.RESOLVED);
        assertThat(dispatcher.dispatchInbox(s.tenant(), s.inbox(), true)).isEqualTo(1);
        assertThat(fx.queueStatus(s.tenant(), head)).isEqualTo("ASSIGNED");
        assertThat(fx.queueStatus(s.tenant(), behind)).isEqualTo("PENDING");
    }

    @Test
    void higherPriorityGoesFirstAndOlderBreaksTies() {
        Setup s = setup(1);
        long holder = assign(s);
        long oldLow = fx.openConversation(s.tenant(), s.inbox());
        long newHigh = fx.openConversation(s.tenant(), s.inbox());
        queue(s, oldLow);
        queue(s, newHigh);
        jdbc.sql("UPDATE allocation_queue SET priority = 5 WHERE tenant_id = :t AND conversation_id = :c")
                .param("t", s.tenant()).param("c", newHigh).update();
        assertThat(queueRepository.position(queueRepository.findLive(s.tenant(), oldLow).orElseThrow())).isEqualTo(2);

        service.release(s.tenant(), holder, ReleaseReason.RESOLVED);
        dispatcher.dispatchInbox(s.tenant(), s.inbox(), true);

        assertThat(fx.queueStatus(s.tenant(), newHigh)).isEqualTo("ASSIGNED");
        assertThat(fx.queueStatus(s.tenant(), oldLow)).isEqualTo("PENDING");
    }

    // ------------------------------------------------------------------ dead letter, retry, cancel (FR-15)

    @Test
    void exhaustedAttemptsDeadLetterTheRowAndAnAdminRetryRevivesIt() {
        long tenant = fx.tenant();
        long inbox = fx.inbox(tenant, null);
        long agent = fx.onlineAgent(tenant, inbox);
        fx.presence(tenant, agent, "OFFLINE", Duration.ZERO);
        long conversation = fx.openConversation(tenant, inbox);
        service.allocate(tenant, conversation);

        dispatcher.dispatchInbox(tenant, inbox, true);   // attempt 1
        dispatcher.dispatchInbox(tenant, inbox, true);   // attempt 2 = max-attempts

        assertThat(fx.queueStatus(tenant, conversation)).isEqualTo("FAILED");
        assertThat(service.status(tenant, conversation)).isInstanceOfSatisfying(StatusResult.Status.class, s -> {
            assertThat(s.state()).isEqualTo("FAILED");
            assertThat(s.queue().position()).isNull();
            assertThat(s.queue().attempts()).isEqualTo(2);
        });
        assertThat(dispatcher.dispatchInbox(tenant, inbox, true)).as("FAILED rows are not served").isZero();

        long otherInbox = fx.inbox(tenant, null);
        assertThat(service.retryFailed(tenant, otherInbox)).as("filter by inbox").isZero();
        fx.presence(tenant, agent, "ONLINE", Duration.ZERO);
        assertThat(service.retryFailed(tenant, null)).isEqualTo(1);
        assertThat(fx.queueStatus(tenant, conversation)).isEqualTo("PENDING");
        assertThat(fx.queueAttempts(tenant, conversation)).isZero();

        assertThat(dispatcher.dispatchInbox(tenant, inbox, false)).isEqualTo(1);
        assertThat(fx.queueStatus(tenant, conversation)).isEqualTo("ASSIGNED");
    }

    @Test
    void aClosedConversationIsCancelledByTheSweepWithoutBeingAssigned() {
        Setup s = setup(1);
        long holder = assign(s);
        long waiting = queuedConversation(s);
        service.release(s.tenant(), holder, ReleaseReason.RESOLVED);
        fx.setConversationStatus(s.tenant(), waiting, "CLOSED");

        dispatcher.dispatchDue();

        assertThat(fx.queueStatus(s.tenant(), waiting)).isEqualTo("CANCELLED");
        assertThat(fx.totalActiveAssignments(s.tenant())).isZero();
    }

    @Test
    void aConversationClosedAfterBeingClaimedIsCancelledWhenReached() {
        Setup s = setup(1);
        long holder = assign(s);
        long closing = queuedConversation(s);
        long next = queuedConversation(s);
        service.release(s.tenant(), holder, ReleaseReason.RESOLVED);
        fx.setConversationStatus(s.tenant(), closing, "RESOLVED");

        int assigned = dispatcher.dispatchInbox(s.tenant(), s.inbox(), true);   // skips the sweep on purpose

        assertThat(fx.queueStatus(s.tenant(), closing)).isEqualTo("CANCELLED");
        assertThat(assigned).as("a cancelled row is not a failure, so the next one is served").isEqualTo(1);
        assertThat(fx.queueStatus(s.tenant(), next)).isEqualTo("ASSIGNED");
    }

    @Test
    void aConversationAssignedBehindTheEnginesBackIsCancelled() {
        Setup s = setup(2);
        long other = assign(s);
        assign(s);
        long waiting = queuedConversation(s);
        service.release(s.tenant(), other, ReleaseReason.RESOLVED);
        // someone assigned it manually, outside the engine
        jdbc.sql("INSERT INTO allocation_assignment (tenant_id, inbox_id, conversation_id, agent_id, status, strategy) "
                        + "VALUES (:t, :i, :c, :a, 'ACTIVE', 'MANUAL')")
                .param("t", s.tenant()).param("i", s.inbox()).param("c", waiting).param("a", s.agent()).update();

        dispatcher.dispatchInbox(s.tenant(), s.inbox(), true);

        assertThat(fx.queueStatus(s.tenant(), waiting)).isEqualTo("CANCELLED");
    }

    @Test
    void aTenantMovedOutOfNewLeavesItsWaitingRowsAloneUntilItReturns() {
        Setup s = setup(1);
        long holder = assign(s);
        long head = queuedConversation(s);
        long behind = queuedConversation(s);
        service.release(s.tenant(), holder, ReleaseReason.RESOLVED);
        fx.flagPolicy(s.tenant(), "TENANT", s.tenant(), "LEGACY", null, null);

        // FLAG-3: the dispatcher stops for this tenant; nothing is assigned, no attempt is spent, no claim is left over
        assertThat(dispatcher.dispatchInbox(s.tenant(), s.inbox(), true)).isZero();

        assertThat(fx.queueStatus(s.tenant(), head)).isEqualTo("PENDING");
        assertThat(fx.queueStatus(s.tenant(), behind)).isEqualTo("PENDING");
        assertThat(fx.queueAttempts(s.tenant(), head)).isZero();
        assertThat(fx.queueRows(s.tenant(), "CLAIMED")).isZero();

        fx.flagPolicy(s.tenant(), "TENANT", s.tenant(), "NEW", null, null);
        assertThat(dispatcher.dispatchInbox(s.tenant(), s.inbox(), false)).isEqualTo(1);
        assertThat(fx.queueStatus(s.tenant(), head)).isEqualTo("ASSIGNED");
    }

    // ------------------------------------------------------------------ crash safety and coordination (DUR-3, FIFO)

    @Test
    void claimsOfADeadDispatcherAreReturnedAndServed() {
        Setup s = setup(1);
        long holder = assign(s);
        long waiting = queuedConversation(s);
        service.release(s.tenant(), holder, ReleaseReason.RESOLVED);
        assertThat(queueRepository.claimBatch(s.tenant(), s.inbox(), 20, "dead-dispatcher")).hasSize(1);
        assertThat(fx.queueStatus(s.tenant(), waiting)).isEqualTo("CLAIMED");
        jdbc.sql("UPDATE allocation_queue SET claimed_at = now() - interval '5 minutes' WHERE status = 'CLAIMED' "
                + "AND tenant_id = :t").param("t", s.tenant()).update();

        int assigned = dispatcher.dispatchDue();

        assertThat(assigned).isGreaterThanOrEqualTo(1);
        assertThat(fx.queueStatus(s.tenant(), waiting)).isEqualTo("ASSIGNED");
    }

    @Test
    void aFreshClaimBelongsToAnotherDispatcherAndIsLeftAlone() {
        Setup s = setup(1);
        long holder = assign(s);
        long waiting = queuedConversation(s);
        long behind = queuedConversation(s);
        service.release(s.tenant(), holder, ReleaseReason.RESOLVED);
        assertThat(queueRepository.claimBatch(s.tenant(), s.inbox(), 1, "other-instance")).hasSize(1);

        // one dispatcher per inbox: while the other instance holds a claim, this one must not touch the inbox
        assertThat(dispatcher.dispatchInbox(s.tenant(), s.inbox(), false)).isZero();

        assertThat(fx.queueStatus(s.tenant(), waiting)).isEqualTo("CLAIMED");
        assertThat(fx.queueStatus(s.tenant(), behind)).isEqualTo("PENDING");
    }

    @Test
    void aDispatcherHoldingTheInboxLockExcludesAllOthers() throws Exception {
        Setup s = setup(1);
        long holder = assign(s);
        long waiting = queuedConversation(s);
        service.release(s.tenant(), holder, ReleaseReason.RESOLVED);

        try (Connection other = dataSource.getConnection()) {
            other.setAutoCommit(false);
            try (Statement lock = other.createStatement()) {
                lock.execute("SELECT id FROM chat_inbox WHERE id = " + s.inbox() + " FOR NO KEY UPDATE");
            }

            assertThat(dispatcher.dispatchInbox(s.tenant(), s.inbox(), false)).isZero();
            assertThat(fx.queueStatus(s.tenant(), waiting)).isEqualTo("PENDING");
            other.rollback();
        }

        assertThat(dispatcher.dispatchInbox(s.tenant(), s.inbox(), false)).isEqualTo(1);
    }

    @Test
    void theBackgroundTriggersDoNothingWhileTheDispatcherIsDisabled() {
        Setup s = setup(1);
        long holder = assign(s);
        long waiting = queuedConversation(s);
        service.release(s.tenant(), holder, ReleaseReason.RESOLVED);   // publishes AssignmentReleased

        dispatcher.poll();

        assertThat(fx.queueStatus(s.tenant(), waiting)).isEqualTo("PENDING");
        assertThat(fx.queueAttempts(s.tenant(), waiting)).isZero();
    }

    @Test
    void statusReportsTheQueuePosition() {
        Setup s = setup(1);
        assign(s);
        long first = queuedConversation(s);
        long second = queuedConversation(s);

        assertThat(service.status(s.tenant(), first)).isInstanceOfSatisfying(StatusResult.Status.class, st -> {
            assertThat(st.state()).isEqualTo("QUEUED");
            assertThat(st.queue().position()).isEqualTo(1);
        });
        assertThat(service.status(s.tenant(), second)).isInstanceOfSatisfying(StatusResult.Status.class, st ->
                assertThat(st.queue().position()).isEqualTo(2));
    }
}
