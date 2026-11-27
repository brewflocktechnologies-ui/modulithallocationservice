package com.javatechie.modulithallocationservice.chatallocation;

import com.javatechie.modulithallocationservice.chatallocation.domain.Rejection;

import java.time.Instant;
import java.util.List;

/** A stored allocation decision, as returned by the status API so a refusal can be explained afterwards (FR-20). */
public record DecisionSummary(long id,
                              String mode,
                              String modeReason,
                              String outcome,
                              String strategyUsed,
                              List<Rejection> rejections,
                              Long selectedAgentId,
                              Long legacyAgentId,
                              Instant createdAt) {
}
