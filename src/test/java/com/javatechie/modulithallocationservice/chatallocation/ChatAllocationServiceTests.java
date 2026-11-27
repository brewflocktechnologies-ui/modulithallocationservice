package com.javatechie.modulithallocationservice.chatallocation;

import com.javatechie.modulithallocationservice.chatallocation.domain.AgentSnapshot;
import com.javatechie.modulithallocationservice.chatallocation.domain.Rejection;
import com.javatechie.modulithallocationservice.chatallocation.domain.RejectionReason;
import com.javatechie.modulithallocationservice.chatallocation.persistence.AgentSnapshotRepository;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.simple.JdbcClient;

import java.time.Duration;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

@Import(ChatFixture.class)
class ChatAllocationServiceTests extends PostgresIntegrationTest {

    @Autowired
    ChatAllocationService service;
    @Autowired
    ChatFixture fx;
    @Autowired
    AgentSnapshotRepository snapshots;
    @Autowired
    JdbcClient jdbc;

    private AllocationResult.Assigned assigned(AllocationResult result) {
        assertThat(result).isInstanceOf(AllocationResult.Assigned.class);
        return (AllocationResult.Assigned) result;
    }

    private int capacityOf(long tenant, long inbox, long agent) {
        return snapshots.loadInboxMembers(tenant, inbox, 3, true).stream()
                .filter(s -> s.agentId() == agent).findFirst().map(AgentSnapshot::effectiveCapacity).orElseThrow();
    }

    private int assignmentRows(long tenant) {
        return jdbc.sql("SELECT count(*) FROM allocation_assignment WHERE tenant_id = :t")
                .param("t", tenant).query(Integer.class).single();
    }

    // ------------------------------------------------------------------ allocate

    @Test
    void allocationReservesWritesTheAssignmentAndTheAssigneeTogether() {
        long tenant = fx.tenant();
        long inbox = fx.inbox(tenant, null);
        long agent = fx.onlineAgent(tenant, inbox);
        long conversation = fx.openConversation(tenant, inbox);

        AllocationResult.Assigned result = assigned(service.allocate(tenant, conversation));

        assertThat(result.assignment().agentId()).isEqualTo(agent);
        assertThat(result.assignment().isActive()).isTrue();
        assertThat(result.assignment().strategy()).isEqualTo("BALANCED");
        assertThat(result.decision().strategyRequested()).isEqualTo("BALANCED");
        assertThat(result.decision().candidatesEvaluated()).isEqualTo(1);
        assertThat(fx.counter(tenant, agent)).isEqualTo(1);
        assertThat(fx.assignee(tenant, conversation)).isEqualTo(agent);
    }

    @Test
    void workIsSpreadAcrossAgentsByUtilization() {
        long tenant = fx.tenant();
        long inbox = fx.inbox(tenant, null);
        List<Long> agents = fx.onlineAgents(tenant, inbox, 3);

        List<Long> chosen = List.of(
                assigned(service.allocate(tenant, fx.openConversation(tenant, inbox))).assignment().agentId(),
                assigned(service.allocate(tenant, fx.openConversation(tenant, inbox))).assignment().agentId(),
                assigned(service.allocate(tenant, fx.openConversation(tenant, inbox))).assignment().agentId());

        assertThat(chosen).containsExactlyInAnyOrderElementsOf(agents);
    }

    @Test
    void everyRejectedAgentIsListedWithOneReason() {
        long tenant = fx.tenant();
        long inbox = fx.inbox(tenant, null);
        long inactive = fx.agent(tenant, false, true);
        long unauthorized = fx.agent(tenant, true, false);
        long offline = fx.agent(tenant, true, true);
        long away = fx.agent(tenant, true, true);
        long stale = fx.agent(tenant, true, true);
        long neverSeen = fx.agent(tenant, true, true);
        for (long a : List.of(inactive, unauthorized, offline, away, stale, neverSeen)) {
            fx.join(tenant, a, inbox);
        }
        fx.presence(tenant, inactive, "ONLINE", Duration.ZERO);
        fx.presence(tenant, unauthorized, "ONLINE", Duration.ZERO);
        fx.presence(tenant, offline, "OFFLINE", Duration.ZERO);
        fx.presence(tenant, away, "AWAY", Duration.ZERO);
        fx.presence(tenant, stale, "ONLINE", Duration.ofSeconds(90));
        long good = fx.onlineAgent(tenant, inbox);

        AllocationResult.Assigned result = assigned(service.allocate(tenant, fx.openConversation(tenant, inbox)));

        assertThat(result.assignment().agentId()).isEqualTo(good);
        assertThat(result.decision().rejections()).containsExactlyInAnyOrder(
                new Rejection(inactive, RejectionReason.AGENT_INACTIVE),
                new Rejection(unauthorized, RejectionReason.NOT_AUTHORIZED),
                new Rejection(offline, RejectionReason.OFFLINE),
                new Rejection(away, RejectionReason.AWAY),
                new Rejection(stale, RejectionReason.PRESENCE_STALE),
                new Rejection(neverSeen, RejectionReason.OFFLINE));
    }

    @Test
    void agentWhoGoesOfflineBetweenRequestsIsNotConsidered() {
        long tenant = fx.tenant();
        long inbox = fx.inbox(tenant, null);
        long first = fx.onlineAgent(tenant, inbox);
        long second = fx.onlineAgent(tenant, inbox);

        assertThat(assigned(service.allocate(tenant, fx.openConversation(tenant, inbox))).assignment().agentId())
                .isEqualTo(first);
        fx.presence(tenant, second, "OFFLINE", Duration.ZERO);

        // FR-2: presence is read at decision time, so 'second' (the better candidate) is skipped
        assertThat(assigned(service.allocate(tenant, fx.openConversation(tenant, inbox))).assignment().agentId())
                .isEqualTo(first);
        assertThat(fx.counter(tenant, second)).isZero();
    }

    @Test
    void inboxWithoutMembersHasNoEligibleAgent() {
        long tenant = fx.tenant();
        long inbox = fx.inbox(tenant, null);

        AllocationResult result = service.allocate(tenant, fx.openConversation(tenant, inbox));

        assertThat(result).isInstanceOf(AllocationResult.NoEligibleAgent.class);
        assertThat(assignmentRows(tenant)).isZero();
    }

    @Test
    void inboxWhereEveryoneIsOfflineHasNoEligibleAgent() {
        long tenant = fx.tenant();
        long inbox = fx.inbox(tenant, null);
        long agent = fx.onlineAgent(tenant, inbox);
        fx.presence(tenant, agent, "OFFLINE", Duration.ZERO);

        AllocationResult result = service.allocate(tenant, fx.openConversation(tenant, inbox));

        assertThat(result).isInstanceOf(AllocationResult.NoEligibleAgent.class);
        assertThat(((AllocationResult.NoEligibleAgent) result).decision().rejections())
                .containsExactly(new Rejection(agent, RejectionReason.OFFLINE));
    }

    @Test
    void defaultCapacityIsThreeAndTheFourthChatIsRefused() {
        long tenant = fx.tenant();
        long inbox = fx.inbox(tenant, null);
        long agent = fx.onlineAgent(tenant, inbox);
        for (int i = 0; i < 3; i++) {
            assigned(service.allocate(tenant, fx.openConversation(tenant, inbox)));
        }

        AllocationResult fourth = service.allocate(tenant, fx.openConversation(tenant, inbox));

        assertThat(fourth).isInstanceOf(AllocationResult.NoCapacity.class);
        assertThat(((AllocationResult.NoCapacity) fourth).decision().rejections())
                .containsExactly(new Rejection(agent, RejectionReason.AT_CAPACITY));
        assertThat(fx.counter(tenant, agent)).isEqualTo(3);
        assertThat(assignmentRows(tenant)).isEqualTo(3);
    }

    @Test
    void secondAllocationOfTheSameConversationReturnsTheExistingAssignment() {
        long tenant = fx.tenant();
        long inbox = fx.inbox(tenant, null);
        long agent = fx.onlineAgent(tenant, inbox);
        long conversation = fx.openConversation(tenant, inbox);
        AssignmentView first = assigned(service.allocate(tenant, conversation)).assignment();

        AllocationResult again = service.allocate(tenant, conversation);

        assertThat(again).isEqualTo(new AllocationResult.AlreadyAssigned(first));
        assertThat(fx.counter(tenant, agent)).isEqualTo(1);
        assertThat(assignmentRows(tenant)).isEqualTo(1);
    }

    @Test
    void unknownAndForeignConversationsAreNotFound() {
        long tenant = fx.tenant();
        long inbox = fx.inbox(tenant, null);
        fx.onlineAgent(tenant, inbox);
        long conversation = fx.openConversation(tenant, inbox);
        long otherTenant = fx.tenant();

        assertThat(service.allocate(tenant, Long.MAX_VALUE)).isInstanceOf(AllocationResult.ConversationNotFound.class);
        // INV-3 / SEC-1: another tenant's conversation id looks exactly like a missing one
        assertThat(service.allocate(otherTenant, conversation)).isInstanceOf(AllocationResult.ConversationNotFound.class);
        assertThat(assignmentRows(tenant)).isZero();
    }

    @Test
    void conversationsThatDoNotConsumeCapacityAreNotAllocatable() {
        long tenant = fx.tenant();
        long inbox = fx.inbox(tenant, null);
        fx.onlineAgent(tenant, inbox);

        for (String status : List.of("RESOLVED", "CLOSED", "SNOOZED")) {
            AllocationResult result = service.allocate(tenant, fx.conversation(tenant, inbox, status));
            assertThat(result).isEqualTo(new AllocationResult.NotAllocatable(status));
        }
        assertThat(assignmentRows(tenant)).isZero();
        for (String status : List.of("PENDING", "IN_PROGRESS")) {
            assigned(service.allocate(tenant, fx.conversation(tenant, inbox, status)));
        }
    }

    // ------------------------------------------------------------------ capacity (CAP-1, CAP-2)

    @Test
    void capacityPrecedenceIsMostSpecificWins() {
        long tenant = fx.tenant();
        long team = 77;
        long inbox = fx.inbox(tenant, team);
        long agent = fx.onlineAgent(tenant, inbox);

        assertThat(capacityOf(tenant, inbox, agent)).as("system default").isEqualTo(3);
        fx.policy(tenant, "TENANT", tenant, 5, null);
        assertThat(capacityOf(tenant, inbox, agent)).as("tenant policy").isEqualTo(5);
        fx.policy(tenant, "TEAM", team, 4, null);
        assertThat(capacityOf(tenant, inbox, agent)).as("team beats tenant").isEqualTo(4);
        fx.policy(tenant, "INBOX", inbox, 2, null);
        assertThat(capacityOf(tenant, inbox, agent)).as("inbox beats team").isEqualTo(2);
        fx.agentCapacity(tenant, agent, null, 6);
        assertThat(capacityOf(tenant, inbox, agent)).as("agent override beats inbox").isEqualTo(6);
        fx.agentCapacity(tenant, agent, inbox, 1);
        assertThat(capacityOf(tenant, inbox, agent)).as("agent+inbox override wins").isEqualTo(1);
    }

    @Test
    void aPolicyThatOnlySetsAStrategyDoesNotShadowALowerLevelCapacity() {
        long tenant = fx.tenant();
        long inbox = fx.inbox(tenant, null);
        long agent = fx.onlineAgent(tenant, inbox);
        fx.policy(tenant, "TENANT", tenant, 5, null);
        fx.policy(tenant, "INBOX", inbox, null, "BALANCED");

        assertThat(capacityOf(tenant, inbox, agent)).isEqualTo(5);
    }

    @Test
    void loweredCapacityNeverEvictsButBlocksNewWork() {
        long tenant = fx.tenant();
        long inbox = fx.inbox(tenant, null);
        long agent = fx.onlineAgent(tenant, inbox);
        for (int i = 0; i < 3; i++) {
            assigned(service.allocate(tenant, fx.openConversation(tenant, inbox)));
        }

        fx.policy(tenant, "INBOX", inbox, 2, null);

        // CAP-5: existing chats stay, the agent receives nothing until below the new limit
        assertThat(service.allocate(tenant, fx.openConversation(tenant, inbox)))
                .isInstanceOf(AllocationResult.NoCapacity.class);
        assertThat(fx.counter(tenant, agent)).isEqualTo(3);
        assertThat(fx.activeAssignments(tenant, agent)).isEqualTo(3);
    }

    @Test
    void raisedAgentOverrideAllowsMoreThanTheDefault() {
        long tenant = fx.tenant();
        long inbox = fx.inbox(tenant, null);
        long agent = fx.onlineAgent(tenant, inbox);
        fx.agentCapacity(tenant, agent, null, 5);

        for (int i = 0; i < 5; i++) {
            assigned(service.allocate(tenant, fx.openConversation(tenant, inbox)));
        }
        assertThat(service.allocate(tenant, fx.openConversation(tenant, inbox)))
                .isInstanceOf(AllocationResult.NoCapacity.class);
        assertThat(fx.counter(tenant, agent)).isEqualTo(5);
    }

    @Test
    void busyAgentInALowCapacityInboxIsSkippedOnlyThere() {
        long tenant = fx.tenant();
        long inboxX = fx.inbox(tenant, null);
        long inboxY = fx.inbox(tenant, null);
        long agent = fx.onlineAgent(tenant, inboxX);
        fx.join(tenant, agent, inboxY);
        fx.policy(tenant, "INBOX", inboxX, 2, null);
        fx.policy(tenant, "INBOX", inboxY, 4, null);
        assigned(service.allocate(tenant, fx.openConversation(tenant, inboxY)));
        assigned(service.allocate(tenant, fx.openConversation(tenant, inboxY)));

        // CAP-3: the counter is global (2 chats, both from Y), the limit is per inbox
        assertThat(service.allocate(tenant, fx.openConversation(tenant, inboxX)))
                .isInstanceOf(AllocationResult.NoCapacity.class);
        assigned(service.allocate(tenant, fx.openConversation(tenant, inboxY)));
        assertThat(fx.counter(tenant, agent)).isEqualTo(3);
    }

    // ------------------------------------------------------------------ strategy selection (FR-9)

    @Test
    void unknownConfiguredStrategyFallsBackToBalancedAndIsRecorded() {
        long tenant = fx.tenant();
        long inbox = fx.inbox(tenant, null);
        fx.onlineAgent(tenant, inbox);
        fx.policy(tenant, "TENANT", tenant, null, "TENANT_STRATEGY");
        fx.policy(tenant, "INBOX", inbox, null, "NO_SUCH_STRATEGY");

        AllocationResult.Assigned result = assigned(service.allocate(tenant, fx.openConversation(tenant, inbox)));

        assertThat(result.decision().strategyRequested()).as("inbox policy beats tenant policy")
                .isEqualTo("NO_SUCH_STRATEGY");
        assertThat(result.decision().strategyUsed()).isEqualTo("BALANCED");
        assertThat(result.assignment().strategy()).isEqualTo("BALANCED");
    }

    @Test
    void tenantStrategyAppliesWhenTheInboxHasNone() {
        long tenant = fx.tenant();
        long inbox = fx.inbox(tenant, null);
        fx.onlineAgent(tenant, inbox);
        fx.policy(tenant, "TENANT", tenant, null, "LEAST_LOADED");

        AllocationResult.Assigned result = assigned(service.allocate(tenant, fx.openConversation(tenant, inbox)));

        assertThat(result.decision().strategyRequested()).isEqualTo("LEAST_LOADED");
    }

    @Test
    void roundRobinPolicyRotatesThroughTheAgents() {
        long tenant = fx.tenant();
        long inbox = fx.inbox(tenant, null);
        List<Long> agents = fx.onlineAgents(tenant, inbox, 3);
        fx.policy(tenant, "INBOX", inbox, null, "ROUND_ROBIN");

        List<AllocationResult.Assigned> results = new java.util.ArrayList<>();
        for (int i = 0; i < 4; i++) {
            results.add(assigned(service.allocate(tenant, fx.openConversation(tenant, inbox))));
        }

        assertThat(results).extracting(r -> r.assignment().agentId())
                .containsExactly(agents.get(0), agents.get(1), agents.get(2), agents.get(0));
        assertThat(results).allSatisfy(r -> assertThat(r.decision().strategyUsed()).isEqualTo("ROUND_ROBIN"));
    }

    @Test
    void leastLoadedPolicyPicksTheAgentWithFewestChats() {
        long tenant = fx.tenant();
        long inbox = fx.inbox(tenant, null);
        List<Long> agents = fx.onlineAgents(tenant, inbox, 2);
        fx.agentCapacity(tenant, agents.get(0), null, 6);
        fx.policy(tenant, "TENANT", tenant, null, "LEAST_LOADED");

        AllocationResult.Assigned first = assigned(service.allocate(tenant, fx.openConversation(tenant, inbox)));
        AllocationResult.Assigned second = assigned(service.allocate(tenant, fx.openConversation(tenant, inbox)));

        assertThat(first.assignment().strategy()).isEqualTo("LEAST_LOADED");
        assertThat(first.assignment().agentId()).isEqualTo(agents.get(0));
        assertThat(second.assignment().agentId()).isEqualTo(agents.get(1));   // 0 chats beats 1 chat
    }

    // ------------------------------------------------------------------ release (INV-5)

    @Test
    void releaseReturnsCapacityExactlyOnce() {
        long tenant = fx.tenant();
        long inbox = fx.inbox(tenant, null);
        long agent = fx.onlineAgent(tenant, inbox);
        long conversation = fx.openConversation(tenant, inbox);
        assigned(service.allocate(tenant, conversation));

        ReleaseResult first = service.release(tenant, conversation, ReleaseReason.RESOLVED);
        ReleaseResult second = service.release(tenant, conversation, ReleaseReason.RESOLVED);

        assertThat(first).isInstanceOf(ReleaseResult.Released.class);
        AssignmentView released = ((ReleaseResult.Released) first).assignment();
        assertThat(released.status()).isEqualTo("RELEASED");
        assertThat(released.releaseReason()).isEqualTo("RESOLVED");
        assertThat(released.releasedAt()).isNotNull();
        assertThat(second).isEqualTo(new ReleaseResult.AlreadyReleased(released));
        assertThat(fx.counter(tenant, agent)).isZero();
        assertThat(fx.assignee(tenant, conversation)).isNull();
    }

    @Test
    void releasedCapacityCanBeUsedAgain() {
        long tenant = fx.tenant();
        long inbox = fx.inbox(tenant, null);
        long agent = fx.onlineAgent(tenant, inbox);
        fx.agentCapacity(tenant, agent, null, 1);
        long first = fx.openConversation(tenant, inbox);
        assigned(service.allocate(tenant, first));
        assertThat(service.allocate(tenant, fx.openConversation(tenant, inbox)))
                .isInstanceOf(AllocationResult.NoCapacity.class);

        service.release(tenant, first, ReleaseReason.CLOSED);

        assigned(service.allocate(tenant, fx.openConversation(tenant, inbox)));
        assertThat(fx.counter(tenant, agent)).isEqualTo(1);
    }

    @Test
    void releaseOfUnassignedOrUnknownConversations() {
        long tenant = fx.tenant();
        long inbox = fx.inbox(tenant, null);
        long conversation = fx.openConversation(tenant, inbox);

        assertThat(service.release(tenant, conversation, ReleaseReason.MANUAL))
                .isInstanceOf(ReleaseResult.NeverAssigned.class);
        assertThat(service.release(tenant, Long.MAX_VALUE, ReleaseReason.MANUAL))
                .isInstanceOf(ReleaseResult.ConversationNotFound.class);
        assertThat(service.release(fx.tenant(), conversation, ReleaseReason.MANUAL))
                .isInstanceOf(ReleaseResult.ConversationNotFound.class);
    }

    @Test
    void assignmentHistoryKeepsOneRowPerEpisodeWithExactlyOneActive() {
        long tenant = fx.tenant();
        long inbox = fx.inbox(tenant, null);
        long agentA = fx.onlineAgent(tenant, inbox);
        long agentB = fx.onlineAgent(tenant, inbox);
        long conversation = fx.openConversation(tenant, inbox);
        assigned(service.allocate(tenant, conversation));                             // episode 1 -> A
        service.reassign(tenant, conversation, agentB, false);                        // episode 2 -> B
        service.release(tenant, conversation, ReleaseReason.RESOLVED);                // episode 2 released
        assigned(service.allocate(tenant, conversation));                             // episode 3

        long rows = jdbc.sql("SELECT count(*) FROM allocation_assignment WHERE tenant_id = :t AND conversation_id = :c")
                .param("t", tenant).param("c", conversation).query(Long.class).single();
        assertThat(rows).isEqualTo(3);
        assertThat(fx.totalActiveAssignments(tenant)).isEqualTo(1);
        assertThat(fx.counter(tenant, agentA) + fx.counter(tenant, agentB)).isEqualTo(1);
    }

    // ------------------------------------------------------------------ reassign (INV-6)

    @Test
    void reassignMovesTheConversationAndTheCountersInBothIdOrders() {
        long tenant = fx.tenant();
        long inbox = fx.inbox(tenant, null);
        long low = fx.onlineAgent(tenant, inbox);
        long high = fx.onlineAgent(tenant, inbox);
        long conversation = fx.openConversation(tenant, inbox);
        assertThat(assigned(service.allocate(tenant, conversation)).assignment().agentId()).isEqualTo(low);

        ReassignResult up = service.reassign(tenant, conversation, high, false);   // lower id -> higher id

        assertThat(up).isInstanceOf(ReassignResult.Reassigned.class);
        ReassignResult.Reassigned moved = (ReassignResult.Reassigned) up;
        assertThat(moved.previous().releaseReason()).isEqualTo("REASSIGNED");
        assertThat(moved.current().agentId()).isEqualTo(high);
        assertThat(fx.counter(tenant, low)).isZero();
        assertThat(fx.counter(tenant, high)).isEqualTo(1);
        assertThat(fx.assignee(tenant, conversation)).isEqualTo(high);

        assertThat(service.reassign(tenant, conversation, low, false))              // higher id -> lower id
                .isInstanceOf(ReassignResult.Reassigned.class);
        assertThat(fx.counter(tenant, low)).isEqualTo(1);
        assertThat(fx.counter(tenant, high)).isZero();
        assertThat(fx.assignee(tenant, conversation)).isEqualTo(low);
        assertThat(fx.totalActiveAssignments(tenant)).isEqualTo(1);
    }

    @Test
    void reassignToTheCurrentOwnerChangesNothing() {
        long tenant = fx.tenant();
        long inbox = fx.inbox(tenant, null);
        long agent = fx.onlineAgent(tenant, inbox);
        long conversation = fx.openConversation(tenant, inbox);
        AssignmentView current = assigned(service.allocate(tenant, conversation)).assignment();

        assertThat(service.reassign(tenant, conversation, agent, false))
                .isEqualTo(new ReassignResult.Unchanged(current));
        assertThat(fx.counter(tenant, agent)).isEqualTo(1);
    }

    @Test
    void reassignToAFullAgentIsRefusedAndNothingChanges() {
        long tenant = fx.tenant();
        long inbox = fx.inbox(tenant, null);
        long source = fx.onlineAgent(tenant, inbox);
        long full = fx.onlineAgent(tenant, inbox);
        fx.agentCapacity(tenant, full, null, 1);
        long moving = fx.openConversation(tenant, inbox);
        assigned(service.allocate(tenant, moving));                       // -> source (lowest id)
        service.reassign(tenant, assigned(service.allocate(tenant, fx.openConversation(tenant, inbox)))
                .assignment().conversationId(), full, false);              // fill 'full' to its limit of 1

        ReassignResult result = service.reassign(tenant, moving, full, false);

        assertThat(result).isInstanceOf(ReassignResult.TargetAtCapacity.class);
        assertThat(fx.assignee(tenant, moving)).isEqualTo(source);
        assertThat(fx.counter(tenant, full)).isEqualTo(1);
    }

    @Test
    void reassignRejectsIneligibleTargetsUnlessForcedPastPresence() {
        long tenant = fx.tenant();
        long inbox = fx.inbox(tenant, null);
        long source = fx.onlineAgent(tenant, inbox);
        long offline = fx.onlineAgent(tenant, inbox);
        fx.presence(tenant, offline, "OFFLINE", Duration.ZERO);
        long inactive = fx.agent(tenant, false, true);
        fx.join(tenant, inactive, inbox);
        long outsider = fx.onlineAgent(tenant, fx.inbox(tenant, null)); // member of a different inbox
        long conversation = fx.openConversation(tenant, inbox);
        assigned(service.allocate(tenant, conversation));

        assertThat(service.reassign(tenant, conversation, offline, false))
                .isEqualTo(new ReassignResult.TargetNotEligible(RejectionReason.OFFLINE));
        assertThat(service.reassign(tenant, conversation, inactive, true))
                .isEqualTo(new ReassignResult.TargetNotEligible(RejectionReason.AGENT_INACTIVE));
        assertThat(service.reassign(tenant, conversation, outsider, true))
                .isEqualTo(new ReassignResult.TargetNotEligible(RejectionReason.NOT_MEMBER));
        assertThat(fx.assignee(tenant, conversation)).isEqualTo(source);

        // Q6: force skips presence only
        assertThat(service.reassign(tenant, conversation, offline, true))
                .isInstanceOf(ReassignResult.Reassigned.class);
        assertThat(fx.assignee(tenant, conversation)).isEqualTo(offline);
    }

    @Test
    void reassignLookupFailures() {
        long tenant = fx.tenant();
        long inbox = fx.inbox(tenant, null);
        long agent = fx.onlineAgent(tenant, inbox);
        long unassigned = fx.openConversation(tenant, inbox);
        long otherTenant = fx.tenant();
        long foreignAgent = fx.onlineAgent(otherTenant, fx.inbox(otherTenant, null));

        assertThat(service.reassign(tenant, Long.MAX_VALUE, agent, false))
                .isInstanceOf(ReassignResult.ConversationNotFound.class);
        assertThat(service.reassign(tenant, unassigned, agent, false))
                .isInstanceOf(ReassignResult.AssignmentNotActive.class);
        // INV-3: an agent id from another tenant does not exist for this caller
        assertThat(service.reassign(tenant, unassigned, foreignAgent, false))
                .isInstanceOf(ReassignResult.TargetNotFound.class);
        assertThat(jdbc.sql("SELECT count(*) FROM allocation_agent_state WHERE agent_id = :a")
                .param("a", foreignAgent).query(Integer.class).single()).isZero();
    }
}
