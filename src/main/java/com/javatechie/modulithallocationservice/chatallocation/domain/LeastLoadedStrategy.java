package com.javatechie.modulithallocationservice.chatallocation.domain;

import java.time.Instant;
import java.util.Comparator;
import java.util.List;

/** FR-7: fewest active chats first, ignoring capacity size; ties by least recently assigned, then agent id. */
public class LeastLoadedStrategy implements AllocationStrategy {

    public static final String STRATEGY_ID = "LEAST_LOADED";

    private static final Comparator<EligibleAgent> ORDER = Comparator
            .comparingInt(EligibleAgent::activeChatCount)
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
                .map(a -> new Candidate(a.agentId(), a.activeChatCount(), "activeChats=" + a.activeChatCount()))
                .toList();
    }
}
