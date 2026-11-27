package com.javatechie.modulithallocationservice.chatallocation.api;

/**
 * The authenticated caller (SEC-1). The tenant of every request comes from here and from nowhere else.
 *
 * @param agentId the caller's own agent id when they are an agent, otherwise null
 * @param actorId who to write into the audit trail (SEC-5), or null when the caller did not say
 */
public record AllocationPrincipal(long tenantId, Role role, Long agentId, String actorId) {
}
