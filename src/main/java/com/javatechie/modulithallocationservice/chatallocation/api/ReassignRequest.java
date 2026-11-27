package com.javatechie.modulithallocationservice.chatallocation.api;

/**
 * Body of API-3.
 *
 * @param force skips the presence filters only, never capacity (spec Q6)
 */
public record ReassignRequest(Long targetAgentId, Boolean force) {
}
