package com.javatechie.modulithallocationservice.chatallocation;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;

import java.time.Duration;

import static org.assertj.core.api.Assertions.assertThat;

/** Queue ordering: allocation.queue.order=LONGEST_WAITING and the per-request priority of API-1. */
@SpringBootTest(properties = {
        "allocation.scheduling.enabled=false",
        "allocation.queue.enabled=true",
        "allocation.queue.dispatcher-enabled=false",
        "allocation.queue.depth-cache-ttl=0s",
        "allocation.queue.order=LONGEST_WAITING",
        "allocation.queue.position-cap=3",
        "allocation.rate-limit.enabled=false",
        "allocation.engine.cache-ttl=0s"})
@Import(ChatFixture.class)
class QueueOrderTests extends PostgresIntegrationTest {

    @Autowired
    ChatAllocationService service;
    @Autowired
    ChatFixture fx;
    @Autowired
    org.springframework.web.context.WebApplicationContext context;
    @Autowired
    com.javatechie.modulithallocationservice.chatallocation.api.CorrelationIdFilter correlationFilter;

    private record Full(long tenant, long inbox) {
    }

    /** An inbox whose only agent is full, so every further request queues. */
    private Full fullInbox() {
        long tenant = fx.tenant();
        long inbox = fx.inbox(tenant, null);
        long agent = fx.onlineAgent(tenant, inbox);
        fx.agentCapacity(tenant, agent, null, 1);
        assertThat(service.allocate(tenant, fx.openConversation(tenant, inbox))).isInstanceOf(AllocationResult.Assigned.class);
        return new Full(tenant, inbox);
    }

    private int position(Full f, long conversation) {
        return ((StatusResult.Status) service.status(f.tenant(), conversation)).queue().position();
    }

    @Test
    void theConversationWhoseCustomerHasWaitedLongestIsServedFirst() {
        Full f = fullInbox();
        long startedEarlyButWroteRecently = fx.openConversation(f.tenant(), f.inbox());
        fx.conversationTimes(f.tenant(), startedEarlyButWroteRecently, Duration.ofDays(3), Duration.ofMinutes(1));
        long startedLaterButWaitedLonger = fx.openConversation(f.tenant(), f.inbox());
        fx.conversationTimes(f.tenant(), startedLaterButWaitedLonger, Duration.ofHours(2), Duration.ofHours(1));

        service.allocate(f.tenant(), startedEarlyButWroteRecently);
        service.allocate(f.tenant(), startedLaterButWaitedLonger);

        assertThat(position(f, startedLaterButWaitedLonger)).isEqualTo(1);
        assertThat(position(f, startedEarlyButWroteRecently)).isEqualTo(2);
    }

    @Test
    void aConversationWithoutAMessageTimeFallsBackToItsAge() {
        Full f = fullInbox();
        long young = fx.openConversation(f.tenant(), f.inbox());
        long old = fx.openConversation(f.tenant(), f.inbox());
        fx.conversationTimes(f.tenant(), old, Duration.ofHours(5), Duration.ofHours(5));

        service.allocate(f.tenant(), young);
        service.allocate(f.tenant(), old);

        assertThat(position(f, old)).isEqualTo(1);
    }

    @Test
    void aHigherPriorityRequestJumpsTheQueue() {
        Full f = fullInbox();
        long ordinary = fx.openConversation(f.tenant(), f.inbox());
        long urgent = fx.openConversation(f.tenant(), f.inbox());
        service.allocate(f.tenant(), ordinary);

        service.allocate(f.tenant(), urgent, new AllocateOptions(null, 5, null));

        assertThat(position(f, urgent)).isEqualTo(1);
        assertThat(position(f, ordinary)).isEqualTo(2);
    }

    @Test
    void thePlaceInLineIsExactBelowTheCapAndSaysTheCapBeyondIt() {
        Full f = fullInbox();
        java.util.List<Long> queued = new java.util.ArrayList<>();
        for (int i = 0; i < 5; i++) {
            long conversation = fx.openConversation(f.tenant(), f.inbox());
            fx.conversationTimes(f.tenant(), conversation, Duration.ofHours(10 - i), Duration.ofHours(10 - i));
            service.allocate(f.tenant(), conversation);
            queued.add(conversation);
        }

        assertThat(queued.stream().map(c -> position(f, c)).toList()).containsExactly(1, 2, 3, 3, 3);
    }

    @Test
    void theApiTellsThatAPlaceAtTheCapIsALowerBound() throws Exception {
        Full f = fullInbox();
        long last = 0;
        for (int i = 0; i < 4; i++) {
            last = fx.openConversation(f.tenant(), f.inbox());
            fx.conversationTimes(f.tenant(), last, Duration.ofHours(10 - i), Duration.ofHours(10 - i));
            service.allocate(f.tenant(), last);
        }
        var mvc = org.springframework.test.web.servlet.setup.MockMvcBuilders.webAppContextSetup(context)
                .addFilters(correlationFilter).build();

        String status = mvc.perform(org.springframework.test.web.servlet.request.MockMvcRequestBuilders
                        .get("/api/v1/conversations/" + last + "/assignment").header("X-Tenant-Id", f.tenant()))
                .andReturn().getResponse().getContentAsString();

        assertThat(status).contains("\"position\":3").contains("\"positionIsLowerBound\":true");
    }
}
