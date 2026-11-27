package com.javatechie.modulithallocationservice.chatallocation;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;

import static org.assertj.core.api.Assertions.assertThat;

/** allocation.agent-capacity.enabled=false makes the engine ignore per-agent overrides (CAP-2 steps 1 and 2). */
@SpringBootTest(properties = {
        "allocation.scheduling.enabled=false",
        "allocation.queue.enabled=false",
        "allocation.queue.dispatcher-enabled=false",
        "allocation.engine.cache-ttl=0s",
        "allocation.agent-capacity.enabled=false"})
@Import(ChatFixture.class)
class AgentCapacityFlagTests extends PostgresIntegrationTest {

    @Autowired
    ChatAllocationService service;
    @Autowired
    ChatFixture fx;

    @Test
    void overridesAreIgnoredButPoliciesStillApply() {
        long tenant = fx.tenant();
        long inbox = fx.inbox(tenant, null);
        long agent = fx.onlineAgent(tenant, inbox);
        fx.agentCapacity(tenant, agent, null, 6);          // would allow 6 chats if overrides were honoured
        fx.policy(tenant, "INBOX", inbox, 2, null);

        for (int i = 0; i < 2; i++) {
            assertThat(service.allocate(tenant, fx.openConversation(tenant, inbox)))
                    .isInstanceOf(AllocationResult.Assigned.class);
        }

        assertThat(service.allocate(tenant, fx.openConversation(tenant, inbox)))
                .as("the inbox policy of 2 applies, not the override of 6").isInstanceOf(AllocationResult.NoCapacity.class);
        assertThat(service.capacity(tenant, agent).orElseThrow().inboxes().get(0).effectiveCapacity()).isEqualTo(2);
    }
}
