package com.javatechie.modulithallocationservice.chatallocation.api;

/** The caller roles of the access matrix (spec SEC-2), weakest first. */
public enum Role {
    /** An agent acting on their own conversations. */
    AGENT,
    /** Manages conversations of the tenant: preview, strategy override, reassign anyone. */
    SUPERVISOR,
    /** Also changes policy and capacity overrides and retries the dead-letter queue. */
    TENANT_ADMIN,
    /** An internal caller such as the conversation module; may do what a supervisor does and retry the queue. */
    SYSTEM;

    public boolean isAtLeastSupervisor() {
        return this != AGENT;
    }
}
