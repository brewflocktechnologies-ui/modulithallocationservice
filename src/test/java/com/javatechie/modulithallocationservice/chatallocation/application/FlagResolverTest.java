package com.javatechie.modulithallocationservice.chatallocation.application;

import com.javatechie.modulithallocationservice.chatallocation.domain.EngineMode;
import com.javatechie.modulithallocationservice.chatallocation.domain.FlagSnapshot;
import com.javatechie.modulithallocationservice.chatallocation.persistence.FlagRepository;
import com.javatechie.modulithallocationservice.chatallocation.persistence.FlagRepository.ScopedFlags;
import org.junit.jupiter.api.Test;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/** FLAG-5: flag inputs are cached per (tenant, inbox) for the TTL and cleared when the tenant is changed. */
class FlagResolverTest {

    /** A clock the test moves by hand. */
    private static final class MovableClock extends Clock {
        private final AtomicReference<Instant> now = new AtomicReference<>(Instant.parse("2026-11-07T10:00:00Z"));

        void advance(Duration d) {
            now.updateAndGet(i -> i.plus(d));
        }

        @Override
        public ZoneOffset getZone() {
            return ZoneOffset.UTC;
        }

        @Override
        public Clock withZone(java.time.ZoneId zone) {
            return this;
        }

        @Override
        public Instant instant() {
            return now.get();
        }
    }

    private final FlagRepository repository = mock(FlagRepository.class);
    private final AllocationProperties properties = new AllocationProperties();
    private final MovableClock clock = new MovableClock();
    private final FlagResolver resolver = new FlagResolver(repository, properties, clock);

    private void noRows() {
        when(repository.systemFlags()).thenReturn(Map.of());
        when(repository.scoped(1L, "TENANT", 1L)).thenReturn(Optional.empty());
        when(repository.scoped(1L, "INBOX", 2L)).thenReturn(Optional.empty());
        when(repository.anyInboxAllowlisted(1L)).thenReturn(false);
    }

    @Test
    void aChangeOfTheSystemFlagsCountsAsAnEpochButTheFirstReadingAndPolicyChangesDoNot() {
        when(repository.configVersion()).thenReturn(1L, 2L, 3L, 4L, 4L);
        when(repository.systemFlags()).thenReturn(Map.of("engine.mode", "LEGACY"), Map.of("engine.mode", "LEGACY"),
                Map.of("engine.mode", "NEW"));

        assertThat(resolver.refreshIfConfigChanged()).isTrue();
        assertThat(resolver.systemEpoch()).as("the first reading is only a baseline").isZero();
        assertThat(resolver.refreshIfConfigChanged()).isTrue();
        assertThat(resolver.systemEpoch()).as("the version moved (a policy) but the system flags did not").isZero();
        assertThat(resolver.refreshIfConfigChanged()).isTrue();
        assertThat(resolver.systemEpoch()).as("the system mode changed").isEqualTo(1);
        assertThat(resolver.refreshIfConfigChanged()).isTrue();
        assertThat(resolver.systemEpoch()).as("same flags again").isEqualTo(1);
        assertThat(resolver.refreshIfConfigChanged()).as("version unchanged").isFalse();
        assertThat(resolver.systemEpoch()).isEqualTo(1);
    }

    @Test
    void withoutAnyRowsThePropertiesApply() {
        noRows();
        properties.getEngine().setMode("SHADOW");
        properties.getEngine().setTenantAllowlist(Set.of(1L));

        FlagSnapshot snapshot = resolver.snapshot(1, 2);

        assertThat(snapshot.engineEnabled()).isTrue();
        assertThat(snapshot.systemMode()).isEqualTo(EngineMode.SHADOW);
        assertThat(snapshot.tenantAllowlist()).containsExactly(1L);
        assertThat(snapshot.tenantMode()).isNull();
        assertThat(snapshot.tenantRolloutPercent()).isNull();
        assertThat(snapshot.inboxMode()).isNull();
        assertThat(snapshot.inboxAllowlisted()).isFalse();
    }

    @Test
    void systemRowsOverrideTheProperties() {
        when(repository.systemFlags()).thenReturn(Map.of(
                "engine.enabled", "false", "engine.mode", "LEGACY", "engine.tenant-allowlist", "1,3, 5"));
        when(repository.scoped(1L, "TENANT", 1L)).thenReturn(Optional.empty());
        when(repository.scoped(1L, "INBOX", 2L)).thenReturn(Optional.empty());

        FlagSnapshot snapshot = resolver.snapshot(1, 2);

        assertThat(snapshot.engineEnabled()).isFalse();
        assertThat(snapshot.systemMode()).isEqualTo(EngineMode.LEGACY);
        assertThat(snapshot.tenantAllowlist()).containsExactlyInAnyOrder(1L, 3L, 5L);
    }

    @Test
    void anEmptyAllowlistRowMeansNoRestriction() {
        when(repository.systemFlags()).thenReturn(Map.of("engine.tenant-allowlist", ""));
        when(repository.scoped(1L, "TENANT", 1L)).thenReturn(Optional.empty());
        when(repository.scoped(1L, "INBOX", 2L)).thenReturn(Optional.empty());
        properties.getEngine().setTenantAllowlist(Set.of(9L));          // the row wins over the property

        assertThat(resolver.snapshot(1, 2).tenantAllowlist()).isEmpty();
    }

    @Test
    void tenantAndInboxRowsAreMergedIn() {
        when(repository.systemFlags()).thenReturn(Map.of());
        when(repository.scoped(1L, "TENANT", 1L)).thenReturn(Optional.of(new ScopedFlags("SHADOW", 40, null)));
        when(repository.scoped(1L, "INBOX", 2L)).thenReturn(Optional.of(new ScopedFlags(null, null, true)));
        when(repository.anyInboxAllowlisted(1L)).thenReturn(true);

        FlagSnapshot snapshot = resolver.snapshot(1, 2);

        assertThat(snapshot.tenantMode()).isEqualTo(EngineMode.SHADOW);
        assertThat(snapshot.tenantRolloutPercent()).isEqualTo(40);
        assertThat(snapshot.inboxMode()).isNull();
        assertThat(snapshot.inboxAllowlisted()).isTrue();
        assertThat(snapshot.tenantHasInboxAllowlist()).isTrue();
    }

    @Test
    void aSnapshotIsReusedUntilTheTtlExpires() {
        noRows();
        properties.getEngine().setCacheTtl(Duration.ofSeconds(30));

        resolver.snapshot(1, 2);
        clock.advance(Duration.ofSeconds(29));
        resolver.snapshot(1, 2);
        verify(repository, times(1)).systemFlags();

        clock.advance(Duration.ofSeconds(2));       // 31 s: expired
        resolver.snapshot(1, 2);
        verify(repository, times(2)).systemFlags();
    }

    @Test
    void aZeroTtlNeverCaches() {
        noRows();
        properties.getEngine().setCacheTtl(Duration.ZERO);

        resolver.snapshot(1, 2);
        resolver.snapshot(1, 2);

        verify(repository, times(2)).systemFlags();
    }

    @Test
    void invalidatingATenantClearsOnlyThatTenant() {
        noRows();
        when(repository.scoped(2L, "TENANT", 2L)).thenReturn(Optional.empty());
        when(repository.scoped(2L, "INBOX", 9L)).thenReturn(Optional.empty());
        when(repository.anyInboxAllowlisted(2L)).thenReturn(false);
        properties.getEngine().setCacheTtl(Duration.ofMinutes(5));
        resolver.snapshot(1, 2);
        resolver.snapshot(2, 9);
        verify(repository, times(2)).systemFlags();

        resolver.invalidateTenant(1);
        resolver.snapshot(1, 2);                    // reloaded
        resolver.snapshot(2, 9);                    // still cached

        verify(repository, times(3)).systemFlags();
    }

    @Test
    void resolveAppliesTheModeRules() {
        when(repository.systemFlags()).thenReturn(Map.of("engine.enabled", "false"));
        when(repository.scoped(1L, "TENANT", 1L)).thenReturn(Optional.empty());
        when(repository.scoped(1L, "INBOX", 2L)).thenReturn(Optional.empty());

        assertThat(resolver.resolve(1, 2, 77).reason()).isEqualTo("KILL_SWITCH");
    }

    @Test
    void theCacheIsDroppedOnlyWhenTheConfigurationVersionMoved() {
        noRows();
        when(repository.configVersion()).thenReturn(1L, 1L, 2L);

        // each version change costs one read of the system flags (the epoch check), each cache load one more
        assertThat(resolver.refreshIfConfigChanged()).as("first look at the version").isTrue();
        resolver.snapshot(1, 2);
        resolver.snapshot(1, 2);
        verify(repository, times(2)).systemFlags();

        assertThat(resolver.refreshIfConfigChanged()).as("same version").isFalse();
        resolver.snapshot(1, 2);
        verify(repository, times(2)).systemFlags();

        assertThat(resolver.refreshIfConfigChanged()).as("version moved").isTrue();
        resolver.snapshot(1, 2);
        verify(repository, times(4)).systemFlags();
    }

    @Test
    void invalidateAllForgetsEveryTenant() {
        noRows();
        resolver.snapshot(1, 2);

        resolver.invalidateAll();
        resolver.snapshot(1, 2);

        verify(repository, times(2)).systemFlags();
    }

    @Test
    void thePollDoesNothingWhileSchedulingIsOff() {
        properties.getScheduling().setEnabled(false);

        resolver.pollConfigVersion();

        verify(repository, never()).configVersion();
    }

    @Test
    void thePollReadsTheVersionWhileSchedulingIsOn() {
        properties.getScheduling().setEnabled(true);
        when(repository.configVersion()).thenReturn(7L);

        resolver.pollConfigVersion();

        verify(repository).configVersion();
    }
}
