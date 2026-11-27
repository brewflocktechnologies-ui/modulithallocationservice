package com.javatechie.modulithallocationservice.chatallocation;

/**
 * Optional inputs of API-1.
 *
 * @param strategyOverride  a strategy id used instead of the configured one for this request (callers are checked by the
 *                          API layer: supervisors and the system only); null for the configured strategy
 * @param priority          queue priority if the conversation has to wait; higher is served first, 0 is the default
 * @param preferredAgentId  an agent to try first; the request still goes to the next candidate when they cannot take it
 */
public record AllocateOptions(String strategyOverride, int priority, Long preferredAgentId) {

    public static final AllocateOptions NONE = new AllocateOptions(null, 0, null);
}
