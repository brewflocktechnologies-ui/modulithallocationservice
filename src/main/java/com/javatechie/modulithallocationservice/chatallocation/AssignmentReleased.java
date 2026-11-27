package com.javatechie.modulithallocationservice.chatallocation;

/**
 * An agent gave capacity back. The queue dispatcher wakes on this (FR-14). Keep the serialised form short: the registry stores it in a varchar(255).
 */
public record AssignmentReleased(long tenantId, long inboxId, long conversationId, long assignmentId, long agentId, String reason) {
}
