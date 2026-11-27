package com.javatechie.modulithallocationservice.chatallocation.domain;

/**
 * FLAG-1: the mode is resolved once per request, first match wins:
 * kill switch off, tenant not allowlisted, inbox mode, tenant mode, rollout percentage, system mode.
 */
public final class ModeResolution {

    private ModeResolution() {
    }

    public static ModeDecision resolve(FlagSnapshot flags, long tenantId, long conversationId) {
        if (!flags.engineEnabled()) {
            return new ModeDecision(EngineMode.LEGACY, "KILL_SWITCH");
        }
        if (!flags.tenantAllowlist().isEmpty() && !flags.tenantAllowlist().contains(tenantId)) {
            return new ModeDecision(EngineMode.LEGACY, "TENANT_NOT_ALLOWLISTED");
        }
        if (flags.inboxMode() != null) {
            return new ModeDecision(flags.inboxMode(), "INBOX_MODE");
        }
        if (flags.tenantMode() != null) {
            return new ModeDecision(flags.tenantMode(), "TENANT_MODE");
        }
        Integer percent = flags.tenantRolloutPercent();
        if (percent != null && percent > 0) {
            boolean inboxMayRollOut = !flags.tenantHasInboxAllowlist() || flags.inboxAllowlisted();
            if (inboxMayRollOut && bucket(conversationId) < percent) {
                return new ModeDecision(EngineMode.NEW, "ROLLOUT_PERCENT");
            }
            return new ModeDecision(EngineMode.LEGACY, inboxMayRollOut ? "ROLLOUT_EXCLUDED" : "INBOX_NOT_ALLOWLISTED");
        }
        return new ModeDecision(flags.systemMode(), "SYSTEM_MODE");
    }

    /**
     * Deterministic bucket 0 to 99 for a conversation (SplitMix64 finaliser), so the same conversation always lands
     * on the same side of a rollout and the buckets are spread evenly.
     */
    public static int bucket(long conversationId) {
        long z = conversationId + 0x9E3779B97F4A7C15L;
        z = (z ^ (z >>> 30)) * 0xBF58476D1CE4E5B9L;
        z = (z ^ (z >>> 27)) * 0x94D049BB133111EBL;
        z ^= z >>> 31;
        return (int) Math.floorMod(z, 100L);
    }
}
