package com.javatechie.modulithallocationservice.chatallocation.domain;

/** A ranked agent: lower score ranks first. */
public record Candidate(long agentId, double score, String rankReason) {
}
