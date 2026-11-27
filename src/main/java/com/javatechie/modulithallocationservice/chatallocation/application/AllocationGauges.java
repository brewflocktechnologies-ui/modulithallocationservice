package com.javatechie.modulithallocationservice.chatallocation.application;

import com.javatechie.modulithallocationservice.chatallocation.domain.EngineMode;
import com.javatechie.modulithallocationservice.chatallocation.domain.ModeDecision;
import com.javatechie.modulithallocationservice.chatallocation.domain.ModeResolution;
import com.javatechie.modulithallocationservice.chatallocation.persistence.StatsRepository;
import io.micrometer.core.instrument.Gauge;
import io.micrometer.core.instrument.MeterRegistry;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.function.DoubleSupplier;
import java.util.function.Supplier;

/**
 * Gauges that read the database when scraped (spec section 15): active chats, queue depth, shadow agreement and tenants
 * per rollout mode. Values are cached for a few seconds so frequent scrapes cannot load the database, and a failing
 * query reports NaN instead of breaking the scrape.
 */
@Slf4j
@Component
public class AllocationGauges {

    private static final Duration CACHE = Duration.ofSeconds(5);
    private static final int TENANT_LIMIT = 500;

    private final StatsRepository stats;
    private final FlagResolver flags;
    private final Clock clock;

    public AllocationGauges(MeterRegistry registry, StatsRepository stats, FlagResolver flags, Clock clock) {
        this.stats = stats;
        this.flags = flags;
        this.clock = clock;
        Gauge.builder("allocation.active.chats", cached(() -> stats.activeChats())).register(registry);
        Gauge.builder("allocation.queue.depth", cached(() -> stats.pendingQueueDepth())).register(registry);
        Gauge.builder("allocation.shadow.agreement.ratio", cached(this::agreementRatio)).register(registry);
        for (EngineMode mode : EngineMode.values()) {
            Gauge.builder("allocation.feature.flag.mode", cached(() -> tenantsIn(mode)))
                    .tag("mode", mode.name()).register(registry);
        }
    }

    /**
     * Share of the last day's SHADOW decisions where the engine picked the manually assigned agent; NaN with none. Only
     * decisions that had a manually assigned agent to compare with count: for a conversation nobody had taken there is
     * nothing to agree with.
     */
    double agreementRatio() {
        StatsRepository.ShadowCounts counts = stats.shadowAgreement();
        return counts.total() == 0 ? Double.NaN : (double) counts.agreed() / counts.total();
    }

    /**
     * Tenants whose tenant-level mode is {@code mode}; a tenant inside a percentage rollout counts as NEW. It ignores
     * inbox overrides and looks at the first {@value #TENANT_LIMIT} tenants only.
     */
    double tenantsIn(EngineMode mode) {
        return stats.tenantIds(TENANT_LIMIT).stream()
                .filter(tenantId -> tenantMode(tenantId) == mode)
                .count();
    }

    private EngineMode tenantMode(long tenantId) {
        ModeDecision decision = ModeResolution.resolve(flags.snapshot(tenantId, -1), tenantId, 0);
        // conversation 0 hashes to one side of the rollout by chance; the tenant as a whole is on its way to NEW
        boolean inRollout = decision.reason().startsWith("ROLLOUT") || "INBOX_NOT_ALLOWLISTED".equals(decision.reason());
        return inRollout ? EngineMode.NEW : decision.mode();
    }

    private Supplier<Number> cached(DoubleSupplier source) {
        return new Supplier<>() {
            private double value = Double.NaN;
            private Instant expires = Instant.MIN;

            @Override
            public synchronized Number get() {
                Instant now = clock.instant();
                if (now.isBefore(expires)) {
                    return value;
                }
                try {
                    value = source.getAsDouble();
                } catch (RuntimeException e) {
                    log.warn("Gauge query failed: {}", e.toString());
                    value = Double.NaN;
                }
                expires = now.plus(CACHE);
                return value;
            }
        };
    }
}
