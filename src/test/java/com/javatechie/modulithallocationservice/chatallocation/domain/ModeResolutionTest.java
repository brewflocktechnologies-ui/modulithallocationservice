package com.javatechie.modulithallocationservice.chatallocation.domain;

import org.junit.jupiter.api.Test;

import java.util.Set;
import java.util.stream.IntStream;

import static org.assertj.core.api.Assertions.assertThat;

/** FLAG-1: the order of the rules is the contract, so each rule is shown to beat the ones below it. */
class ModeResolutionTest {

    private static final long TENANT = 7;

    /** A snapshot with nothing configured below the system level. */
    private static FlagSnapshot base() {
        return new FlagSnapshot(true, EngineMode.NEW, Set.of(), null, null, null, false, false);
    }

    private static ModeDecision resolve(FlagSnapshot flags, long conversation) {
        return ModeResolution.resolve(flags, TENANT, conversation);
    }

    private static FlagSnapshot with(FlagSnapshot f, Boolean enabled, EngineMode systemMode, Set<Long> allowlist,
                                     EngineMode tenantMode, Integer percent, EngineMode inboxMode,
                                     Boolean inboxAllowlisted, Boolean anyAllowlisted) {
        return new FlagSnapshot(
                enabled == null ? f.engineEnabled() : enabled,
                systemMode == null ? f.systemMode() : systemMode,
                allowlist == null ? f.tenantAllowlist() : allowlist,
                tenantMode == null ? f.tenantMode() : tenantMode,
                percent == null ? f.tenantRolloutPercent() : percent,
                inboxMode == null ? f.inboxMode() : inboxMode,
                inboxAllowlisted == null ? f.inboxAllowlisted() : inboxAllowlisted,
                anyAllowlisted == null ? f.tenantHasInboxAllowlist() : anyAllowlisted);
    }

    @Test
    void withNothingConfiguredTheSystemModeApplies() {
        assertThat(resolve(base(), 1)).isEqualTo(new ModeDecision(EngineMode.NEW, "SYSTEM_MODE"));
        assertThat(resolve(with(base(), null, EngineMode.SHADOW, null, null, null, null, null, null), 1))
                .isEqualTo(new ModeDecision(EngineMode.SHADOW, "SYSTEM_MODE"));
    }

    @Test
    void theKillSwitchBeatsEverythingElse() {
        FlagSnapshot everythingOn = with(base(), false, null, Set.of(TENANT), EngineMode.NEW, 100, EngineMode.NEW,
                true, true);

        assertThat(resolve(everythingOn, 1)).isEqualTo(new ModeDecision(EngineMode.LEGACY, "KILL_SWITCH"));
    }

    @Test
    void aTenantMissingFromANonEmptyAllowlistIsLegacy() {
        FlagSnapshot flags = with(base(), null, null, Set.of(1L, 2L), EngineMode.NEW, null, EngineMode.NEW, null, null);

        assertThat(resolve(flags, 1)).isEqualTo(new ModeDecision(EngineMode.LEGACY, "TENANT_NOT_ALLOWLISTED"));
    }

    @Test
    void anAllowlistedTenantProceedsAndAnEmptyAllowlistMeansEveryone() {
        assertThat(resolve(with(base(), null, null, Set.of(TENANT), null, null, null, null, null), 1).mode())
                .isEqualTo(EngineMode.NEW);
        assertThat(resolve(with(base(), null, null, Set.of(), null, null, null, null, null), 1).mode())
                .isEqualTo(EngineMode.NEW);
    }

    @Test
    void theInboxModeBeatsTheTenantModeWhichBeatsTheRolloutAndTheSystemMode() {
        FlagSnapshot tenantOnly = with(base(), null, EngineMode.NEW, null, EngineMode.SHADOW, 100, null, null, null);
        FlagSnapshot inboxToo = with(tenantOnly, null, null, null, null, null, EngineMode.LEGACY, null, null);

        assertThat(resolve(tenantOnly, 1)).isEqualTo(new ModeDecision(EngineMode.SHADOW, "TENANT_MODE"));
        assertThat(resolve(inboxToo, 1)).isEqualTo(new ModeDecision(EngineMode.LEGACY, "INBOX_MODE"));
    }

    @Test
    void aRolloutPercentRoutesAStableShareToNew() {
        FlagSnapshot half = with(base(), null, EngineMode.LEGACY, null, null, 50, null, null, null);

        long toNew = IntStream.range(0, 2000).filter(i -> resolve(half, i).mode() == EngineMode.NEW).count();

        assertThat(toNew).as("about half of 2000 conversations").isBetween(850L, 1150L);
        IntStream.range(0, 200).forEach(i -> assertThat(resolve(half, i)).isEqualTo(resolve(half, i)));
        ModeDecision excluded = IntStream.range(0, 200).mapToObj(i -> resolve(half, i))
                .filter(d -> d.mode() == EngineMode.LEGACY).findFirst().orElseThrow();
        assertThat(excluded.reason()).isEqualTo("ROLLOUT_EXCLUDED");
        assertThat(IntStream.range(0, 200).mapToObj(i -> resolve(half, i))
                .filter(d -> d.mode() == EngineMode.NEW).findFirst().orElseThrow().reason())
                .isEqualTo("ROLLOUT_PERCENT");
    }

    @Test
    void percentZeroAndNullFallThroughWhileOneHundredRoutesEverything() {
        FlagSnapshot zero = with(base(), null, EngineMode.SHADOW, null, null, 0, null, null, null);
        FlagSnapshot all = with(base(), null, EngineMode.LEGACY, null, null, 100, null, null, null);

        assertThat(resolve(zero, 5)).isEqualTo(new ModeDecision(EngineMode.SHADOW, "SYSTEM_MODE"));
        IntStream.range(0, 300).forEach(i -> assertThat(resolve(all, i).mode()).isEqualTo(EngineMode.NEW));
    }

    @Test
    void whenTheTenantAllowlistsInboxesTheRolloutOnlyReachesThose() {
        FlagSnapshot notListed = with(base(), null, EngineMode.LEGACY, null, null, 100, null, false, true);
        FlagSnapshot listed = with(notListed, null, null, null, null, null, null, true, null);

        assertThat(resolve(notListed, 1)).isEqualTo(new ModeDecision(EngineMode.LEGACY, "INBOX_NOT_ALLOWLISTED"));
        assertThat(resolve(listed, 1)).isEqualTo(new ModeDecision(EngineMode.NEW, "ROLLOUT_PERCENT"));
    }

    @Test
    void bucketsAreStableAndInRange() {
        assertThat(ModeResolution.bucket(42)).isEqualTo(ModeResolution.bucket(42));
        assertThat(IntStream.range(-1000, 1000).map(i -> ModeResolution.bucket(i))).allMatch(b -> b >= 0 && b < 100);
        assertThat(IntStream.range(0, 5000).map(i -> ModeResolution.bucket(i)).distinct().count())
                .as("all 100 buckets are used").isEqualTo(100);
    }
}
