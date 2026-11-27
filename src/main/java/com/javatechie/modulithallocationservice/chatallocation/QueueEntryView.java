package com.javatechie.modulithallocationservice.chatallocation;

import java.time.Instant;

/** Read model of one durable queue row (spec entity AllocationQueueEntry). */
public record QueueEntryView(long id,
                             long tenantId,
                             long inboxId,
                             long conversationId,
                             int priority,
                             String status,
                             int attempts,
                             Instant enqueuedAt,
                             Instant orderKey,
                             Long preferredAgentId,
                             Instant preferredUntil) {

    /** True while only the preferred agent may be given this conversation (Q3: a reopened conversation). */
    public boolean stickyAt(Instant now) {
        return preferredAgentId != null && preferredUntil != null && now.isBefore(preferredUntil);
    }
}
