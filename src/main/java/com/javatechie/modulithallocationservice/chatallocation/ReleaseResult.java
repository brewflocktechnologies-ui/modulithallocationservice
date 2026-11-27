package com.javatechie.modulithallocationservice.chatallocation;

/** Outcome of releasing a conversation's assignment; idempotent (FR-11, INV-5). */
public sealed interface ReleaseResult {

    record Released(AssignmentView assignment) implements ReleaseResult {
    }

    /** A repeat call: the latest assignment was already RELEASED and no counter moved. */
    record AlreadyReleased(AssignmentView assignment) implements ReleaseResult {
    }

    /** The conversation exists but was never assigned. */
    record NeverAssigned() implements ReleaseResult {
    }

    record ConversationNotFound() implements ReleaseResult {
    }
}
