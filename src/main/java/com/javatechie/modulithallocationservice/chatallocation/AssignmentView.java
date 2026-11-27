package com.javatechie.modulithallocationservice.chatallocation;

import java.time.Instant;

/** Read model of one assignment episode (spec entity ConversationAssignment). */
public record AssignmentView(long id,
                             long tenantId,
                             long inboxId,
                             long conversationId,
                             long agentId,
                             String status,
                             Instant assignedAt,
                             Instant releasedAt,
                             String releaseReason,
                             String strategy) {

    public boolean isActive() {
        return "ACTIVE".equals(status);
    }
}
