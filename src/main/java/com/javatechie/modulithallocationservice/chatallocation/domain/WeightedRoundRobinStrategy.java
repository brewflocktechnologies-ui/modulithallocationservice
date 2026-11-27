package com.javatechie.modulithallocationservice.chatallocation.domain;

import java.time.Duration;
import java.time.Instant;
import java.util.Comparator;
import java.util.List;

/**
 * FR-7: round robin where an agent's turn comes round faster the more capacity they have. The key is the time since
 * the agent was last assigned multiplied by their capacity (never-assigned agents first), highest first, so an agent
 * with capacity 6 is chosen about twice as often as one with capacity 3 while both have room. Like ROUND_ROBIN it
 * keeps no rotation pointer: the persisted {@code last_assigned_at} is the cursor, so every instance agrees.
 */
public class WeightedRoundRobinStrategy implements AllocationStrategy {

    public static final String STRATEGY_ID = "WEIGHTED_ROUND_ROBIN";

    @Override
    public String id() {
        return STRATEGY_ID;
    }

    @Override
    public List<Candidate> rank(AllocationContext ctx, List<EligibleAgent> eligible) {
        Comparator<EligibleAgent> order = Comparator
                .comparingDouble((EligibleAgent a) -> weightedWait(ctx.now(), a)).reversed()
                .thenComparingLong(EligibleAgent::agentId);
        return eligible.stream()
                .sorted(order)
                .map(a -> new Candidate(a.agentId(), -weightedWait(ctx.now(), a),
                        "weight=" + a.effectiveCapacity()))
                .toList();
    }

    private static double weightedWait(Instant now, EligibleAgent agent) {
        if (agent.lastAssignedAt() == null) {
            return Double.MAX_VALUE;   // never assigned: their turn has come
        }
        double seconds = Math.max(0, Duration.between(agent.lastAssignedAt(), now).toMillis()) / 1000.0;
        return seconds * agent.effectiveCapacity();
    }
}
