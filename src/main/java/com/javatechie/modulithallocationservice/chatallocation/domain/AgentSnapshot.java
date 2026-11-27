package com.javatechie.modulithallocationservice.chatallocation.domain;

import java.time.Instant;
import java.util.Map;

/**
 * Everything the filter chain needs to know about one member of an inbox, read in a single
 * statement at decision time (FR-2). {@code presence} and {@code lastSeenAt} are null for an
 * agent that never reported presence. {@code excluded} is a routing rule (filter 6); {@code skills} maps a skill id to
 * the agent's proficiency and is only filled when skill routing applies to the request (filter 7).
 */
public record AgentSnapshot(long agentId,
                            boolean active,
                            boolean canReceiveChats,
                            PresenceStatus presence,
                            Instant lastSeenAt,
                            int activeChatCount,
                            int effectiveCapacity,
                            Instant lastAssignedAt,
                            boolean excluded,
                            Map<Long, Integer> skills) {

    /** An agent with no routing exclusion and no skills (the common case). */
    public AgentSnapshot(long agentId, boolean active, boolean canReceiveChats, PresenceStatus presence,
                         Instant lastSeenAt, int activeChatCount, int effectiveCapacity, Instant lastAssignedAt) {
        this(agentId, active, canReceiveChats, presence, lastSeenAt, activeChatCount, effectiveCapacity,
                lastAssignedAt, false, Map.of());
    }

    public AgentSnapshot withSkills(Map<Long, Integer> agentSkills) {
        return new AgentSnapshot(agentId, active, canReceiveChats, presence, lastSeenAt, activeChatCount,
                effectiveCapacity, lastAssignedAt, excluded, agentSkills);
    }
}
