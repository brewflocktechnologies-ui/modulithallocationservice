package com.javatechie.modulithallocationservice.chatallocation;

import com.javatechie.modulithallocationservice.chatallocation.api.IdempotencyServiceProbe;
import com.javatechie.modulithallocationservice.chatallocation.application.CounterReconciler;
import com.javatechie.modulithallocationservice.chatallocation.persistence.IdempotencyRepository;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.simple.JdbcClient;

import java.time.Duration;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * The background jobs with scheduling switched on. The intervals are one hour, so nothing fires by itself during the
 * test and each job is invoked by hand through the same entry point the scheduler uses.
 */
@SpringBootTest(properties = {
        "allocation.scheduling.enabled=true",
        "allocation.reconcile.interval=PT1H",
        "allocation.queue.poll-interval=PT1H",
        "allocation.queue.enabled=true",
        "allocation.queue.dispatcher-enabled=true"})
@Import({ChatFixture.class, IdempotencyServiceProbe.class})
class SchedulingTests extends PostgresIntegrationTest {

    @Autowired
    CounterReconciler reconciler;
    @Autowired
    QueueDispatcher dispatcher;
    @Autowired
    IdempotencyServiceProbe idempotency;
    @Autowired
    IdempotencyRepository idempotencyRepository;
    @Autowired
    ChatAllocationService service;
    @Autowired
    ChatFixture fx;
    @Autowired
    JdbcClient jdbc;

    @Test
    void theReconcilerHealsDriftWhenScheduled() {
        long tenant = fx.tenant();
        long inbox = fx.inbox(tenant, null);
        long agent = fx.onlineAgent(tenant, inbox);
        fx.setCounter(tenant, agent, 4);

        reconciler.scheduledReconcile();

        assertThat(fx.counter(tenant, agent)).isZero();
    }

    @Test
    void theIdempotencyPurgeRunsWhenScheduled() {
        long tenant = fx.tenant();
        idempotencyRepository.tryBegin(tenant, "old", "ALLOCATE", "h".repeat(64), Duration.ofHours(1));
        jdbc.sql("UPDATE allocation_idempotency SET expires_at = now() - interval '1 second' "
                + "WHERE tenant_id = :t").param("t", tenant).update();

        idempotency.runScheduledPurge();

        assertThat(jdbc.sql("SELECT count(*) FROM allocation_idempotency WHERE tenant_id = :t")
                .param("t", tenant).query(Long.class).single()).isZero();
    }

    @Test
    void theQueuePollServesADueRowWhenScheduled() {
        long tenant = fx.tenant();
        long inbox = fx.inbox(tenant, null);
        long agent = fx.onlineAgent(tenant, inbox);
        fx.agentCapacity(tenant, agent, null, 1);
        long holder = fx.openConversation(tenant, inbox);
        service.allocate(tenant, holder);
        long waiting = fx.openConversation(tenant, inbox);
        service.allocate(tenant, waiting);                       // queued: the agent is full
        // free the slot behind the engine's back, so no wake-up is published and only the poll can notice
        jdbc.sql("UPDATE allocation_assignment SET status = 'RELEASED', released_at = now(), release_reason = 'MANUAL' "
                + "WHERE tenant_id = :t AND conversation_id = :c").param("t", tenant).param("c", holder).update();
        jdbc.sql("UPDATE allocation_agent_state SET active_chat_count = 0 WHERE tenant_id = :t AND agent_id = :a")
                .param("t", tenant).param("a", agent).update();
        jdbc.sql("UPDATE chat_conversation SET assignee_agent_id = NULL WHERE tenant_id = :t AND id = :c")
                .param("t", tenant).param("c", holder).update();

        dispatcher.poll();

        assertThat(fx.queueStatus(tenant, waiting)).isEqualTo("ASSIGNED");
        assertThat(fx.counter(tenant, agent)).isEqualTo(1);
    }
}
