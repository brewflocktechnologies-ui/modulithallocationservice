package com.javatechie.modulithallocationservice.chatallocation;

/**
 * A conversation received an agent; source is api or queue. Published after commit through the Modulith registry. Keep the serialised form short: the registry stores it in a varchar(255).
 */
public record ConversationAssigned(long tenantId, long inboxId, long conversationId, long assignmentId, long agentId, String source) {
}
