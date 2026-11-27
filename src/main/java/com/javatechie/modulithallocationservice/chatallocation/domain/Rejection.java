package com.javatechie.modulithallocationservice.chatallocation.domain;

/** One rejected agent and the single reason (SEC-3: ids and codes only, never content). */
public record Rejection(long agentId, RejectionReason reason) {
}
