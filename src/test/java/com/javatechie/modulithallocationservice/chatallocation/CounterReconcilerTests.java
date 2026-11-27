package com.javatechie.modulithallocationservice.chatallocation;

import com.javatechie.modulithallocationservice.chatallocation.application.CounterReconciler;
import com.javatechie.modulithallocationservice.chatallocation.persistence.ReconciliationRepository;
import com.javatechie.modulithallocationservice.chatallocation.persistence.ReconciliationRepository.AgentKey;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.context.annotation.Import;

import static org.assertj.core.api.Assertions.assertThat;

/** INV-9: counters are proven equal to the number of ACTIVE rows, and drift is healed. */
@Import(ChatFixture.class)
class CounterReconcilerTests extends PostgresIntegrationTest {

    @Autowired
    CounterReconciler reconciler;
    @Autowired
    ReconciliationRepository repository;
    @Autowired
    ChatAllocationService service;
    @Autowired
    ChatFixture fx;

    @Test
    void injectedDriftIsHealedAndCleanStateIsLeftAlone() {
        long tenant = fx.tenant();
        long inbox = fx.inbox(tenant, null);
        long agent = fx.onlineAgent(tenant, inbox);
        service.allocate(tenant, fx.openConversation(tenant, inbox));
        service.allocate(tenant, fx.openConversation(tenant, inbox));
        fx.setCounter(tenant, agent, 5);                        // 2 ACTIVE rows, counter says 5

        assertThat(repository.findSuspects()).contains(new AgentKey(tenant, agent));
        assertThat(reconciler.reconcile()).isGreaterThanOrEqualTo(1);

        assertThat(fx.counter(tenant, agent)).isEqualTo(2);
        assertThat(repository.findSuspects()).doesNotContain(new AgentKey(tenant, agent));
    }

    @Test
    void counterBelowTheActiveRowsIsRaisedToo() {
        long tenant = fx.tenant();
        long inbox = fx.inbox(tenant, null);
        long agent = fx.onlineAgent(tenant, inbox);
        service.allocate(tenant, fx.openConversation(tenant, inbox));
        fx.setCounter(tenant, agent, 0);

        reconciler.reconcile();

        assertThat(fx.counter(tenant, agent)).isEqualTo(1);
    }

    @Test
    void aHealthyAgentIsNotCorrectedWhenReCheckedUnderLock() {
        long tenant = fx.tenant();
        long inbox = fx.inbox(tenant, null);
        long agent = fx.onlineAgent(tenant, inbox);
        service.allocate(tenant, fx.openConversation(tenant, inbox));

        // a false positive from the unlocked scan must change nothing
        assertThat(repository.correctUnderLock(new AgentKey(tenant, agent))).isEmpty();
        assertThat(fx.counter(tenant, agent)).isEqualTo(1);
    }

    @Test
    void scheduledEntryPointDoesNothingWhileSchedulingIsDisabled() {
        long tenant = fx.tenant();
        long inbox = fx.inbox(tenant, null);
        long agent = fx.onlineAgent(tenant, inbox);
        fx.setCounter(tenant, agent, 4);

        reconciler.scheduledReconcile();      // allocation.scheduling.enabled=false in this context

        assertThat(fx.counter(tenant, agent)).isEqualTo(4);
    }
}
