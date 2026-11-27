package com.javatechie.modulithallocationservice.chatallocation.domain;

import java.util.List;

/**
 * A pure ranking function (FR-4): no database, no clock, no randomness, and it never commits
 * anything. The same input always yields the same order (FR-10).
 */
public interface AllocationStrategy {

    /** BALANCED, ROUND_ROBIN, LEAST_LOADED, ... */
    String id();

    /** Returns every eligible agent, best candidate first. */
    List<Candidate> rank(AllocationContext ctx, List<EligibleAgent> eligible);
}
