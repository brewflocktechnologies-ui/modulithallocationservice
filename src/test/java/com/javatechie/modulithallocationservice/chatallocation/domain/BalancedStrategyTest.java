package com.javatechie.modulithallocationservice.chatallocation.domain;

import org.junit.jupiter.api.Test;

import java.time.Instant;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Random;

import static org.assertj.core.api.Assertions.assertThat;

/** FR-4/FR-5/FR-10: plain objects, no Spring, no database. */
class BalancedStrategyTest {

    private static final AllocationContext CTX = new AllocationContext(1, 1, 1, Instant.parse("2026-11-07T00:00:00Z"));
    private static final Instant T0 = Instant.parse("2026-11-07T00:00:00Z");

    private final BalancedStrategy strategy = new BalancedStrategy();

    private static EligibleAgent agent(long id, int active, int capacity, Instant lastAssigned) {
        return new EligibleAgent(id, active, capacity, lastAssigned);
    }

    private List<Long> order(List<EligibleAgent> input) {
        return strategy.rank(CTX, input).stream().map(Candidate::agentId).toList();
    }

    @Test
    void idIsBalanced() {
        assertThat(strategy.id()).isEqualTo("BALANCED");
    }

    @Test
    void noEligibleAgentsRanksNothing() {
        assertThat(strategy.rank(CTX, List.of())).isEmpty();
    }

    @Test
    void singleAgentIsReturned() {
        assertThat(order(List.of(agent(7, 2, 3, null)))).containsExactly(7L);
    }

    @Test
    void fewestChatsWinsAndLeastRecentlyAssignedBreaksTheTie() {
        // spec FR-5: A (2 of 3), B (1 of 3), C (1 of 3); B was assigned more recently than C
        List<EligibleAgent> input = List.of(
                agent(1, 2, 3, T0),
                agent(2, 1, 3, T0.plusSeconds(60)),
                agent(3, 1, 3, T0.plusSeconds(10)));

        assertThat(order(input)).containsExactly(3L, 2L, 1L);
    }

    @Test
    void utilizationBeatsRawCount() {
        // A has 2 of 6 (0.33), B has 1 of 2 (0.5): A ranks first although it holds more chats
        assertThat(order(List.of(agent(2, 1, 2, null), agent(1, 2, 6, null)))).containsExactly(1L, 2L);
    }

    @Test
    void neverAssignedAgentRanksFirstAtEqualUtilization() {
        assertThat(order(List.of(agent(1, 0, 3, T0), agent(2, 0, 3, null)))).containsExactly(2L, 1L);
    }

    @Test
    void agentIdIsTheFinalTieBreak() {
        assertThat(order(List.of(agent(9, 1, 3, T0), agent(4, 1, 3, T0), agent(6, 1, 3, T0))))
                .containsExactly(4L, 6L, 9L);
    }

    @Test
    void candidatesCarryScoreAndReason() {
        Candidate first = strategy.rank(CTX, List.of(agent(5, 1, 4, null))).get(0);

        assertThat(first.score()).isEqualTo(0.25);
        assertThat(first.rankReason()).isEqualTo("utilization=1/4");
    }

    @Test
    void rankingIsDeterministicRegardlessOfInputOrder() {
        // FR-10: same snapshot, same order, 1,000 times
        List<EligibleAgent> input = new ArrayList<>(List.of(
                agent(1, 2, 3, T0), agent(2, 1, 3, T0.plusSeconds(5)), agent(3, 1, 3, null),
                agent(4, 0, 2, T0), agent(5, 2, 6, T0.plusSeconds(9))));
        List<Long> expected = order(input);
        Random random = new Random(42);

        for (int i = 0; i < 1000; i++) {
            Collections.shuffle(input, random);
            assertThat(order(input)).isEqualTo(expected);
        }
    }

    @Test
    void utilizationIsActiveOverCapacity() {
        assertThat(agent(1, 3, 6, null).utilization()).isEqualTo(0.5);
    }
}
