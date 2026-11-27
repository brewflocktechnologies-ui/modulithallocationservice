package com.javatechie.modulithallocationservice.chatallocation.api;

/**
 * Body of API-8. The policy at the scope is replaced by this body: a field that is left out is cleared, so that a
 * lower level (tenant policy, system default) applies again.
 */
public record PolicyRequest(String strategy,
                            Integer maxActiveChats,
                            Boolean queueEnabled,
                            Boolean skillRoutingEnabled,
                            String engineMode,
                            Integer rolloutPercent,
                            Boolean rolloutAllowlisted) {
}
