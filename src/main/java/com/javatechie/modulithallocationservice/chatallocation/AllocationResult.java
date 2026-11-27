package com.javatechie.modulithallocationservice.chatallocation;

/** Outcome of allocating one conversation (spec section 11). */
public sealed interface AllocationResult {

    record Assigned(AssignmentView assignment, DecisionTrace decision) implements AllocationResult {
    }

    /** The conversation already has an ACTIVE assignment; nothing was changed (INV-2). */
    record AlreadyAssigned(AssignmentView assignment) implements AllocationResult {
    }

    /** Nobody passed the eligibility filters. */
    record NoEligibleAgent(DecisionTrace decision) implements AllocationResult {
    }

    /** Agents are eligible but every reservation attempt failed or all are full. */
    record NoCapacity(DecisionTrace decision) implements AllocationResult {
    }

    /**
     * Nobody could be reserved and the queue is enabled, so the conversation now waits in line (FR-13). Also
     * returned, unchanged, when the conversation was already waiting. {@code decision} is null in that case.
     */
    record Queued(QueueEntryView entry, int position, DecisionTrace decision) implements AllocationResult {
    }

    /**
     * The engine did not act because the resolved mode is not NEW: LEGACY (kill switch off, tenant not allowlisted,
     * or a LEGACY setting) or SHADOW (decision recorded, nothing assigned). No reservation or assignment was written.
     */
    record EngineDisabled(com.javatechie.modulithallocationservice.chatallocation.domain.EngineMode mode, String reason,
                          Long decisionId) implements AllocationResult {
    }

    /** The tenant's queue is at {@code allocation.queue.max-depth}; nothing was written (FR-16). */
    record QueueFull() implements AllocationResult {
    }

    record ConversationNotFound() implements AllocationResult {
    }

    record NotAllocatable(String conversationStatus) implements AllocationResult {
    }
}
