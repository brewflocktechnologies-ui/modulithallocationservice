package com.javatechie.modulithallocationservice.chatallocation.domain;

/** The mode chosen for one request and the rule that chose it; both are stored on the decision row (FLAG-1). */
public record ModeDecision(EngineMode mode, String reason) {
}
