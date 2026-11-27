package com.javatechie.modulithallocationservice.chatallocation.application;

import com.javatechie.modulithallocationservice.chatallocation.domain.AllocationContext;
import com.javatechie.modulithallocationservice.chatallocation.domain.AllocationStrategy;
import com.javatechie.modulithallocationservice.chatallocation.domain.BalancedStrategy;
import com.javatechie.modulithallocationservice.chatallocation.domain.Candidate;
import com.javatechie.modulithallocationservice.chatallocation.domain.EligibleAgent;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import io.micrometer.observation.ObservationRegistry;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;

class StrategyRegistryTest {

    private static final AllocationStrategy OTHER = new AllocationStrategy() {
        @Override
        public String id() {
            return "OTHER";
        }

        @Override
        public List<Candidate> rank(AllocationContext ctx, List<EligibleAgent> eligible) {
            return List.of();
        }
    };

    private final BalancedStrategy balanced = new BalancedStrategy();
    private final AllocationProperties properties = new AllocationProperties();

    private StrategyRegistry registry() {
        return new StrategyRegistry(List.of(balanced, OTHER), properties,
                new AllocationMetrics(new SimpleMeterRegistry(), ObservationRegistry.NOOP));
    }

    @Test
    void resolvesAnEnabledStrategyById() {
        properties.getStrategies().setEnabled(Set.of("BALANCED", "OTHER"));

        assertThat(registry().resolve("OTHER")).isSameAs(OTHER);
        assertThat(registry().resolve("BALANCED")).isSameAs(balanced);
    }

    @Test
    void unknownStrategyFallsBackToBalanced() {
        assertThat(registry().resolve("SKILL_BASED")).isSameAs(balanced);
    }

    @Test
    void registeredButDisabledStrategyFallsBackToBalanced() {
        // FR-9: allocation.strategies.enabled gates what a policy may select
        properties.getStrategies().setEnabled(Set.of("BALANCED"));

        assertThat(registry().resolve("OTHER")).isSameAs(balanced);
    }

    @Test
    void defaultEnabledSetHoldsEveryBuiltStrategy() {
        assertThat(new AllocationProperties().getStrategies().getEnabled())
                .containsExactlyInAnyOrder("BALANCED", "ROUND_ROBIN", "LEAST_LOADED", "SKILL_BASED", "WEIGHTED_ROUND_ROBIN");
    }
}
