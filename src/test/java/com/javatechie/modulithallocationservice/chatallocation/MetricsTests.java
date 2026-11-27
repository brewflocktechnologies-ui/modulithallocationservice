package com.javatechie.modulithallocationservice.chatallocation;

import com.javatechie.modulithallocationservice.chatallocation.application.CounterReconciler;
import io.micrometer.core.instrument.Meter;
import io.micrometer.core.instrument.MeterRegistry;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.context.annotation.Import;

import java.util.List;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;

/** OBS-3 and the engine's real meters, in the full application context. Counters are checked as before / after deltas. */
@Import(ChatFixture.class)
class MetricsTests extends PostgresIntegrationTest {

    @Autowired
    MeterRegistry meters;
    @Autowired
    ChatAllocationService service;
    @Autowired
    CounterReconciler reconciler;
    @Autowired
    ChatFixture fx;

    private double counter(String name, String... tags) {
        return meters.find(name).tags(tags).counters().stream().mapToDouble(c -> c.count()).sum();
    }

    private long timerCount(String name, String... tags) {
        return meters.find(name).tags(tags).timers().stream().mapToLong(t -> t.count()).sum();
    }

    @AfterEach
    void cleanUp() {
        fx.clearSystemFlags();
    }

    @Test
    void takingTheConversationLockIsTimedForEveryOperation() {
        long tenant = fx.tenant();
        long inbox = fx.inbox(tenant, null);
        fx.onlineAgents(tenant, inbox, 2);
        long conversation = fx.openConversation(tenant, inbox);
        long allocate = timerCount("allocation.db.lock.wait", "operation", "allocate");
        long release = timerCount("allocation.db.lock.wait", "operation", "release");
        long reassign = timerCount("allocation.db.lock.wait", "operation", "reassign");
        long reopen = timerCount("allocation.db.lock.wait", "operation", "reopen");

        service.allocate(tenant, conversation);
        long other = fx.onlineAgent(tenant, inbox);
        service.reassign(tenant, conversation, other, false);
        service.release(tenant, conversation, ReleaseReason.MANUAL);
        service.reopen(tenant, conversation);

        assertThat(timerCount("allocation.db.lock.wait", "operation", "allocate")).isEqualTo(allocate + 1);
        assertThat(timerCount("allocation.db.lock.wait", "operation", "reassign")).isEqualTo(reassign + 1);
        assertThat(timerCount("allocation.db.lock.wait", "operation", "release")).isEqualTo(release + 1);
        assertThat(timerCount("allocation.db.lock.wait", "operation", "reopen")).isEqualTo(reopen + 1);
    }

    @Test
    void anAssignmentIsCountedTimedAndSampled() {
        long tenant = fx.tenant();
        long inbox = fx.inbox(tenant, null);
        fx.onlineAgent(tenant, inbox);
        long conversation = fx.openConversation(tenant, inbox);
        double requests = counter("allocation.requests", "operation", "allocate", "mode", "NEW");
        double successes = counter("allocation.success", "strategy", "BALANCED", "mode", "NEW", "source", "api");
        long timed = timerCount("allocation.duration", "operation", "allocate", "mode", "NEW", "result", "assigned");
        long transactions = timerCount("allocation.db.transaction.duration", "operation", "allocate");
        long samples = meters.find("allocation.agent.capacity.utilization").summaries().stream()
                .mapToLong(s -> s.count()).sum();

        service.allocate(tenant, conversation);

        assertThat(counter("allocation.requests", "operation", "allocate", "mode", "NEW")).isEqualTo(requests + 1);
        assertThat(counter("allocation.success", "strategy", "BALANCED", "mode", "NEW", "source", "api"))
                .isEqualTo(successes + 1);
        assertThat(timerCount("allocation.duration", "operation", "allocate", "mode", "NEW", "result", "assigned"))
                .isEqualTo(timed + 1);
        assertThat(timerCount("allocation.db.transaction.duration", "operation", "allocate")).isGreaterThan(transactions);
        assertThat(meters.find("allocation.agent.capacity.utilization").summaries().stream()
                .mapToLong(s -> s.count()).sum()).isEqualTo(samples + 1);
    }

    @Test
    void refusalsAreCountedByTheirSpecLabel() {
        long tenant = fx.tenant();
        long inbox = fx.inbox(tenant, null);
        long agent = fx.onlineAgent(tenant, inbox);
        fx.agentCapacity(tenant, agent, null, 1);
        long first = fx.openConversation(tenant, inbox);
        double again = counter("allocation.failed", "result", "already_assigned");
        double full = counter("allocation.failed", "result", "no_capacity");
        double invalid = counter("allocation.failed", "result", "invalid_conversation");
        double lostRace = counter("allocation.retry", "reason", "lost_race");

        service.allocate(tenant, first);
        service.allocate(tenant, first);                                       // already assigned
        service.allocate(tenant, fx.openConversation(tenant, inbox));          // the only agent is full
        service.allocate(tenant, Long.MAX_VALUE);                              // no such conversation

        assertThat(counter("allocation.failed", "result", "already_assigned")).isEqualTo(again + 1);
        assertThat(counter("allocation.failed", "result", "no_capacity")).isEqualTo(full + 1);
        assertThat(counter("allocation.failed", "result", "invalid_conversation")).isEqualTo(invalid + 1);
        assertThat(counter("allocation.retry", "reason", "lost_race")).isEqualTo(lostRace);
    }

    @Test
    void releaseAndReassignAreCountedWithTheirOwnOperation() {
        long tenant = fx.tenant();
        long inbox = fx.inbox(tenant, null);
        fx.onlineAgent(tenant, inbox);
        long second = fx.onlineAgent(tenant, inbox);
        long conversation = fx.openConversation(tenant, inbox);
        service.allocate(tenant, conversation);
        long released = timerCount("allocation.duration", "operation", "release", "result", "released");
        long reassigned = timerCount("allocation.duration", "operation", "reassign", "result", "reassigned");
        long notEligible = timerCount("allocation.duration", "operation", "reassign", "result", "agent_not_eligible");
        long outsider = fx.onlineAgent(tenant, fx.inbox(tenant, null));

        service.reassign(tenant, conversation, second, false);
        service.reassign(tenant, conversation, outsider, false);               // not a member of this inbox
        service.release(tenant, conversation, ReleaseReason.CLOSED);

        assertThat(timerCount("allocation.duration", "operation", "reassign", "result", "reassigned"))
                .isEqualTo(reassigned + 1);
        assertThat(timerCount("allocation.duration", "operation", "reassign", "result", "agent_not_eligible"))
                .isEqualTo(notEligible + 1);
        assertThat(timerCount("allocation.duration", "operation", "release", "result", "released"))
                .isEqualTo(released + 1);
    }

    @Test
    void engineDisabledRequestsCarryTheirModeLabel() {
        long tenant = fx.tenant();
        long inbox = fx.inbox(tenant, null);
        fx.onlineAgent(tenant, inbox);
        fx.setSystemFlag("engine.enabled", "false");
        double before = counter("allocation.requests", "operation", "allocate", "mode", "LEGACY");

        service.allocate(tenant, fx.openConversation(tenant, inbox));

        assertThat(counter("allocation.requests", "operation", "allocate", "mode", "LEGACY")).isEqualTo(before + 1);
        assertThat(counter("allocation.failed", "result", "engine_disabled")).isGreaterThanOrEqualTo(1);
    }

    @Test
    void anUnknownStrategyBumpsTheFallbackCounter() {
        long tenant = fx.tenant();
        long inbox = fx.inbox(tenant, null);
        fx.onlineAgent(tenant, inbox);
        fx.policy(tenant, "INBOX", inbox, null, "NO_SUCH_STRATEGY");
        double before = counter("allocation.strategy.fallback");

        service.allocate(tenant, fx.openConversation(tenant, inbox));

        assertThat(counter("allocation.strategy.fallback")).isEqualTo(before + 1);
    }

    @Test
    void healedDriftIsCounted() {
        long tenant = fx.tenant();
        long inbox = fx.inbox(tenant, null);
        long agent = fx.onlineAgent(tenant, inbox);
        fx.setCounter(tenant, agent, 4);
        double before = counter("allocation.counter.drift");

        reconciler.reconcile();

        assertThat(counter("allocation.counter.drift")).isGreaterThanOrEqualTo(before + 1);
    }

    @Test
    void theGaugesReadTheDatabase() {
        long tenant = fx.tenant();
        long inbox = fx.inbox(tenant, null);
        fx.onlineAgent(tenant, inbox);
        service.allocate(tenant, fx.openConversation(tenant, inbox));

        assertThat(meters.get("allocation.active.chats").gauge().value()).isGreaterThanOrEqualTo(0);
        assertThat(meters.get("allocation.queue.depth").gauge().value()).isGreaterThanOrEqualTo(0);
        assertThat(meters.get("allocation.feature.flag.mode").tag("mode", "NEW").gauge().value())
                .as("tenants resolving to NEW").isGreaterThanOrEqualTo(1);
        assertThat(meters.find("allocation.shadow.agreement.ratio").gauge()).isNotNull();
    }

    /** OBS-3: tenant, agent, conversation, idempotency and correlation ids must never become metric labels. */
    @Test
    void noMeterCarriesAnHighCardinalityLabel() {
        long tenant = fx.tenant();
        long inbox = fx.inbox(tenant, null);
        fx.onlineAgent(tenant, inbox);
        service.allocate(tenant, fx.openConversation(tenant, inbox));
        Set<String> forbidden = Set.of("tenant_id", "tenantId", "tenant", "agent_id", "agentId", "agent",
                "conversation_id", "conversationId", "conversation", "inbox", "inboxId", "idempotency_key",
                "idempotencyKey", "correlation_id", "correlationId", "decisionId");

        List<Meter> ours = meters.getMeters().stream().filter(m -> m.getId().getName().startsWith("allocation.")).toList();

        assertThat(ours).as("the engine registered meters").isNotEmpty();
        for (Meter meter : ours) {
            assertThat(meter.getId().getTags()).extracting(t -> t.getKey())
                    .as("tags of " + meter.getId().getName()).doesNotContainAnyElementsOf(forbidden);
        }
    }
}
