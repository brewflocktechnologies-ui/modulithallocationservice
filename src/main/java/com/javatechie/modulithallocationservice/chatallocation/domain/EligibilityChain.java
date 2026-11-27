package com.javatechie.modulithallocationservice.chatallocation.domain;

import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.Set;

/**
 * FR-1: an ordered filter chain. Each agent stops at the first failing filter and that reason is
 * recorded: active, authorized, presence, presence freshness, routing exclusion, skills, capacity.
 * Membership (filter 2) is implied by the snapshot query and checked separately for reassign.
 * The skill filter only runs when the caller passes the skills the conversation needs.
 */
public final class EligibilityChain {

    private EligibilityChain() {
    }

    public record Result(List<EligibleAgent> eligible, List<Rejection> rejections) {
    }

    /** No skill requirement. */
    public static Result evaluate(List<AgentSnapshot> snapshots, Instant now, Duration maxPresenceAge,
                                  boolean ignorePresence) {
        return evaluate(snapshots, now, maxPresenceAge, ignorePresence, Set.of());
    }

    /**
     * @param ignorePresence skips the presence and skill filters only; used by a forced reassign (Q6). It never
     *                       bypasses capacity or a routing exclusion.
     * @param requiredSkills skills the conversation needs; an agent must hold every one of them. Empty means skill
     *                       routing does not apply.
     */
    public static Result evaluate(List<AgentSnapshot> snapshots, Instant now, Duration maxPresenceAge,
                                  boolean ignorePresence, Set<Long> requiredSkills) {
        List<EligibleAgent> eligible = new ArrayList<>();
        List<Rejection> rejections = new ArrayList<>();
        for (AgentSnapshot s : snapshots) {
            Optional<RejectionReason> rejected = firstFailure(s, now, maxPresenceAge, ignorePresence, requiredSkills);
            if (rejected.isPresent()) {
                rejections.add(new Rejection(s.agentId(), rejected.get()));
            } else {
                eligible.add(new EligibleAgent(s.agentId(), s.activeChatCount(), s.effectiveCapacity(),
                        s.lastAssignedAt(), skillScore(s, requiredSkills)));
            }
        }
        return new Result(eligible, rejections);
    }

    private static int skillScore(AgentSnapshot s, Set<Long> requiredSkills) {
        return requiredSkills.stream().mapToInt(skill -> s.skills().getOrDefault(skill, 0)).sum();
    }

    private static Optional<RejectionReason> firstFailure(AgentSnapshot s, Instant now, Duration maxAge,
                                                          boolean ignorePresence, Set<Long> requiredSkills) {
        if (!s.active()) {
            return Optional.of(RejectionReason.AGENT_INACTIVE);
        }
        if (!s.canReceiveChats()) {
            return Optional.of(RejectionReason.NOT_AUTHORIZED);
        }
        if (!ignorePresence) {
            Optional<RejectionReason> presence = presenceFailure(s, now, maxAge);
            if (presence.isPresent()) {
                return presence;
            }
        }
        if (s.excluded()) {
            return Optional.of(RejectionReason.EXCLUDED_BY_RULE);
        }
        if (!ignorePresence && !s.skills().keySet().containsAll(requiredSkills)) {
            return Optional.of(RejectionReason.SKILL_MISMATCH);
        }
        if (s.activeChatCount() >= s.effectiveCapacity()) {
            return Optional.of(RejectionReason.AT_CAPACITY);
        }
        return Optional.empty();
    }

    private static Optional<RejectionReason> presenceFailure(AgentSnapshot s, Instant now, Duration maxAge) {
        if (s.presence() == null || s.presence() == PresenceStatus.OFFLINE) {
            return Optional.of(RejectionReason.OFFLINE);
        }
        if (s.presence() == PresenceStatus.AWAY) {
            return Optional.of(RejectionReason.AWAY);
        }
        if (s.lastSeenAt() == null || Duration.between(s.lastSeenAt(), now).compareTo(maxAge) > 0) {
            return Optional.of(RejectionReason.PRESENCE_STALE);
        }
        return Optional.empty();
    }
}
