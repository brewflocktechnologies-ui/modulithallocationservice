package com.javatechie.modulithallocationservice.chatallocation;

/** Reasons accepted by release (API-2); REASSIGNED is set by the engine itself. */
public enum ReleaseReason {
    RESOLVED,
    CLOSED,
    MANUAL,
    AGENT_OFFLINE,
    TRANSFERRED,
    REASSIGNED,
    SNOOZED
}
