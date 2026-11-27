package com.javatechie.modulithallocationservice.chatallocation;

import com.javatechie.modulithallocationservice.chatallocation.domain.Rejection;
import com.javatechie.modulithallocationservice.chatallocation.domain.RejectionReason;
import com.javatechie.modulithallocationservice.chatallocation.api.CorrelationIdFilter;
import com.javatechie.modulithallocationservice.chatallocation.persistence.AgentStateRepository;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.context.annotation.Import;
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean;
import org.springframework.test.web.servlet.MvcResult;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.web.context.WebApplicationContext;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.Mockito.doCallRealMethod;
import static org.mockito.Mockito.doReturn;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;

/**
 * Forces the "another request took the last slot" branch deterministically: the reservation reports
 * zero rows exactly as the conditional UPDATE would after losing a race (FR-8, INV-6).
 */
@Import(ChatFixture.class)
class ChatAllocationRaceTests extends PostgresIntegrationTest {

    @Autowired
    ChatAllocationService service;
    @Autowired
    ChatFixture fx;
    @Autowired
    WebApplicationContext context;
    @Autowired
    CorrelationIdFilter correlationFilter;
    @MockitoSpyBean
    AgentStateRepository states;

    @Test
    void losingTheFirstReservationFallsThroughToTheNextCandidate() {
        long tenant = fx.tenant();
        long inbox = fx.inbox(tenant, null);
        List<Long> agents = fx.onlineAgents(tenant, inbox, 2);
        long conversation = fx.openConversation(tenant, inbox);
        doReturn(false).doCallRealMethod().when(states).reserve(anyLong(), anyLong(), anyInt());

        AllocationResult result = service.allocate(tenant, conversation);

        assertThat(result).isInstanceOf(AllocationResult.Assigned.class);
        AllocationResult.Assigned assigned = (AllocationResult.Assigned) result;
        assertThat(assigned.assignment().agentId()).isEqualTo(agents.get(1));
        assertThat(assigned.decision().rejections())
                .containsExactly(new Rejection(agents.get(0), RejectionReason.LOST_RACE));
        assertThat(fx.counter(tenant, agents.get(0))).isZero();
        assertThat(fx.counter(tenant, agents.get(1))).isEqualTo(1);
    }

    @Test
    void candidateAttemptsAreBounded() {
        long tenant = fx.tenant();
        long inbox = fx.inbox(tenant, null);
        List<Long> agents = fx.onlineAgents(tenant, inbox, 4);
        doReturn(false).when(states).reserve(anyLong(), anyLong(), anyInt());

        AllocationResult result = service.allocate(tenant, fx.openConversation(tenant, inbox));

        assertThat(result).isInstanceOf(AllocationResult.NoCapacity.class);
        DecisionTrace trace = ((AllocationResult.NoCapacity) result).decision();
        assertThat(trace.candidatesEvaluated()).isEqualTo(4);
        assertThat(trace.rejections()).containsExactly(              // only 3 attempts (default), 4th untouched
                new Rejection(agents.get(0), RejectionReason.LOST_RACE),
                new Rejection(agents.get(1), RejectionReason.LOST_RACE),
                new Rejection(agents.get(2), RejectionReason.LOST_RACE));
        assertThat(fx.totalActiveAssignments(tenant)).isZero();      // a failed attempt leaves no trace
    }

    @Test
    void reassignThatLosesTheRaceRollsBackWhicheverCounterWasTouchedFirst() {
        long tenant = fx.tenant();
        long inbox = fx.inbox(tenant, null);
        long low = fx.onlineAgent(tenant, inbox);
        long high = fx.onlineAgent(tenant, inbox);
        long conversation = fx.openConversation(tenant, inbox);
        service.allocate(tenant, conversation);                                  // -> low
        doReturn(false).when(states).reserve(anyLong(), anyLong(), anyInt());

        // low -> high decrements 'low' first, then loses the reservation: everything must roll back
        assertThat(service.reassign(tenant, conversation, high, false))
                .isInstanceOf(ReassignResult.TargetAtCapacity.class);
        assertThat(fx.counter(tenant, low)).isEqualTo(1);
        assertThat(fx.counter(tenant, high)).isZero();
        assertThat(fx.assignee(tenant, conversation)).isEqualTo(low);
        assertThat(fx.activeAssignments(tenant, low)).isEqualTo(1);

        // move it to 'high' for real, then high -> low reserves first and loses
        doCallRealMethod().when(states).reserve(anyLong(), anyLong(), anyInt());
        service.reassign(tenant, conversation, high, false);
        doReturn(false).when(states).reserve(anyLong(), anyLong(), anyInt());

        assertThat(service.reassign(tenant, conversation, low, false))
                .isInstanceOf(ReassignResult.TargetAtCapacity.class);
        assertThat(fx.counter(tenant, high)).isEqualTo(1);
        assertThat(fx.counter(tenant, low)).isZero();
        assertThat(fx.assignee(tenant, conversation)).isEqualTo(high);
        assertThat(fx.totalActiveAssignments(tenant)).isEqualTo(1);
    }

    @Test
    void apiExplainsALostRaceDifferentlyFromAFullInbox() throws Exception {
        long tenant = fx.tenant();
        long inbox = fx.inbox(tenant, null);
        fx.onlineAgents(tenant, inbox, 2);
        long conversation = fx.openConversation(tenant, inbox);
        doReturn(false).when(states).reserve(anyLong(), anyLong(), anyInt());

        MvcResult result = MockMvcBuilders.webAppContextSetup(context).addFilters(correlationFilter).build()
                .perform(post("/api/v1/conversations/" + conversation + "/assignment")
                        .header("X-Tenant-Id", tenant).header("Idempotency-Key", java.util.UUID.randomUUID().toString()))
                .andReturn();

        assertThat(result.getResponse().getStatus()).isEqualTo(409);
        assertThat(result.getResponse().getContentAsString())
                .contains("urn:chatallocation:problem:no-capacity", "Concurrent requests took the free slots first",
                        "LOST_RACE");
    }
}
