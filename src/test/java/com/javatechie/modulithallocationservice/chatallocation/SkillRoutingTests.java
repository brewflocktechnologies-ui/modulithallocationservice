package com.javatechie.modulithallocationservice.chatallocation;

import com.javatechie.modulithallocationservice.chatallocation.domain.Rejection;
import com.javatechie.modulithallocationservice.chatallocation.domain.RejectionReason;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.context.annotation.Import;

import java.time.Duration;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

/** FR-1 filters 6 and 7, SKILL_BASED, WEIGHTED_ROUND_ROBIN and the optional inputs of API-1, on PostgreSQL. */
@Import(ChatFixture.class)
class SkillRoutingTests extends PostgresIntegrationTest {

    @Autowired
    ChatAllocationService service;
    @Autowired
    ChatFixture fx;

    private static AllocationResult.Assigned assigned(AllocationResult result) {
        assertThat(result).isInstanceOf(AllocationResult.Assigned.class);
        return (AllocationResult.Assigned) result;
    }

    private static List<RejectionReason> reasons(List<Rejection> rejections) {
        return rejections.stream().map(Rejection::reason).toList();
    }

    // ------------------------------------------------------------------ skill filter

    @Test
    void whenSkillRoutingIsOnOnlyAnAgentWithTheSkillIsChosen() {
        long tenant = fx.tenant();
        long inbox = fx.inbox(tenant, null);
        long skilled = fx.onlineAgent(tenant, inbox);
        long other = fx.onlineAgent(tenant, inbox);
        long billing = fx.skill(tenant, "billing");
        fx.agentSkill(tenant, skilled, billing, 5);
        fx.skillRouting(tenant, "INBOX", inbox, true);
        long conversation = fx.openConversation(tenant, inbox);
        fx.conversationNeeds(tenant, conversation, billing);

        AllocationResult.Assigned result = assigned(service.allocate(tenant, conversation));

        assertThat(result.assignment().agentId()).isEqualTo(skilled);
        assertThat(reasons(result.decision().rejections())).containsExactly(RejectionReason.SKILL_MISMATCH);
        assertThat(result.decision().rejections().get(0).agentId()).isEqualTo(other);
    }

    @Test
    void whenNobodyHasTheSkillTheRequestIsRefusedWithEveryReason() {
        long tenant = fx.tenant();
        long inbox = fx.inbox(tenant, null);
        fx.onlineAgents(tenant, inbox, 2);
        long rare = fx.skill(tenant, "rare");
        fx.skillRouting(tenant, "INBOX", inbox, true);
        long conversation = fx.openConversation(tenant, inbox);
        fx.conversationNeeds(tenant, conversation, rare);

        AllocationResult result = service.allocate(tenant, conversation);

        assertThat(result).isInstanceOf(AllocationResult.NoEligibleAgent.class);
        assertThat(reasons(((AllocationResult.NoEligibleAgent) result).decision().rejections()))
                .containsExactly(RejectionReason.SKILL_MISMATCH, RejectionReason.SKILL_MISMATCH);
    }

    @Test
    void withSkillRoutingOffTheRequirementIsIgnored() {
        long tenant = fx.tenant();
        long inbox = fx.inbox(tenant, null);
        long agent = fx.onlineAgent(tenant, inbox);
        long rare = fx.skill(tenant, "rare");
        long conversation = fx.openConversation(tenant, inbox);
        fx.conversationNeeds(tenant, conversation, rare);

        assertThat(assigned(service.allocate(tenant, conversation)).assignment().agentId()).isEqualTo(agent);
    }

    @Test
    void theInboxSettingBeatsTheTenantSetting() {
        long tenant = fx.tenant();
        long inbox = fx.inbox(tenant, null);
        long agent = fx.onlineAgent(tenant, inbox);
        long rare = fx.skill(tenant, "rare");
        fx.skillRouting(tenant, "TENANT", tenant, true);
        fx.skillRouting(tenant, "INBOX", inbox, false);
        long conversation = fx.openConversation(tenant, inbox);
        fx.conversationNeeds(tenant, conversation, rare);

        assertThat(assigned(service.allocate(tenant, conversation)).assignment().agentId()).isEqualTo(agent);
    }

    @Test
    void skillBasedPrefersTheStrongerSpecialist() {
        long tenant = fx.tenant();
        long inbox = fx.inbox(tenant, null);
        long junior = fx.onlineAgent(tenant, inbox);
        long expert = fx.onlineAgent(tenant, inbox);
        long billing = fx.skill(tenant, "billing");
        fx.agentSkill(tenant, junior, billing, 2);
        fx.agentSkill(tenant, expert, billing, 9);
        fx.skillRouting(tenant, "TENANT", tenant, true);
        fx.policy(tenant, "INBOX", inbox, null, "SKILL_BASED");
        long conversation = fx.openConversation(tenant, inbox);
        fx.conversationNeeds(tenant, conversation, billing);

        AllocationResult.Assigned result = assigned(service.allocate(tenant, conversation));

        assertThat(result.assignment().agentId()).isEqualTo(expert);
        assertThat(result.decision().strategyUsed()).isEqualTo("SKILL_BASED");
    }

    @Test
    void previewShowsTheSkillRejection() {
        long tenant = fx.tenant();
        long inbox = fx.inbox(tenant, null);
        long skilled = fx.onlineAgent(tenant, inbox);
        long unskilled = fx.onlineAgent(tenant, inbox);
        long billing = fx.skill(tenant, "billing");
        fx.agentSkill(tenant, skilled, billing, 1);
        fx.skillRouting(tenant, "INBOX", inbox, true);
        long conversation = fx.openConversation(tenant, inbox);
        fx.conversationNeeds(tenant, conversation, billing);

        PreviewResult.Preview preview = (PreviewResult.Preview) service.preview(tenant, conversation);

        assertThat(preview.candidates()).extracting(c -> c.agentId()).containsExactly(skilled);
        assertThat(preview.rejections()).extracting(r -> r.agentId() + ":" + r.reason())
                .containsExactly(unskilled + ":SKILL_MISMATCH");
    }

    // ------------------------------------------------------------------ routing exclusion

    @Test
    void anExcludedAgentNeverReceivesTheInboxConversations() {
        long tenant = fx.tenant();
        long inbox = fx.inbox(tenant, null);
        long excluded = fx.onlineAgent(tenant, inbox);
        long allowed = fx.onlineAgent(tenant, inbox);
        fx.exclude(tenant, inbox, excluded);

        for (int i = 0; i < 3; i++) {
            AllocationResult.Assigned result = assigned(service.allocate(tenant, fx.openConversation(tenant, inbox)));
            assertThat(result.assignment().agentId()).isEqualTo(allowed);
            assertThat(reasons(result.decision().rejections())).contains(RejectionReason.EXCLUDED_BY_RULE);
            service.release(tenant, result.assignment().conversationId(), ReleaseReason.MANUAL);
        }
    }

    // ------------------------------------------------------------------ reassign (Q6)

    @Test
    void reassignChecksSkillsUnlessForced() {
        long tenant = fx.tenant();
        long inbox = fx.inbox(tenant, null);
        long skilled = fx.onlineAgent(tenant, inbox);
        long unskilled = fx.onlineAgent(tenant, inbox);
        long billing = fx.skill(tenant, "billing");
        fx.agentSkill(tenant, skilled, billing, 5);
        fx.skillRouting(tenant, "INBOX", inbox, true);
        long conversation = fx.openConversation(tenant, inbox);
        fx.conversationNeeds(tenant, conversation, billing);
        assigned(service.allocate(tenant, conversation));

        ReassignResult refused = service.reassign(tenant, conversation, unskilled, false);
        ReassignResult forced = service.reassign(tenant, conversation, unskilled, true);

        assertThat(refused).isInstanceOfSatisfying(ReassignResult.TargetNotEligible.class,
                r -> assertThat(r.reason()).isEqualTo(RejectionReason.SKILL_MISMATCH));
        assertThat(forced).isInstanceOf(ReassignResult.Reassigned.class);
    }

    // ------------------------------------------------------------------ optional inputs of API-1

    @Test
    void aStrategyOverrideIsUsedAndRecorded() {
        long tenant = fx.tenant();
        long inbox = fx.inbox(tenant, null);
        fx.onlineAgents(tenant, inbox, 2);

        AllocationResult.Assigned result = assigned(service.allocate(tenant, fx.openConversation(tenant, inbox),
                new AllocateOptions("WEIGHTED_ROUND_ROBIN", 0, null)));

        assertThat(result.decision().strategyRequested()).isEqualTo("WEIGHTED_ROUND_ROBIN");
        assertThat(result.decision().strategyUsed()).isEqualTo("WEIGHTED_ROUND_ROBIN");
    }

    @Test
    void aPreferredAgentIsTriedFirst() {
        long tenant = fx.tenant();
        long inbox = fx.inbox(tenant, null);
        long first = fx.onlineAgent(tenant, inbox);
        long second = fx.onlineAgent(tenant, inbox);

        AllocationResult.Assigned withoutPreference = assigned(service.allocate(tenant, fx.openConversation(tenant, inbox)));
        AllocationResult.Assigned withPreference = assigned(service.allocate(tenant, fx.openConversation(tenant, inbox),
                new AllocateOptions(null, 0, first)));

        assertThat(withoutPreference.assignment().agentId()).isEqualTo(first);   // BALANCED: lowest id when equal
        // the preferred agent now has one chat, the other none: without the preference BALANCED would pick the other
        assertThat(withPreference.assignment().agentId()).isEqualTo(first);
        assertThat(second).isNotEqualTo(first);
    }

    @Test
    void aPreferredAgentWhoCannotTakeItIsSkipped() {
        long tenant = fx.tenant();
        long inbox = fx.inbox(tenant, null);
        long available = fx.onlineAgent(tenant, inbox);
        long offline = fx.onlineAgent(tenant, inbox);
        fx.presence(tenant, offline, "OFFLINE", Duration.ZERO);

        AllocationResult.Assigned result = assigned(service.allocate(tenant, fx.openConversation(tenant, inbox),
                new AllocateOptions(null, 0, offline)));

        assertThat(result.assignment().agentId()).isEqualTo(available);
    }
}
