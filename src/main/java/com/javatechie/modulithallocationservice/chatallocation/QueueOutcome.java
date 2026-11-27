package com.javatechie.modulithallocationservice.chatallocation;

/** What happened to one claimed queue row when the dispatcher tried to serve it. */
public enum QueueOutcome {
    /** An agent was reserved and the row is ASSIGNED. */
    ASSIGNED,
    /** The conversation is gone, closed, or already assigned elsewhere; the row is CANCELLED. */
    CANCELLED,
    /** No capacity yet; the row is PENDING again with a later next_attempt_at. */
    DEFERRED,
    /** The tenant or inbox is not in NEW mode right now; the row stays PENDING and no attempt is spent. */
    SKIPPED,
    /** Attempts exhausted; the row is FAILED (dead-letter) until an admin retries it. */
    FAILED
}
