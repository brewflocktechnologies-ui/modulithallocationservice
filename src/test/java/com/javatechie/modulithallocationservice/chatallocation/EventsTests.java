package com.javatechie.modulithallocationservice.chatallocation;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.modulith.events.ApplicationModuleListener;
import org.springframework.modulith.events.IncompleteEventPublications;
import org.springframework.transaction.support.TransactionTemplate;

import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;

/** DUR-1: the four domain events leave through the Modulith registry, after commit, and are redelivered if a listener fails. */
@SpringBootTest(properties = {
        "allocation.scheduling.enabled=false",
        "allocation.queue.enabled=true",
        "allocation.queue.dispatcher-enabled=false",
        "allocation.engine.cache-ttl=0s"})
@Import({ChatFixture.class, EventsTests.Listeners.class})
class EventsTests extends PostgresIntegrationTest {

    /** Stands in for the conversation module, the realtime fan-out and analytics that the spec names as consumers. */
    @TestConfiguration
    static class Listeners {
        final List<Object> seen = new CopyOnWriteArrayList<>();
        final Map<Long, AtomicInteger> assignedDeliveries = new ConcurrentHashMap<>();

        @Bean
        Recorder recorder() {
            return new Recorder(seen, assignedDeliveries);
        }
    }

    static class Recorder {
        private final List<Object> seen;
        private final Map<Long, AtomicInteger> assignedDeliveries;

        Recorder(List<Object> seen, Map<Long, AtomicInteger> assignedDeliveries) {
            this.seen = seen;
            this.assignedDeliveries = assignedDeliveries;
        }

        @ApplicationModuleListener
        void onQueued(ConversationQueued event) {
            seen.add(event);
        }

        @ApplicationModuleListener
        void onReassigned(ConversationReassigned event) {
            seen.add(event);
        }

        @ApplicationModuleListener
        void onReleased(AssignmentReleased event) {
            seen.add(event);
        }

        /** Fails the first delivery of every event, as a consumer that crashed before finishing would. */
        @ApplicationModuleListener
        void onAssigned(ConversationAssigned event) {
            int delivery = assignedDeliveries.computeIfAbsent(event.conversationId(), id -> new AtomicInteger())
                    .incrementAndGet();
            if (delivery == 1) {
                throw new IllegalStateException("listener crashed before completing");
            }
            seen.add(event);
        }
    }

    @Autowired
    ChatAllocationService service;
    @Autowired
    ChatFixture fx;
    @Autowired
    JdbcClient jdbc;
    @Autowired
    IncompleteEventPublications incomplete;
    @Autowired
    TransactionTemplate transactions;
    @Autowired
    Listeners listeners;
    @Autowired
    org.springframework.context.ApplicationEventPublisher publisher;

    private <T> List<T> received(Class<T> type, long conversationId) {
        return listeners.seen.stream().filter(type::isInstance).map(type::cast).filter(e -> {
            try {
                return (long) e.getClass().getMethod("conversationId").invoke(e) == conversationId;
            } catch (ReflectiveOperationException ex) {
                throw new IllegalStateException(ex);
            }
        }).toList();
    }

    private int registryRows(long conversationId) {
        return jdbc.sql("SELECT count(*) FROM event_publication WHERE serializedevent LIKE :m")
                .param("m", "%\"conversationId\":" + conversationId + ",%").query(Integer.class).single();
    }

    @Test
    void releaseQueueAndReassignPublishTheirEventsAfterCommit() {
        long tenant = fx.tenant();
        long inbox = fx.inbox(tenant, null);
        long first = fx.onlineAgent(tenant, inbox);
        long second = fx.onlineAgent(tenant, inbox);
        fx.agentCapacity(tenant, first, null, 1);
        fx.agentCapacity(tenant, second, null, 1);
        long moving = fx.openConversation(tenant, inbox);
        service.allocate(tenant, moving);
        long other = fx.openConversation(tenant, inbox);
        service.allocate(tenant, other);
        long queued = fx.openConversation(tenant, inbox);
        service.allocate(tenant, queued);                                  // both full: queued
        fx.setConversationStatus(tenant, other, "CLOSED");
        service.release(tenant, other, ReleaseReason.CLOSED);
        service.reassign(tenant, moving, second, false);

        await().atMost(Duration.ofSeconds(10)).untilAsserted(() -> {
            assertThat(received(ConversationQueued.class, queued)).hasSize(1);
            assertThat(received(AssignmentReleased.class, other)).hasSize(1);
            assertThat(received(ConversationReassigned.class, moving)).hasSize(1);
        });
        AssignmentReleased released = received(AssignmentReleased.class, other).get(0);
        assertThat(released.reason()).isEqualTo("CLOSED");
        assertThat(released.tenantId()).isEqualTo(tenant);
        ConversationReassigned moved = received(ConversationReassigned.class, moving).get(0);
        assertThat(moved.fromAgentId()).isEqualTo(first);
        assertThat(moved.toAgentId()).isEqualTo(second);
    }

    @Test
    void aFailedListenerIsRedeliveredFromTheRegistry() {
        long tenant = fx.tenant();
        long inbox = fx.inbox(tenant, null);
        fx.onlineAgent(tenant, inbox);
        long conversation = fx.openConversation(tenant, inbox);

        service.allocate(tenant, conversation);

        await().atMost(Duration.ofSeconds(10)).untilAsserted(() ->
                assertThat(listeners.assignedDeliveries.get(conversation)).isNotNull().hasValue(1));
        assertThat(received(ConversationAssigned.class, conversation)).as("first delivery crashed").isEmpty();
        assertThat(registryRows(conversation)).as("the publication is kept, not lost").isGreaterThanOrEqualTo(1);

        // what Modulith does at start-up (republish-outstanding-events-on-restart): deliver the incomplete ones again
        incomplete.resubmitIncompletePublications(publication -> publication.getEvent() instanceof ConversationAssigned a
                && a.conversationId() == conversation);

        await().atMost(Duration.ofSeconds(10)).untilAsserted(() ->
                assertThat(received(ConversationAssigned.class, conversation)).hasSize(1));
        assertThat(listeners.assignedDeliveries.get(conversation)).hasValue(2);
        assertThat(jdbc.sql("SELECT count(*) FROM event_publication WHERE serializedevent LIKE :m "
                        + "AND completiondate IS NULL AND eventtype LIKE '%ConversationAssigned'")
                .param("m", "%\"conversationId\":" + conversation + ",%").query(Integer.class).single())
                .as("completed after the redelivery").isZero();
    }

    @Test
    void aRolledBackTransactionPublishesNothing() {
        long tenant = fx.tenant();
        long inbox = fx.inbox(tenant, null);
        fx.onlineAgent(tenant, inbox);
        long conversation = fx.openConversation(tenant, inbox);

        // a transaction that publishes and then rolls back (the engine's own transactions are shown by the reassign test)
        transactions.executeWithoutResult(status -> {
            publisher.publishEvent(new ConversationQueued(tenant, inbox, conversation, 1));
            status.setRollbackOnly();
        });

        assertThat(registryRows(conversation)).as("DUR-1: a rollback publishes nothing").isZero();
        assertThat(received(ConversationQueued.class, conversation)).isEmpty();
    }

    @Test
    void aReassignThatRollsBackPublishesNothing() {
        long tenant = fx.tenant();
        long inbox = fx.inbox(tenant, null);
        fx.onlineAgent(tenant, inbox);
        long full = fx.onlineAgent(tenant, inbox);
        fx.agentCapacity(tenant, full, null, 1);
        long moving = fx.openConversation(tenant, inbox);
        service.allocate(tenant, moving);
        service.allocate(tenant, fx.openConversation(tenant, inbox));          // fills 'full'

        assertThat(service.reassign(tenant, moving, full, false)).isInstanceOf(ReassignResult.TargetAtCapacity.class);

        assertThat(jdbc.sql("SELECT count(*) FROM event_publication WHERE eventtype LIKE '%ConversationReassigned' "
                        + "AND serializedevent LIKE :m").param("m", "%\"conversationId\":" + moving + ",%")
                .query(Integer.class).single()).isZero();
    }
}
