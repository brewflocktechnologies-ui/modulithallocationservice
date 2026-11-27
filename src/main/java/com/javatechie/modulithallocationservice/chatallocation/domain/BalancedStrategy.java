package com.javatechie.modulithallocationservice.chatallocation.domain;

import java.time.Instant;
import java.util.Comparator;
import java.util.List;

/**
 * FR-5: utilization ascending, then least recently assigned (never-assigned first), then agent id.
 */
public class BalancedStrategy implements AllocationStrategy {

    public static final String STRATEGY_ID = "BALANCED";

    private static final Comparator<EligibleAgent> ORDER = Comparator
            .comparingDouble(EligibleAgent::utilization)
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
                .map(a -> new Candidate(a.agentId(), a.utilization(),
                        "utilization=" + a.activeChatCount() + "/" + a.effectiveCapacity()))
                .toList();
    }
}
