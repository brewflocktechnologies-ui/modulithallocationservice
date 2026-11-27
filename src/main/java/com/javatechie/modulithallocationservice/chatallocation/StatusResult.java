package com.javatechie.modulithallocationservice.chatallocation;

import java.time.Instant;
import java.util.List;

/** Outcome of reading a conversation's allocation state (API-4). */
public sealed interface StatusResult {

    /**
     * @param state   ASSIGNED, QUEUED, FAILED or UNASSIGNED (derived from the rows, never stored; spec FR-11)
     * @param active  the ACTIVE assignment, or null when there is none
     * @param history latest episodes first, at most 20
     * @param queue   the queue row behind QUEUED or FAILED, otherwise null
     * @param lastDecision the most recent stored decision for the conversation (why it was or was not assigned), or null
     */
    record Status(String state, AssignmentView active, List<AssignmentView> history, QueueInfo queue,
                  DecisionSummary lastDecision) implements StatusResult {
    }

    /** @param position 1-based place in line, or null for a dead-lettered (FAILED) row */
    record QueueInfo(Integer position, Instant enqueuedAt, String status, int attempts) {
    }

    record ConversationNotFound() implements StatusResult {
    }
}
