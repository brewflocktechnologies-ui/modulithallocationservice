package com.javatechie.modulithallocationservice.chatallocation;

import java.util.List;

/**
 * One agent's workload: the counter is global across inboxes (CAP-3), the limit is per inbox.
 *
 * @param activeChatCount the agent's single global counter
 */
public record AgentCapacityView(long agentId, int activeChatCount, List<InboxCapacity> inboxes) {

    /** Limit and utilisation of the agent in one inbox. */
    public record InboxCapacity(long inboxId, int effectiveCapacity, int activeChatCount) {

        public double utilization() {
            return (double) activeChatCount / effectiveCapacity;
        }
    }
}
