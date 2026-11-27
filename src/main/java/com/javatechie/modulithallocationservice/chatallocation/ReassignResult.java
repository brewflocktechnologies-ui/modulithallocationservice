package com.javatechie.modulithallocationservice.chatallocation;

import com.javatechie.modulithallocationservice.chatallocation.domain.RejectionReason;

/** Outcome of moving an ACTIVE assignment to another agent atomically (INV-6). */
public sealed interface ReassignResult {

    record Reassigned(AssignmentView previous, AssignmentView current) implements ReassignResult {
    }

    /** The target already owns the conversation; nothing changed. */
    record Unchanged(AssignmentView current) implements ReassignResult {
    }

    record ConversationNotFound() implements ReassignResult {
    }

    record AssignmentNotActive() implements ReassignResult {
    }

    /** The target id does not exist in the caller's tenant (INV-3: reported as not found). */
    record TargetNotFound() implements ReassignResult {
    }

    record TargetNotEligible(RejectionReason reason) implements ReassignResult {
    }

    /** Rolled back: the original agent keeps the conversation and its counter is untouched. */
    record TargetAtCapacity() implements ReassignResult {
    }
}
