package com.javatechie.modulithallocationservice.chatallocation.application;

import com.javatechie.modulithallocationservice.chatallocation.domain.EngineMode;
import com.javatechie.modulithallocationservice.chatallocation.domain.FlagSnapshot;
import com.javatechie.modulithallocationservice.chatallocation.persistence.StatsRepository;
import com.javatechie.modulithallocationservice.chatallocation.persistence.StatsRepository.ShadowCounts;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.Test;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.util.List;
import java.util.Set;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/** The scrape-time gauges: values come from the database, are cached for a few seconds, and never break a scrape. */
class AllocationGaugesTest {

    private final MeterRegistry meters = new SimpleMeterRegistry();
    private final StatsRepository stats = mock(StatsRepository.class);
    private final FlagResolver flags = mock(FlagResolver.class);
    private final AtomicReference<Instant> now = new AtomicReference<>(Instant.parse("2026-11-07T10:00:00Z"));
    private final Clock clock = new Clock() {
        @Override
        public ZoneId getZone() {
            return ZoneId.of("UTC");
        }

        @Override
        public Clock withZone(ZoneId zone) {
            return this;
        }

        @Override
        public Instant instant() {
            return now.get();
        }
    };

    private double value(String name, String... tags) {
        return meters.get(name).tags(tags).gauge().value();
    }

    @Test
    void activeChatsAndQueueDepthReadTheDatabase() {
        when(stats.activeChats()).thenReturn(42L);
        when(stats.pendingQueueDepth()).thenReturn(7L);
        new AllocationGauges(meters, stats, flags, clock);

        assertThat(value("allocation.active.chats")).isEqualTo(42);
        assertThat(value("allocation.queue.depth")).isEqualTo(7);
    }

    @Test
    void valuesAreCachedForAFewSecondsThenRefreshed() {
        when(stats.activeChats()).thenReturn(1L, 2L);
        new AllocationGauges(meters, stats, flags, clock);

        assertThat(value("allocation.active.chats")).isEqualTo(1);
        now.updateAndGet(i -> i.plus(Duration.ofSeconds(4)));
        assertThat(value("allocation.active.chats")).as("still cached").isEqualTo(1);
        now.updateAndGet(i -> i.plus(Duration.ofSeconds(2)));
        assertThat(value("allocation.active.chats")).as("refreshed").isEqualTo(2);
        verify(stats, times(2)).activeChats();
    }

    @Test
    void aFailingQueryReportsNanInsteadOfBreakingTheScrape() {
        when(stats.activeChats()).thenThrow(new IllegalStateException("db down"));
        new AllocationGauges(meters, stats, flags, clock);

        assertThat(value("allocation.active.chats")).isNaN();
    }

    @Test
    void shadowAgreementIsTheShareOfMatchingDecisionsAndNanWithNone() {
        when(stats.shadowAgreement()).thenReturn(new ShadowCounts(3, 4), new ShadowCounts(0, 0));
        AllocationGauges gauges = new AllocationGauges(meters, stats, flags, clock);

        assertThat(gauges.agreementRatio()).isEqualTo(0.75);
        assertThat(gauges.agreementRatio()).isNaN();
    }

    @Test
    void tenantsAreCountedPerResolvedMode() {
        when(stats.tenantIds(500)).thenReturn(List.of(1L, 2L, 3L));
        FlagSnapshot newMode = new FlagSnapshot(true, EngineMode.NEW, Set.of(), null, null, null, false, false);
        FlagSnapshot shadow = new FlagSnapshot(true, EngineMode.NEW, Set.of(), EngineMode.SHADOW, null, null, false, false);
        FlagSnapshot killed = new FlagSnapshot(false, EngineMode.NEW, Set.of(), null, null, null, false, false);
        when(flags.snapshot(1L, -1)).thenReturn(newMode);
        when(flags.snapshot(2L, -1)).thenReturn(shadow);
        when(flags.snapshot(3L, -1)).thenReturn(killed);
        AllocationGauges gauges = new AllocationGauges(meters, stats, flags, clock);

        assertThat(gauges.tenantsIn(EngineMode.NEW)).isEqualTo(1);
        assertThat(gauges.tenantsIn(EngineMode.SHADOW)).isEqualTo(1);
        assertThat(gauges.tenantsIn(EngineMode.LEGACY)).isEqualTo(1);
        assertThat(value("allocation.feature.flag.mode", "mode", "SHADOW")).isEqualTo(1);
    }

    @Test
    void aTenantInsideAPercentageRolloutCountsAsNewWhicheverSideConversationZeroFallsOn() {
        when(stats.tenantIds(500)).thenReturn(List.of(1L, 2L));
        // the system mode is LEGACY, so only the rollout can make these tenants NEW
        FlagSnapshot rollout = new FlagSnapshot(true, EngineMode.LEGACY, Set.of(), null, 50, null, false, false);
        FlagSnapshot outsideAllowlistedInboxes = new FlagSnapshot(true, EngineMode.LEGACY, Set.of(), null, 50, null, false, true);
        when(flags.snapshot(1L, -1)).thenReturn(rollout);
        when(flags.snapshot(2L, -1)).thenReturn(outsideAllowlistedInboxes);
        AllocationGauges gauges = new AllocationGauges(meters, stats, flags, clock);

        assertThat(gauges.tenantsIn(EngineMode.NEW)).isEqualTo(2);
        assertThat(gauges.tenantsIn(EngineMode.LEGACY)).isZero();
    }
}
