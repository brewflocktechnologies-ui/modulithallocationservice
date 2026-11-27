package com.javatechie.modulithallocationservice.chatallocation.domain;

import java.time.Instant;

/**
 * An agent that passed every eligibility filter; input to a strategy. {@code skillScore} is the agent's summed
 * proficiency in the skills the conversation needs (0 when skill routing does not apply).
 */
public record EligibleAgent(long agentId,
                            int activeChatCount,
                            int effectiveCapacity,
                            Instant lastAssignedAt,
                            int skillScore) {

    public EligibleAgent(long agentId, int activeChatCount, int effectiveCapacity, Instant lastAssignedAt) {
        this(agentId, activeChatCount, effectiveCapacity, lastAssignedAt, 0);
    }

    /** active_chat_count / effective_capacity, the BALANCED key (spec glossary). */
    public double utilization() {
        return (double) activeChatCount / effectiveCapacity;
    }
}
