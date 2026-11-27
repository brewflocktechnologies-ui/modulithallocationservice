package com.javatechie.modulithallocationservice.chatallocation;

/**
 * A conversation is waiting for capacity (FR-13). Keep the serialised form short: the registry stores it in a varchar(255).
 */
public record ConversationQueued(long tenantId, long inboxId, long conversationId, long queueEntryId) {
}
