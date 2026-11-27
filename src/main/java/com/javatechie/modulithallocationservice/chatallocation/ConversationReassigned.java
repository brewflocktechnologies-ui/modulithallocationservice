package com.javatechie.modulithallocationservice.chatallocation;

/**
 * A conversation moved to another agent atomically (INV-6). Frees capacity for the previous agent. Keep the serialised form short: the registry stores it in a varchar(255).
 */
public record ConversationReassigned(long tenantId, long inboxId, long conversationId, long fromAgentId, long toAgentId, long assignmentId) {
}
