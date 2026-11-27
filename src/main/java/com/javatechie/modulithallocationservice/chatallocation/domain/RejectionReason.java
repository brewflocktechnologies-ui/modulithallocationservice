package com.javatechie.modulithallocationservice.chatallocation.domain;

/** Why an agent was not chosen (spec FR-1 filter reasons plus the race outcome of FR-8). */
public enum RejectionReason {
    AGENT_INACTIVE,
    NOT_MEMBER,
    NOT_AUTHORIZED,
    OFFLINE,
    AWAY,
    PRESENCE_STALE,
    EXCLUDED_BY_RULE,
    SKILL_MISMATCH,
    AT_CAPACITY,
    LOST_RACE
}
