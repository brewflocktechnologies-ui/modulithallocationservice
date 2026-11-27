package com.javatechie.modulithallocationservice.chatallocation;

import com.javatechie.modulithallocationservice.chatallocation.domain.Rejection;

import java.util.List;

/**
 * Explainability record of one allocation decision (FR-1, FR-9). {@code decisionId} is the id of the stored
 * {@code allocation_decision} row, or null while the trace has not been recorded yet.
 */
public record DecisionTrace(String strategyRequested,
                            String strategyUsed,
                            int candidatesEvaluated,
                            List<Rejection> rejections,
                            Long decisionId) {

    public DecisionTrace withDecisionId(long id) {
        return new DecisionTrace(strategyRequested, strategyUsed, candidatesEvaluated, rejections, id);
    }
}
