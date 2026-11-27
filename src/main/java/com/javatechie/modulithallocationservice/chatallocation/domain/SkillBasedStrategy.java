package com.javatechie.modulithallocationservice.chatallocation.domain;

import java.time.Instant;
import java.util.Comparator;
import java.util.List;

/**
 * FR-7: the agent with the highest summed proficiency in the skills the conversation needs goes first; ties follow
 * the BALANCED keys (utilization, least recently assigned, agent id). Every agent that reaches a strategy already holds
 * all required skills (the eligibility filter), so the score only separates specialists from generalists.
 */
public class SkillBasedStrategy implements AllocationStrategy {

    public static final String STRATEGY_ID = "SKILL_BASED";

    private static final Comparator<EligibleAgent> ORDER = Comparator
            .comparingInt(EligibleAgent::skillScore).reversed()
            .thenComparingDouble(EligibleAgent::utilization)
            .thenComparing(EligibleAgent::lastAssignedAt, Comparator.nullsFirst(Comparator.<Instant>naturalOrder()))
            .thenComparingLong(EligibleAgent::agentId);

    @Override
    public String id() {
        return STRATEGY_ID;
    }

    @Override
    public List<Candidate> rank(AllocationContext ctx, List<EligibleAgent> eligible) {
        return eligible.stream()
                .sorted(ORDER)
                .map(a -> new Candidate(a.agentId(), -a.skillScore(),
                        "skillScore=" + a.skillScore() + ",utilization=" + a.activeChatCount() + "/"
                                + a.effectiveCapacity()))
                .toList();
    }
}
