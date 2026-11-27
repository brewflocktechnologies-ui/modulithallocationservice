package com.javatechie.modulithallocationservice.chatallocation.domain;

import org.junit.jupiter.api.Test;

import java.time.Instant;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Random;

import static org.assertj.core.api.Assertions.assertThat;

/** FR-6/FR-7 ranking functions, plain JUnit with no Spring. */
class OtherStrategiesTest {

    private static final AllocationContext CTX = new AllocationContext(1, 1, 1, Instant.parse("2026-11-07T00:00:00Z"));
    private static final Instant T0 = Instant.parse("2026-11-07T00:00:00Z");

    private final RoundRobinStrategy roundRobin = new RoundRobinStrategy();
    private final LeastLoadedStrategy leastLoaded = new LeastLoadedStrategy();

    private static EligibleAgent agent(long id, int active, int capacity, Instant lastAssigned) {
        return new EligibleAgent(id, active, capacity, lastAssigned);
    }

    private static List<Long> ids(List<Candidate> ranked) {
        return ranked.stream().map(Candidate::agentId).toList();
    }

    @Test
    void idsAreStable() {
        assertThat(roundRobin.id()).isEqualTo("ROUND_ROBIN");
        assertThat(leastLoaded.id()).isEqualTo("LEAST_LOADED");
    }

    @Test
    void roundRobinGivesTheTurnToTheLeastRecentlyAssignedAgent() {
        List<EligibleAgent> input = List.of(
                agent(1, 0, 3, T0.plusSeconds(30)),
                agent(2, 2, 3, T0),
                agent(3, 1, 3, T0.plusSeconds(10)));

        List<Candidate> ranked = roundRobin.rank(CTX, input);

        assertThat(ids(ranked)).containsExactly(2L, 3L, 1L);   // load is irrelevant, only turn order
        assertThat(ranked.get(0).rankReason()).isEqualTo("turn=1");
        assertThat(ranked.get(2).score()).isEqualTo(2.0);
    }

    @Test
    void roundRobinPutsNeverAssignedAgentsFirstThenBreaksTiesById() {
        List<EligibleAgent> input = List.of(
                agent(9, 0, 3, T0), agent(5, 0, 3, null), agent(2, 0, 3, null));

        assertThat(ids(roundRobin.rank(CTX, input))).containsExactly(2L, 5L, 9L);
    }

    @Test
    void roundRobinRotatesOverThreeAgents() {
        // A, B, C then A again, as each assignment moves the agent to the back of the line
        List<EligibleAgent> pool = new ArrayList<>(List.of(
                agent(1, 0, 3, T0), agent(2, 0, 3, T0.plusSeconds(1)), agent(3, 0, 3, T0.plusSeconds(2))));
        List<Long> served = new ArrayList<>();
        for (int turn = 0; turn < 4; turn++) {
            long next = roundRobin.rank(CTX, pool).get(0).agentId();
            served.add(next);
            Instant now = T0.plusSeconds(10L + served.size());
            pool.replaceAll(a -> a.agentId() == next ? agent(next, 0, 3, now) : a);
        }
        assertThat(served).containsExactly(1L, 2L, 3L, 1L);
    }

    @Test
    void leastLoadedIgnoresCapacitySizeAndCountsChats() {
        // A holds 2 of 6 and B holds 1 of 2: BALANCED would pick A, LEAST_LOADED picks B
        List<Candidate> ranked = leastLoaded.rank(CTX, List.of(agent(1, 2, 6, null), agent(2, 1, 2, null)));

        assertThat(ids(ranked)).containsExactly(2L, 1L);
        assertThat(ranked.get(0).rankReason()).isEqualTo("activeChats=1");
        assertThat(ranked.get(0).score()).isEqualTo(1.0);
    }

    @Test
    void leastLoadedBreaksTiesByLastAssignedThenId() {
        List<EligibleAgent> input = List.of(
                agent(4, 1, 3, T0.plusSeconds(5)), agent(7, 1, 3, null), agent(3, 1, 3, null), agent(1, 2, 3, null));

        assertThat(ids(leastLoaded.rank(CTX, input))).containsExactly(3L, 7L, 4L, 1L);
    }

    @Test
    void emptyInputRanksNothing() {
        assertThat(roundRobin.rank(CTX, List.of())).isEmpty();
        assertThat(leastLoaded.rank(CTX, List.of())).isEmpty();
    }

    @Test
    void bothAreDeterministicForAnyInputOrder() {
        List<EligibleAgent> input = new ArrayList<>(List.of(
                agent(1, 2, 3, T0), agent(2, 1, 3, T0.plusSeconds(5)), agent(3, 1, 3, null),
                agent(4, 0, 2, T0), agent(5, 2, 6, T0.plusSeconds(9))));
        List<Long> expectedRr = ids(roundRobin.rank(CTX, input));
        List<Long> expectedLl = ids(leastLoaded.rank(CTX, input));
        Random random = new Random(7);

        for (int i = 0; i < 1000; i++) {
            Collections.shuffle(input, random);
            assertThat(ids(roundRobin.rank(CTX, input))).isEqualTo(expectedRr);
            assertThat(ids(leastLoaded.rank(CTX, input))).isEqualTo(expectedLl);
        }
    }
}
