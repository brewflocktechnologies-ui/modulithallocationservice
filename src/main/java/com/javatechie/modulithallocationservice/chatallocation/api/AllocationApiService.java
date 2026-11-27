package com.javatechie.modulithallocationservice.chatallocation.api;

import com.javatechie.modulithallocationservice.chatallocation.AgentCapacityView;
import com.javatechie.modulithallocationservice.chatallocation.AllocateOptions;
import com.javatechie.modulithallocationservice.chatallocation.application.AllocationProperties;
import com.javatechie.modulithallocationservice.chatallocation.application.StrategyRegistry;
import com.javatechie.modulithallocationservice.chatallocation.AllocationAdminService;
import com.javatechie.modulithallocationservice.chatallocation.CapacityOverrideOutcome;
import com.javatechie.modulithallocationservice.chatallocation.DecisionSummary;
import com.javatechie.modulithallocationservice.chatallocation.PolicyOutcome;
import com.javatechie.modulithallocationservice.chatallocation.PolicyView;
import com.javatechie.modulithallocationservice.chatallocation.AllocationResult;
import com.javatechie.modulithallocationservice.chatallocation.AssignmentView;
import com.javatechie.modulithallocationservice.chatallocation.ChatAllocationService;
import com.javatechie.modulithallocationservice.chatallocation.PreviewResult;
import com.javatechie.modulithallocationservice.chatallocation.ReassignResult;
import com.javatechie.modulithallocationservice.chatallocation.ReleaseReason;
import com.javatechie.modulithallocationservice.chatallocation.ReleaseResult;
import com.javatechie.modulithallocationservice.chatallocation.StatusResult;
import com.javatechie.modulithallocationservice.chatallocation.domain.Candidate;
import com.javatechie.modulithallocationservice.chatallocation.domain.Rejection;
import com.javatechie.modulithallocationservice.chatallocation.domain.RejectionReason;
import org.slf4j.MDC;
import org.springframework.stereotype.Service;

import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;

/**
 * Turns engine outcomes into HTTP statuses and bodies (spec sections 9 and 11) and wraps the mutating
 * operations in the idempotency protocol. Error bodies carry ids and reason codes only (SEC-3).
 */
@Service
public class AllocationApiService {

    static final String OP_ALLOCATE = "ALLOCATE";
    static final String OP_RELEASE = "RELEASE";
    static final String OP_REASSIGN = "REASSIGN";
    static final String OP_QUEUE_RETRY = "QUEUE_RETRY";
    static final String OP_SNOOZE = "SNOOZE";
    static final String OP_REOPEN = "REOPEN";
    static final int MAX_PRIORITY = 1000;

    /** Reasons a caller may give; REASSIGNED and SNOOZED are set by the engine itself. */
    private static final Set<String> CALLER_RELEASE_REASONS =
            Set.of("RESOLVED", "CLOSED", "MANUAL", "AGENT_OFFLINE", "TRANSFERRED");

    private final ChatAllocationService engine;
    private final AllocationAdminService admin;
    private final IdempotencyService idempotency;
    private final ProblemFactory problems;
    private final StrategyRegistry strategies;
    private final AllocationProperties properties;

    public AllocationApiService(ChatAllocationService engine, AllocationAdminService admin,
                                IdempotencyService idempotency, ProblemFactory problems,
                                StrategyRegistry strategies, AllocationProperties properties) {
        this.properties = properties;
        this.strategies = strategies;
        this.engine = engine;
        this.admin = admin;
        this.idempotency = idempotency;
        this.problems = problems;
    }

    // ------------------------------------------------------------------ API-1 allocate

    /** The Idempotency-Key is required here (spec Q5). */
    public ApiResponse allocate(long tenantId, long conversationId, String idempotencyKey, String correlationId) {
        return allocate(tenantId, conversationId, null, idempotencyKey, correlationId);
    }

    public ApiResponse allocate(long tenantId, long conversationId, AllocateRequest request, String idempotencyKey,
                                String correlationId) {
        if (idempotencyKey == null) {
            return problems.validation("The Idempotency-Key header is required.");
        }
        Optional<ApiResponse> badKey = keyProblem(idempotencyKey);
        if (badKey.isPresent()) {
            return badKey.get();
        }
        AllocateOptions options = AllocateOptions.NONE;
        if (request != null) {
            int priority = request.priority() == null ? 0 : request.priority();
            if (priority < 0 || priority > MAX_PRIORITY) {
                return problems.validation("priority must be between 0 and " + MAX_PRIORITY + ".");
            }
            // an unknown name is a mistake (400); a known strategy that is switched off falls back to BALANCED like a
            // policy does (FR-9), recorded as requested and used on the decision
            if (request.strategyOverride() != null && !strategies.knownIds().contains(request.strategyOverride())) {
                return problems.validation("strategyOverride must be one of "
                        + new java.util.TreeSet<>(strategies.knownIds()) + ".");
            }
            if (request.preferredAgentId() != null && engine.capacity(tenantId, request.preferredAgentId()).isEmpty()) {
                return problems.problem(404, "agent-not-found", "Agent not found",
                        "The preferred agent does not exist.");
            }
            options = new AllocateOptions(request.strategyOverride(), priority, request.preferredAgentId());
        }
        Map<String, Object> hashed = new HashMap<>();
        // only options that were really given are hashed, so a request without a body keeps the hash it always had
        if (options.strategyOverride() != null) {
            hashed.put("strategyOverride", options.strategyOverride());
        }
        if (options.priority() != 0) {
            hashed.put("priority", options.priority());
        }
        if (options.preferredAgentId() != null) {
            hashed.put("preferredAgentId", options.preferredAgentId());
        }
        AllocateOptions chosen = options;
        // OBS-1: the log carries a hash of the key, never the key itself
        MDC.put("idempotencyKeyHash", RequestHasher.hash("KEY", 0, Map.of("key", idempotencyKey)).substring(0, 16));
        try {
            return idempotency.execute(tenantId, idempotencyKey, OP_ALLOCATE,
                    RequestHasher.hash(OP_ALLOCATE, conversationId, hashed),
                    () -> render(engine.allocate(tenantId, conversationId, chosen), conversationId, correlationId),
                    () -> committedAssignment(tenantId, conversationId, correlationId));
        } finally {
            MDC.remove("idempotencyKeyHash");
        }
    }

    /** Crash recovery: an assignment that committed before the record was completed is returned, not redone. */
    private Optional<ApiResponse> committedAssignment(long tenantId, long conversationId, String correlationId) {
        if (engine.status(tenantId, conversationId) instanceof StatusResult.Status status && status.active() != null) {
            return Optional.of(problems.ok(201, assignedBody(conversationId, status.active(), null, correlationId)));
        }
        return Optional.empty();
    }

    private ApiResponse render(AllocationResult result, long conversationId, String correlationId) {
        return switch (result) {
            case AllocationResult.Assigned a ->
                    problems.ok(201, assignedBody(conversationId, a.assignment(), a.decision(), correlationId));
            case AllocationResult.AlreadyAssigned a -> problems.problem(409, "already-assigned",
                    "Already assigned", "The conversation already has an active assignment.",
                    Map.of("assignment", assignmentJson(a.assignment())));
            case AllocationResult.NoEligibleAgent n -> problems.problem(409, "no-eligible-agent",
                    "No eligible agent", "No member of the inbox can take this conversation.",
                    Map.of("state", "UNASSIGNED", "rejections", rejectionsJson(n.decision().rejections()),
                            "decisionId", n.decision().decisionId()));
            case AllocationResult.NoCapacity n -> problems.problem(409, "no-capacity",
                    "No capacity",
                    n.decision().rejections().stream().anyMatch(r -> r.reason() == RejectionReason.LOST_RACE)
                            ? "Concurrent requests took the free slots first; retry with a new Idempotency-Key."
                            : "Every eligible agent is at capacity.",
                    Map.of("state", "UNASSIGNED", "rejections", rejectionsJson(n.decision().rejections()),
                            "decisionId", n.decision().decisionId()));
            case AllocationResult.EngineDisabled d -> problems.problem(409, "engine-disabled",
                    "Allocation engine not active",
                    "The allocation engine is not assigning conversations here (" + d.mode() + ", " + d.reason() + ").",
                    Map.of("mode", d.mode().name(), "reason", d.reason(), "decisionId", d.decisionId()));
            case AllocationResult.Queued q -> problems.ok(202, queuedBody(conversationId, q, correlationId));
            case AllocationResult.QueueFull f -> {
                ApiResponse full = problems.problem(503, "queue-full", "Queue full",
                        "The tenant's allocation queue is full. Retry later.");
                yield new ApiResponse(full.status(), full.body(), false, 5);
            }
            case AllocationResult.ConversationNotFound c -> conversationNotFound();
            case AllocationResult.NotAllocatable n -> problems.problem(422, "conversation-not-allocatable",
                    "Conversation not allocatable", "A conversation in this status does not consume capacity.",
                    Map.of("conversationStatus", n.conversationStatus()));
        };
    }

    /** A place at the cap means "this far back or further" (allocation.queue.position-cap). */
    private void markIfCapped(Map<String, Object> json, Integer position) {
        if (position != null && position >= properties.getQueue().getPositionCap()) {
            json.put("positionIsLowerBound", true);
        }
    }

    private Map<String, Object> queuedBody(long conversationId, AllocationResult.Queued queued, String correlationId) {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("conversationId", conversationId);
        body.put("state", "QUEUED");
        body.put("assignment", null);
        Map<String, Object> place = new LinkedHashMap<>();
        place.put("position", queued.position());
        markIfCapped(place, queued.position());
        place.put("enqueuedAt", queued.entry().enqueuedAt().toString());
        body.put("queue", place);
        if (queued.decision() != null) {
            body.put("decisionId", queued.decision().decisionId());
        }
        body.put("correlationId", correlationId);
        return body;
    }

    private Map<String, Object> assignedBody(long conversationId, AssignmentView assignment,
                                             com.javatechie.modulithallocationservice.chatallocation.DecisionTrace trace,
                                             String correlationId) {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("conversationId", conversationId);
        body.put("state", "ASSIGNED");
        body.put("assignment", assignmentJson(assignment));
        body.put("queue", null);
        if (trace != null) {
            Map<String, Object> decision = new LinkedHashMap<>();
            decision.put("strategyRequested", trace.strategyRequested());
            decision.put("strategyUsed", trace.strategyUsed());
            decision.put("candidatesEvaluated", trace.candidatesEvaluated());
            decision.put("decisionId", trace.decisionId());
            body.put("decision", decision);
        }
        body.put("correlationId", correlationId);
        return body;
    }

    // ------------------------------------------------------------------ API-2 release

    public ApiResponse release(long tenantId, long conversationId, ReleaseRequest request, String idempotencyKey) {
        String reason = request == null || request.reason() == null ? "MANUAL" : request.reason();
        if (!CALLER_RELEASE_REASONS.contains(reason)) {
            return problems.validation("reason must be one of " + String.join(", ", new java.util.TreeSet<>(CALLER_RELEASE_REASONS)) + ".");
        }
        Optional<ApiResponse> badKey = optionalKeyProblem(idempotencyKey);
        if (badKey.isPresent()) {
            return badKey.get();
        }
        return idempotency.execute(tenantId, idempotencyKey, OP_RELEASE,
                RequestHasher.hash(OP_RELEASE, conversationId, Map.of("reason", reason)),
                () -> render(engine.release(tenantId, conversationId, ReleaseReason.valueOf(reason)), conversationId),
                Optional::empty);
    }

    private ApiResponse render(ReleaseResult result, long conversationId) {
        return switch (result) {
            case ReleaseResult.Released r -> problems.ok(200, releasedBody(conversationId, r.assignment()));
            case ReleaseResult.AlreadyReleased r -> problems.ok(200, releasedBody(conversationId, r.assignment()));
            case ReleaseResult.NeverAssigned n -> problems.problem(404, "assignment-not-found",
                    "Assignment not found", "The conversation has never been assigned.");
            case ReleaseResult.ConversationNotFound c -> conversationNotFound();
        };
    }

    private Map<String, Object> releasedBody(long conversationId, AssignmentView released) {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("conversationId", conversationId);
        body.put("state", "UNASSIGNED");
        body.put("assignment", assignmentJson(released));
        return body;
    }

    // ------------------------------------------------------------------ snooze and reopen (FR-11 PARKED)

    /** ASSIGNED to PARKED: frees the slot of the agent but remembers them. Idempotent. */
    public ApiResponse snooze(long tenantId, long conversationId, String idempotencyKey) {
        Optional<ApiResponse> badKey = optionalKeyProblem(idempotencyKey);
        if (badKey.isPresent()) {
            return badKey.get();
        }
        return idempotency.execute(tenantId, idempotencyKey, OP_SNOOZE,
                RequestHasher.hash(OP_SNOOZE, conversationId, Map.of()),
                () -> switch (engine.snooze(tenantId, conversationId)) {
                    case ReleaseResult.Released r -> problems.ok(200, parkedBody(conversationId, r.assignment()));
                    case ReleaseResult.AlreadyReleased r -> problems.ok(200, parkedBody(conversationId, r.assignment()));
                    case ReleaseResult.NeverAssigned n -> problems.problem(404, "assignment-not-found",
                            "Assignment not found", "The conversation has never been assigned.");
                    case ReleaseResult.ConversationNotFound c -> conversationNotFound();
                },
                Optional::empty);
    }

    private Map<String, Object> parkedBody(long conversationId, AssignmentView released) {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("conversationId", conversationId);
        body.put("state", "PARKED");
        body.put("preferredAgentId", released.agentId());
        body.put("assignment", assignmentJson(released));
        return body;
    }

    /** PARKED to ASSIGNED, or back to the head of the queue when the previous agent is full (Q3). */
    public ApiResponse reopen(long tenantId, long conversationId, String idempotencyKey, String correlationId) {
        Optional<ApiResponse> badKey = optionalKeyProblem(idempotencyKey);
        if (badKey.isPresent()) {
            return badKey.get();
        }
        return idempotency.execute(tenantId, idempotencyKey, OP_REOPEN,
                RequestHasher.hash(OP_REOPEN, conversationId, Map.of()),
                () -> render(engine.reopen(tenantId, conversationId), conversationId, correlationId),
                Optional::empty);
    }

    // ------------------------------------------------------------------ API-3 reassign

    public ApiResponse reassign(long tenantId, long conversationId, ReassignRequest request, String idempotencyKey) {
        if (request.targetAgentId() == null) {      // the body itself is mandatory, so request is never null
            return problems.validation("targetAgentId is required.");
        }
        Optional<ApiResponse> badKey = optionalKeyProblem(idempotencyKey);
        if (badKey.isPresent()) {
            return badKey.get();
        }
        boolean force = Boolean.TRUE.equals(request.force());
        long target = request.targetAgentId();
        Map<String, Object> hashed = new HashMap<>();
        hashed.put("targetAgentId", target);
        hashed.put("force", force);
        return idempotency.execute(tenantId, idempotencyKey, OP_REASSIGN,
                RequestHasher.hash(OP_REASSIGN, conversationId, hashed),
                () -> render(engine.reassign(tenantId, conversationId, target, force), conversationId),
                Optional::empty);
    }

    private ApiResponse render(ReassignResult result, long conversationId) {
        return switch (result) {
            case ReassignResult.Reassigned r -> {
                Map<String, Object> body = reassignedBody(conversationId, r.current());
                body.put("previous", assignmentJson(r.previous()));
                yield problems.ok(200, body);
            }
            case ReassignResult.Unchanged u -> problems.ok(200, reassignedBody(conversationId, u.current()));
            case ReassignResult.ConversationNotFound c -> conversationNotFound();
            case ReassignResult.AssignmentNotActive n -> problems.problem(409, "assignment-not-active",
                    "Assignment not active", "The conversation has no active assignment to move.");
            case ReassignResult.TargetNotFound t -> problems.problem(404, "agent-not-found",
                    "Agent not found", "The target agent does not exist.");
            case ReassignResult.TargetNotEligible t -> problems.problem(409, "agent-not-eligible",
                    "Agent not eligible", "The target agent cannot take this conversation.",
                    Map.of("reason", t.reason().name()));
            case ReassignResult.TargetAtCapacity t -> problems.problem(409, "target-at-capacity",
                    "Target at capacity", "The target agent has no free capacity; nothing was changed.");
        };
    }

    private Map<String, Object> reassignedBody(long conversationId, AssignmentView current) {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("conversationId", conversationId);
        body.put("state", "ASSIGNED");
        body.put("assignment", assignmentJson(current));
        return body;
    }

    // ------------------------------------------------------------------ API-4, API-5, API-6 reads

    public ApiResponse status(long tenantId, long conversationId) {
        return switch (engine.status(tenantId, conversationId)) {
            case StatusResult.Status s -> {
                Map<String, Object> body = new LinkedHashMap<>();
                body.put("conversationId", conversationId);
                body.put("state", s.state());
                if ("PARKED".equals(s.state())) {
                    body.put("preferredAgentId", s.history().get(0).agentId());
                }
                body.put("assignment", s.active() == null ? null : assignmentJson(s.active()));
                body.put("queue", s.queue() == null ? null : queueJson(s.queue()));
                body.put("history", s.history().stream().map(AllocationApiService::assignmentJson).toList());
                body.put("lastDecision", s.lastDecision() == null ? null : decisionJson(s.lastDecision()));
                yield problems.ok(200, body);
            }
            case StatusResult.ConversationNotFound c -> conversationNotFound();
        };
    }

    public ApiResponse candidates(long tenantId, long conversationId) {
        return switch (engine.preview(tenantId, conversationId)) {
            case PreviewResult.Preview p -> {
                Map<String, Object> body = new LinkedHashMap<>();
                body.put("conversationId", conversationId);
                body.put("strategyRequested", p.strategyRequested());
                body.put("strategyUsed", p.strategyUsed());
                body.put("candidates", p.candidates().stream().map(AllocationApiService::candidateJson).toList());
                body.put("rejections", rejectionsJson(p.rejections()));
                body.put("decisionId", p.decisionId());
                yield problems.ok(200, body);
            }
            case PreviewResult.ConversationNotFound c -> conversationNotFound();
            case PreviewResult.NotAllocatable n -> problems.problem(422, "conversation-not-allocatable",
                    "Conversation not allocatable", "A conversation in this status does not consume capacity.",
                    Map.of("conversationStatus", n.conversationStatus()));
        };
    }

    public ApiResponse agentCapacity(long tenantId, long agentId) {
        return engine.capacity(tenantId, agentId)
                .map(view -> problems.ok(200, capacityJson(view)))
                .orElseGet(() -> problems.problem(404, "agent-not-found", "Agent not found",
                        "The agent does not exist."));
    }

    // ------------------------------------------------------------------ API-7 queue retry

    /** Returns every dead-lettered (FAILED) row of the tenant, optionally one inbox, to the queue. */
    public ApiResponse retryQueue(long tenantId, Long inboxId, String idempotencyKey) {
        Optional<ApiResponse> badKey = optionalKeyProblem(idempotencyKey);
        if (badKey.isPresent()) {
            return badKey.get();
        }
        Map<String, Object> hashed = new HashMap<>();
        hashed.put("inboxId", inboxId);
        return idempotency.execute(tenantId, idempotencyKey, OP_QUEUE_RETRY,
                RequestHasher.hash(OP_QUEUE_RETRY, 0, hashed),
                () -> problems.ok(202, Map.of("retried", engine.retryFailed(tenantId, inboxId))),
                Optional::empty);
    }

    // ------------------------------------------------------------------ API-8 policies, API-9 agent overrides

    public ApiResponse getPolicy(long tenantId, String scopeType, long scopeId) {
        return render(admin.getPolicy(tenantId, scopeType.toUpperCase(Locale.ROOT), scopeId));
    }

    public ApiResponse putPolicy(long tenantId, String scopeType, long scopeId, PolicyRequest request,
                                 String actorId) {
        String type = scopeType.toUpperCase(Locale.ROOT);
        PolicyView desired = new PolicyView(type, scopeId, request.strategy(), request.maxActiveChats(),
                request.queueEnabled(), request.skillRoutingEnabled(), request.engineMode(),
                request.rolloutPercent(), request.rolloutAllowlisted(), 0);
        return render(admin.putPolicy(tenantId, type, scopeId, desired, actorId));
    }

    private ApiResponse render(PolicyOutcome outcome) {
        return switch (outcome) {
            case PolicyOutcome.Found f -> problems.ok(200, policyJson(f.policy(), null));
            case PolicyOutcome.Saved s -> problems.ok(200, policyJson(s.policy(), s.importedConversations()));
            case PolicyOutcome.NotConfigured n -> problems.problem(404, "policy-not-configured",
                    "Policy not configured", "No policy has been set at this scope.");
            case PolicyOutcome.ScopeNotFound n -> problems.problem(404, "scope-not-found", "Scope not found",
                    "The tenant, inbox or team does not exist.");
            case PolicyOutcome.Invalid i -> problems.validation(i.message());
        };
    }

    public ApiResponse getOverride(long tenantId, long agentId, Long inboxId) {
        return render(admin.getOverride(tenantId, agentId, inboxId));
    }

    public ApiResponse putOverride(long tenantId, long agentId, Long inboxId, OverrideRequest request,
                                   String actorId) {
        return render(admin.putOverride(tenantId, agentId, inboxId, request.maxActiveChats(), actorId));
    }

    public ApiResponse deleteOverride(long tenantId, long agentId, Long inboxId, String actorId) {
        return render(admin.deleteOverride(tenantId, agentId, inboxId, actorId));
    }

    private ApiResponse render(CapacityOverrideOutcome outcome) {
        return switch (outcome) {
            case CapacityOverrideOutcome.Found f -> problems.ok(200, Map.of("maxActiveChats", f.maxActiveChats()));
            case CapacityOverrideOutcome.Saved s -> problems.ok(200, Map.of("maxActiveChats", s.maxActiveChats()));
            case CapacityOverrideOutcome.Deleted d -> problems.ok(200, Map.of("deleted", true));
            case CapacityOverrideOutcome.NotConfigured n -> problems.problem(404, "capacity-override-not-found",
                    "Override not found", "The agent has no capacity override at that level.");
            case CapacityOverrideOutcome.AgentNotFound n -> problems.problem(404, "agent-not-found",
                    "Agent not found", "The agent does not exist.");
            case CapacityOverrideOutcome.InboxNotFound n -> problems.problem(404, "inbox-not-found",
                    "Inbox not found", "The inbox does not exist.");
            case CapacityOverrideOutcome.Invalid i -> problems.validation(i.message());
        };
    }

    // ------------------------------------------------------------------ helpers

    private static Map<String, Object> policyJson(PolicyView p, Integer imported) {
        Map<String, Object> json = new LinkedHashMap<>();
        json.put("scopeType", p.scopeType());
        json.put("scopeId", p.scopeId());
        json.put("strategy", p.strategy());
        json.put("maxActiveChats", p.maxActiveChats());
        json.put("queueEnabled", p.queueEnabled());
        json.put("skillRoutingEnabled", p.skillRoutingEnabled());
        json.put("engineMode", p.engineMode());
        json.put("rolloutPercent", p.rolloutPercent());
        json.put("rolloutAllowlisted", p.rolloutAllowlisted());
        json.put("version", p.version());
        if (imported != null) {
            json.put("importedConversations", imported);
        }
        return json;
    }

    private static Map<String, Object> decisionJson(DecisionSummary d) {
        Map<String, Object> json = new LinkedHashMap<>();
        json.put("id", d.id());
        json.put("mode", d.mode());
        json.put("modeReason", d.modeReason());
        json.put("outcome", d.outcome());
        json.put("strategyUsed", d.strategyUsed());
        json.put("rejections", rejectionsJson(d.rejections()));
        json.put("selectedAgentId", d.selectedAgentId());
        json.put("legacyAgentId", d.legacyAgentId());
        json.put("createdAt", d.createdAt().toString());
        return json;
    }

    private Map<String, Object> queueJson(StatusResult.QueueInfo queue) {
        Map<String, Object> json = new LinkedHashMap<>();
        json.put("status", queue.status());
        json.put("position", queue.position());
        markIfCapped(json, queue.position());
        json.put("enqueuedAt", queue.enqueuedAt().toString());
        json.put("attempts", queue.attempts());
        return json;
    }

    private ApiResponse conversationNotFound() {
        return problems.problem(404, "conversation-not-found", "Conversation not found",
                "No such conversation.");
    }

    private Optional<ApiResponse> optionalKeyProblem(String key) {
        return key == null ? Optional.empty() : keyProblem(key);
    }

    /** The Idempotency-Key must be a UUID (spec API-1). */
    private Optional<ApiResponse> keyProblem(String key) {
        try {
            UUID.fromString(key);
            return Optional.empty();
        } catch (IllegalArgumentException e) {
            return Optional.of(problems.validation("The Idempotency-Key header must be a UUID."));
        }
    }

    private static Map<String, Object> assignmentJson(AssignmentView a) {
        Map<String, Object> json = new LinkedHashMap<>();
        json.put("id", a.id());
        json.put("agentId", a.agentId());
        json.put("inboxId", a.inboxId());
        json.put("status", a.status());
        json.put("assignedAt", a.assignedAt().toString());
        json.put("releasedAt", a.releasedAt() == null ? null : a.releasedAt().toString());
        json.put("releaseReason", a.releaseReason());
        json.put("strategy", a.strategy());
        return json;
    }

    private static List<Map<String, Object>> rejectionsJson(List<Rejection> rejections) {
        return rejections.stream()
                .map(r -> Map.<String, Object>of("agentId", r.agentId(), "reason", r.reason().name()))
                .toList();
    }

    private static Map<String, Object> candidateJson(Candidate c) {
        Map<String, Object> json = new LinkedHashMap<>();
        json.put("agentId", c.agentId());
        json.put("score", c.score());
        json.put("rankReason", c.rankReason());
        return json;
    }

    private static Map<String, Object> capacityJson(AgentCapacityView view) {
        Map<String, Object> json = new LinkedHashMap<>();
        json.put("agentId", view.agentId());
        json.put("activeChatCount", view.activeChatCount());
        json.put("inboxes", view.inboxes().stream().map(i -> {
            Map<String, Object> inbox = new LinkedHashMap<>();
            inbox.put("inboxId", i.inboxId());
            inbox.put("effectiveCapacity", i.effectiveCapacity());
            inbox.put("utilization", i.utilization());
            return inbox;
        }).toList());
        return json;
    }
}
