package com.javatechie.modulithallocationservice.chatallocation.api;

import com.javatechie.modulithallocationservice.chatallocation.AssignmentView;
import com.javatechie.modulithallocationservice.chatallocation.application.AllocationProperties;
import com.javatechie.modulithallocationservice.chatallocation.persistence.AgentSnapshotRepository;
import com.javatechie.modulithallocationservice.chatallocation.persistence.AssignmentRepository;
import com.javatechie.modulithallocationservice.chatallocation.persistence.ConversationRepository;
import org.springframework.stereotype.Component;

import java.util.Map;
import java.util.Optional;
import java.util.OptionalInt;

/**
 * The access matrix of SEC-2 and the rate limits of SEC-4. Every method answers with the problem to return, or empty when
 * the caller may proceed. Reads are tenant-scoped like everything else, so a conversation of another tenant simply does
 * not exist here and falls through to the engine's 404 (SEC-1).
 */
@Component
public class AccessGuard {

    private final AllocationProperties.RateLimit limits;
    private final RateLimiter limiter = new RateLimiter(System::nanoTime);
    private final ProblemFactory problems;
    private final ConversationRepository conversations;
    private final AssignmentRepository assignments;
    private final AgentSnapshotRepository agents;

    public AccessGuard(AllocationProperties properties, ProblemFactory problems, ConversationRepository conversations,
                       AssignmentRepository assignments, AgentSnapshotRepository agents) {
        this.limits = properties.getRateLimit();
        this.problems = problems;
        this.conversations = conversations;
        this.assignments = assignments;
        this.agents = agents;
    }

    // ------------------------------------------------------------------ rate limits (SEC-4)

    /** API-1: 50 requests per second per tenant by default. */
    public Optional<ApiResponse> limitAllocate(AllocationPrincipal who) {
        return limit("allocate", who, limits.getAllocatePerSecond());
    }

    /** API-5 reads the whole candidate set, so it is limited more tightly. */
    public Optional<ApiResponse> limitPreview(AllocationPrincipal who) {
        return limit("preview", who, limits.getPreviewPerSecond());
    }

    private Optional<ApiResponse> limit(String name, AllocationPrincipal who, double perSecond) {
        if (!limits.isEnabled()) {
            return Optional.empty();
        }
        OptionalInt retryAfter = limiter.tryAcquire(name, who.tenantId(), perSecond);
        if (retryAfter.isEmpty()) {
            return Optional.empty();
        }
        ApiResponse tooMany = problems.problem(429, "rate-limited", "Too many requests",
                "The tenant exceeded " + perSecond + " " + name + " requests per second. Retry after the delay given.");
        return Optional.of(new ApiResponse(tooMany.status(), tooMany.body(), false, retryAfter.getAsInt()));
    }

    // ------------------------------------------------------------------ role matrix (SEC-2)

    /** API-1. An agent may allocate within their own inboxes and may not override the strategy. */
    public Optional<ApiResponse> allocate(AllocationPrincipal who, long conversationId, boolean strategyOverride) {
        if (who.role() != Role.AGENT) {
            return Optional.empty();
        }
        if (strategyOverride) {
            return Optional.of(forbidden("Only a supervisor or the system may override the strategy."));
        }
        return inOwnInbox(who, conversationId);
    }

    /** API-2 and snooze: an agent may only act on their own assignment. */
    public Optional<ApiResponse> release(AllocationPrincipal who, long conversationId) {
        if (who.role() != Role.AGENT) {
            return Optional.empty();
        }
        return ownsAssignment(who, assignments.findLatest(who.tenantId(), conversationId));
    }

    /**
     * API-3: an agent may hand over a conversation that is theirs; supervisors and above may move any. {@code force}
     * (skip presence and skills) is for supervisors and above only.
     */
    public Optional<ApiResponse> reassign(AllocationPrincipal who, long conversationId, boolean force) {
        if (who.role() != Role.AGENT) {
            return Optional.empty();
        }
        if (force) {
            return Optional.of(forbidden("Only a supervisor or the system may force a reassignment."));
        }
        return ownsAssignment(who, assignments.findActive(who.tenantId(), conversationId));
    }

    /** API-4 and reopen: conversations of the agent's own inboxes. */
    public Optional<ApiResponse> status(AllocationPrincipal who, long conversationId) {
        return who.role() == Role.AGENT ? inOwnInbox(who, conversationId) : Optional.empty();
    }

    /** API-5: supervisors and above. */
    public Optional<ApiResponse> preview(AllocationPrincipal who) {
        return who.role().isAtLeastSupervisor() ? Optional.empty()
                : Optional.of(forbidden("Previewing candidates needs a supervisor."));
    }

    /** API-6: an agent sees only their own capacity. */
    public Optional<ApiResponse> capacity(AllocationPrincipal who, long agentId) {
        if (who.role() == Role.AGENT && !Long.valueOf(agentId).equals(who.agentId())) {
            return Optional.of(forbidden("An agent can only read their own capacity."));
        }
        return Optional.empty();
    }

    /** API-7: tenant admins and the system. */
    public Optional<ApiResponse> retryQueue(AllocationPrincipal who) {
        return who.role() == Role.TENANT_ADMIN || who.role() == Role.SYSTEM ? Optional.empty()
                : Optional.of(forbidden("Retrying the dead-letter queue needs a tenant admin."));
    }

    /** API-8 and API-9: tenant admins only. */
    public Optional<ApiResponse> admin(AllocationPrincipal who) {
        return who.role() == Role.TENANT_ADMIN ? Optional.empty()
                : Optional.of(forbidden("Changing policies and capacity overrides needs a tenant admin."));
    }

    // ------------------------------------------------------------------ development setup API

    /** Creating a tenant is for the system only: a tenant is the unit of isolation itself. */
    public Optional<ApiResponse> setupTenant(AllocationPrincipal who) {
        return who.role() == Role.SYSTEM ? Optional.empty()
                : Optional.of(forbidden("Creating a tenant needs the SYSTEM role."));
    }

    /** Creating or changing inboxes, agents, skills and conversations: tenant admins and the system. */
    public Optional<ApiResponse> setupWrite(AllocationPrincipal who) {
        return who.role() == Role.TENANT_ADMIN || who.role() == Role.SYSTEM ? Optional.empty()
                : Optional.of(forbidden("Changing the setup data needs a tenant admin."));
    }

    /** Listing the setup data: supervisors and above. */
    public Optional<ApiResponse> setupRead(AllocationPrincipal who) {
        return who.role().isAtLeastSupervisor() ? Optional.empty()
                : Optional.of(forbidden("Listing the setup data needs a supervisor."));
    }

    // ------------------------------------------------------------------ helpers

    private Optional<ApiResponse> inOwnInbox(AllocationPrincipal who, long conversationId) {
        if (who.agentId() == null) {
            return Optional.of(forbidden("An agent token must carry an agent id."));
        }
        return conversations.find(who.tenantId(), conversationId)
                .filter(c -> !agents.isMember(who.tenantId(), who.agentId(), c.inboxId()))
                .map(c -> forbidden("The conversation belongs to an inbox this agent is not a member of."));
    }

    private Optional<ApiResponse> ownsAssignment(AllocationPrincipal who, Optional<AssignmentView> assignment) {
        if (who.agentId() == null) {
            return Optional.of(forbidden("An agent token must carry an agent id."));
        }
        return assignment.filter(a -> a.agentId() != who.agentId())
                .map(a -> forbidden("An agent can only act on their own assignment."));
    }

    private ApiResponse forbidden(String detail) {
        return problems.problem(403, "forbidden", "Forbidden", detail, Map.of());
    }
}
