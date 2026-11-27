package com.javatechie.modulithallocationservice.chatallocation;

/** Outcome of reading or writing a policy (API-8). */
public sealed interface PolicyOutcome {

    record Found(PolicyView policy) implements PolicyOutcome {
    }

    /**
     * @param importedConversations how many manually assigned open conversations were adopted as ACTIVE assignments
     *                              because this write moved the scope to NEW (FLAG-3); usually 0
     */
    record Saved(PolicyView policy, int importedConversations) implements PolicyOutcome {
    }

    /** The scope is valid but has no policy row yet. */
    record NotConfigured() implements PolicyOutcome {
    }

    /** The tenant, inbox or team does not exist for the caller (INV-3). */
    record ScopeNotFound() implements PolicyOutcome {
    }

    record Invalid(String message) implements PolicyOutcome {
    }
}
