package com.javatechie.modulithallocationservice.chatallocation;

/**
 * Strategy, capacity, queue and rollout settings at one scope (spec entity AllocationPolicy). Every field except the
 * scope is null when it is not set at that level, so that a lower level (tenant, system default) applies.
 *
 * @param scopeType          TENANT, TEAM or INBOX (SYSTEM is configured outside the API)
 * @param engineMode         LEGACY, SHADOW or NEW; TENANT and INBOX scopes only
 * @param rolloutPercent     share of conversations (0 to 100) routed to NEW; TENANT scope only
 * @param rolloutAllowlisted whether the inbox may take part in a percentage rollout; INBOX scope only
 * @param version            number of times the policy has been written
 */
public record PolicyView(String scopeType,
                         long scopeId,
                         String strategy,
                         Integer maxActiveChats,
                         Boolean queueEnabled,
                         Boolean skillRoutingEnabled,
                         String engineMode,
                         Integer rolloutPercent,
                         Boolean rolloutAllowlisted,
                         long version) {
}
