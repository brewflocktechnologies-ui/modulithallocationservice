package com.javatechie.modulithallocationservice.chatallocation;

/** Outcome of reading, writing or removing a per-agent capacity override (API-9). */
public sealed interface CapacityOverrideOutcome {

    record Found(int maxActiveChats) implements CapacityOverrideOutcome {
    }

    record Saved(int maxActiveChats) implements CapacityOverrideOutcome {
    }

    record Deleted() implements CapacityOverrideOutcome {
    }

    /** The agent has no override at that level (global, or for that inbox). */
    record NotConfigured() implements CapacityOverrideOutcome {
    }

    record AgentNotFound() implements CapacityOverrideOutcome {
    }

    record InboxNotFound() implements CapacityOverrideOutcome {
    }

    record Invalid(String message) implements CapacityOverrideOutcome {
    }
}
