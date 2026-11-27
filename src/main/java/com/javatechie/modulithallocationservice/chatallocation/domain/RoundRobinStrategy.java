package com.javatechie.modulithallocationservice.chatallocation.domain;

import java.time.Instant;
import java.util.Comparator;
import java.util.List;
import java.util.stream.IntStream;

/**
 * FR-6: the capacity-filtered agent who was assigned longest ago goes next (never-assigned first, then
 * agent id). The cursor is the persisted {@code last_assigned_at}, so no rotation pointer exists and
 * every instance reaches the same answer.
 */
public class RoundRobinStrategy implements AllocationStrategy {

    public static final String STRATEGY_ID = "ROUND_ROBIN";

    private static final Comparator<EligibleAgent> ORDER = Comparator
            .comparing(EligibleAgent::lastAssignedAt, Comparator.nullsFirst(Comparator.<Instant>naturalOrder()))
            .thenComparingLong(EligibleAgent::agentId);

    @Override
    public String id() {
        return STRATEGY_ID;
    }

    @Override
    public List<Candidate> rank(AllocationContext ctx, List<EligibleAgent> eligible) {
        List<EligibleAgent> sorted = eligible.stream().sorted(ORDER).toList();
        return IntStream.range(0, sorted.size())
                .mapToObj(i -> new Candidate(sorted.get(i).agentId(), i, "turn=" + (i + 1)))
                .toList();
    }
}
