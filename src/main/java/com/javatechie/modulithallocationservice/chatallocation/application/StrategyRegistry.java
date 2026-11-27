package com.javatechie.modulithallocationservice.chatallocation.application;

import com.javatechie.modulithallocationservice.chatallocation.domain.AllocationStrategy;
import com.javatechie.modulithallocationservice.chatallocation.domain.BalancedStrategy;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;

import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/** FR-9: a requested strategy that is unknown or not enabled falls back to BALANCED with a WARN. */
@Slf4j
@Component
public class StrategyRegistry {

    private final Map<String, AllocationStrategy> byId = new HashMap<>();
    private final AllocationStrategy fallback;
    private final Set<String> enabled;
    private final AllocationMetrics metrics;

    public StrategyRegistry(List<AllocationStrategy> strategies, AllocationProperties properties,
                            AllocationMetrics metrics) {
        this.metrics = metrics;
        strategies.forEach(s -> byId.put(s.id(), s));
        this.fallback = byId.get(BalancedStrategy.STRATEGY_ID);
        this.enabled = Set.copyOf(properties.getStrategies().getEnabled());
    }

    /** Every strategy id that exists, whether or not it is currently enabled. */
    public Set<String> knownIds() {
        return Set.copyOf(byId.keySet());
    }

    public AllocationStrategy resolve(String requested) {
        AllocationStrategy found = byId.get(requested);
        if (found != null && enabled.contains(requested)) {
            return found;
        }
        metrics.strategyFallback();
        log.warn("Strategy '{}' is unknown or disabled, falling back to {}", requested, fallback.id());
        return fallback;
    }
}
