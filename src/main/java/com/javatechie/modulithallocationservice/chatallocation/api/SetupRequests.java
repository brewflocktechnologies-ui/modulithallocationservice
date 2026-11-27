package com.javatechie.modulithallocationservice.chatallocation.api;

import java.time.Instant;
import java.util.List;

/** Request bodies of the development setup API. */
public final class SetupRequests {

    private SetupRequests() {
    }

    /** A tenant, inbox or skill. */
    public record NameRequest(String name) {
    }

    /**
     * An agent; {@code presence} is ONLINE, AWAY or OFFLINE (default OFFLINE). {@code validForMinutes} (0 to 1440,
     * default 0) dates the heartbeat that far ahead so the agent is not read as stale after the presence max-age.
     */
    public record AgentRequest(String name, List<Long> inboxIds, String presence, Integer validForMinutes) {
    }

    public record InboxIdsRequest(List<Long> inboxIds) {
    }

    /** {@code validForMinutes}: see {@link AgentRequest}; a test aid so a hand-driven session does not go stale. */
    public record PresenceRequest(String status, Integer validForMinutes) {
    }

    public record SkillLevel(Long skillId, Integer level) {
    }

    public record AgentSkillsRequest(List<SkillLevel> skills) {
    }

    public record ExclusionRequest(String reason) {
    }

    /** A new OPEN conversation; {@code lastCustomerMessageAt} feeds the LONGEST_WAITING queue order. */
    public record ConversationRequest(Long inboxId, List<Long> skillIds, Instant lastCustomerMessageAt) {
    }
}
