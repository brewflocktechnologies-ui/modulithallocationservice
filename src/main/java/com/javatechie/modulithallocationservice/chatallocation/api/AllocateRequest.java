package com.javatechie.modulithallocationservice.chatallocation.api;

/**
 * Optional body of API-1. A {@code tenantId} (or any other unknown field) in the body is ignored: the tenant comes from
 * the authenticated principal only (SEC-1).
 */
public record AllocateRequest(String strategyOverride, Integer priority, Long preferredAgentId) {
}
