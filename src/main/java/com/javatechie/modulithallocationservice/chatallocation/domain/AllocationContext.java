package com.javatechie.modulithallocationservice.chatallocation.domain;

import java.time.Instant;

/** Immutable facts about the request being ranked; strategies never read a clock themselves (FR-4). */
public record AllocationContext(long tenantId, long inboxId, long conversationId, Instant now) {
}
