package com.javatechie.modulithallocationservice.chatallocation.domain;

import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;

/** FR-1 filters 6 and 7 and the strategies that depend on skills and weights (FR-7). */
class SkillStrategiesTest {

    private static final Instant NOW = Instant.parse("2026-11-07T10:00:00Z");
    private static final Duration MAX_AGE = Duration.ofSeconds(60);
    private static final AllocationContext CONTEXT = new AllocationContext(1, 1, 1, NOW);

    private static AgentSnapshot agent(long id, boolean excluded, Map<Long, Integer> skills) {
        return new AgentSnapshot(id, true, true, PresenceStatus.ONLINE, NOW, 0, 3, null, excluded, skills);
    }

    // ------------------------------------------------------------------ eligibility

    @Test
    void anAgentWithoutTheRequiredSkillIsRejectedAsSkillMismatch() {
        EligibilityChain.Result result = EligibilityChain.evaluate(
                List.of(agent(1, false, Map.of(7L, 3)), agent(2, false, Map.of()), agent(3, false, Map.of(7L, 1, 8L, 1))),
                NOW, MAX_AGE, false, Set.of(7L, 8L));

        assertThat(result.eligible()).extracting(EligibleAgent::agentId).containsExactly(3L);
        assertThat(result.rejections()).extracting(r -> r.agentId() + ":" + r.reason())
                .containsExactly("1:SKILL_MISMATCH", "2:SKILL_MISMATCH");
    }

    @Test
    void noRequiredSkillsMeansTheFilterDoesNotRun() {
        EligibilityChain.Result result = EligibilityChain.evaluate(List.of(agent(1, false, Map.of())), NOW, MAX_AGE, false);

        assertThat(result.eligible()).hasSize(1);
        assertThat(result.eligible().get(0).skillScore()).isZero();
    }

    @Test
    void theSkillScoreIsTheSumOfProficienciesInTheRequiredSkillsOnly() {
        EligibilityChain.Result result = EligibilityChain.evaluate(
                List.of(agent(1, false, Map.of(7L, 4, 8L, 6, 9L, 10))), NOW, MAX_AGE, false, Set.of(7L, 8L));

        assertThat(result.eligible().get(0).skillScore()).isEqualTo(10);
    }

    @Test
    void aRoutingExclusionRejectsTheAgentBeforeCapacityIsLookedAt() {
        AgentSnapshot full = new AgentSnapshot(1, true, true, PresenceStatus.ONLINE, NOW, 3, 3, null, true, Map.of());

        EligibilityChain.Result result = EligibilityChain.evaluate(List.of(full), NOW, MAX_AGE, false);

        assertThat(result.rejections()).extracting(Rejection::reason).containsExactly(RejectionReason.EXCLUDED_BY_RULE);
    }

    @Test
    void forceSkipsPresenceAndSkillsButNeverAnExclusionOrCapacity() {
        AgentSnapshot offlineNoSkill = new AgentSnapshot(1, true, true, PresenceStatus.OFFLINE, NOW, 0, 3, null);
        AgentSnapshot excluded = new AgentSnapshot(2, true, true, PresenceStatus.OFFLINE, NOW, 0, 3, null, true, Map.of());
        AgentSnapshot full = new AgentSnapshot(3, true, true, PresenceStatus.OFFLINE, NOW, 3, 3, null);

        EligibilityChain.Result result = EligibilityChain.evaluate(List.of(offlineNoSkill, excluded, full), NOW, MAX_AGE,
                true, Set.of(7L));

        assertThat(result.eligible()).extracting(EligibleAgent::agentId).containsExactly(1L);
        assertThat(result.rejections()).extracting(r -> r.agentId() + ":" + r.reason())
                .containsExactly("2:EXCLUDED_BY_RULE", "3:AT_CAPACITY");
    }

    // ------------------------------------------------------------------ SKILL_BASED

    @Test
    void skillBasedPutsTheStrongestSpecialistFirstAndBreaksTiesByUtilization() {
        List<EligibleAgent> eligible = List.of(
                new EligibleAgent(1, 0, 3, null, 4),
                new EligibleAgent(2, 2, 3, null, 9),
                new EligibleAgent(3, 0, 3, null, 9),
                new EligibleAgent(4, 1, 3, null, 9));

        List<Candidate> ranked = new SkillBasedStrategy().rank(CONTEXT, eligible);

        assertThat(ranked).extracting(Candidate::agentId).containsExactly(3L, 4L, 2L, 1L);
        assertThat(new SkillBasedStrategy().id()).isEqualTo("SKILL_BASED");
    }

    // ------------------------------------------------------------------ WEIGHTED_ROUND_ROBIN

    @Test
    void weightedRoundRobinServesNeverAssignedAgentsFirstThenByWaitTimesCapacity() {
        Instant tenSecondsAgo = NOW.minusSeconds(10);
        List<EligibleAgent> eligible = List.of(
                new EligibleAgent(1, 0, 3, tenSecondsAgo),      // 30
                new EligibleAgent(2, 0, 6, tenSecondsAgo),      // 60: twice the weight, so earlier
                new EligibleAgent(3, 0, 3, null),               // never assigned
                new EligibleAgent(4, 0, 3, NOW.minusSeconds(1)));  // 3

        List<Candidate> ranked = new WeightedRoundRobinStrategy().rank(CONTEXT, eligible);

        assertThat(ranked).extracting(Candidate::agentId).containsExactly(3L, 2L, 1L, 4L);
        assertThat(new WeightedRoundRobinStrategy().id()).isEqualTo("WEIGHTED_ROUND_ROBIN");
    }

    @Test
    void weightedRoundRobinGivesAHigherCapacityAgentMoreOfTheTurns() {
        // simulate 12 assignments: each time the first candidate is taken and "assigned" at the current second
        Map<Long, Instant> last = new java.util.HashMap<>();
        Map<Long, Integer> capacity = Map.of(1L, 6, 2L, 3);
        Map<Long, Integer> turns = new java.util.HashMap<>();
        Instant clock = NOW;
        for (int i = 0; i < 12; i++) {
            clock = clock.plusSeconds(1);
            AllocationContext ctx = new AllocationContext(1, 1, 1, clock);
            List<EligibleAgent> eligible = List.of(
                    new EligibleAgent(1, 0, capacity.get(1L), last.get(1L)),
                    new EligibleAgent(2, 0, capacity.get(2L), last.get(2L)));
            long chosen = new WeightedRoundRobinStrategy().rank(ctx, eligible).get(0).agentId();
            last.put(chosen, clock);
            turns.merge(chosen, 1, Integer::sum);
        }

        assertThat(turns.get(1L)).isGreaterThan(turns.get(2L));
    }
}
