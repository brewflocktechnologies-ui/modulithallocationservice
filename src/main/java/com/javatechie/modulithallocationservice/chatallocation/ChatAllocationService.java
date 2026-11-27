package com.javatechie.modulithallocationservice.chatallocation;

import com.javatechie.modulithallocationservice.chatallocation.application.AllocationMetrics;
import com.javatechie.modulithallocationservice.chatallocation.application.AllocationProperties;
import com.javatechie.modulithallocationservice.chatallocation.application.FlagResolver;
import com.javatechie.modulithallocationservice.chatallocation.application.StrategyRegistry;
import com.javatechie.modulithallocationservice.chatallocation.application.TransactionRunner;
import com.javatechie.modulithallocationservice.chatallocation.domain.AgentSnapshot;
import com.javatechie.modulithallocationservice.chatallocation.domain.AllocationContext;
import com.javatechie.modulithallocationservice.chatallocation.domain.AllocationStrategy;
import com.javatechie.modulithallocationservice.chatallocation.domain.Candidate;
import com.javatechie.modulithallocationservice.chatallocation.domain.EligibilityChain;
import com.javatechie.modulithallocationservice.chatallocation.domain.EffectivePolicy;
import com.javatechie.modulithallocationservice.chatallocation.domain.EligibleAgent;
import com.javatechie.modulithallocationservice.chatallocation.domain.EngineMode;
import com.javatechie.modulithallocationservice.chatallocation.domain.ModeDecision;
import com.javatechie.modulithallocationservice.chatallocation.domain.Rejection;
import com.javatechie.modulithallocationservice.chatallocation.domain.RejectionReason;
import com.javatechie.modulithallocationservice.chatallocation.persistence.AgentSnapshotRepository;
import com.javatechie.modulithallocationservice.chatallocation.persistence.AgentStateRepository;
import com.javatechie.modulithallocationservice.chatallocation.persistence.AssignmentRepository;
import com.javatechie.modulithallocationservice.chatallocation.persistence.AuditRepository;
import com.javatechie.modulithallocationservice.chatallocation.persistence.ConversationRepository;
import com.javatechie.modulithallocationservice.chatallocation.persistence.ConversationRepository.ConversationRow;
import com.javatechie.modulithallocationservice.chatallocation.persistence.CutoverRepository;
import com.javatechie.modulithallocationservice.chatallocation.persistence.DecisionRepository;
import com.javatechie.modulithallocationservice.chatallocation.persistence.DecisionRepository.NewDecision;
import com.javatechie.modulithallocationservice.chatallocation.persistence.QueueRepository;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.stereotype.Service;
import org.springframework.transaction.TransactionStatus;

import java.time.Clock;
import java.time.Instant;
import java.sql.Savepoint;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Function;
import java.util.stream.Collectors;

/**
 * Public entry point of the chat allocation module: allocate, release and reassign a conversation.
 *
 * <p>Correctness comes from two database facts, not from application logic (spec section 7): the
 * conditional counter UPDATE (INV-1) and the partial unique index on ACTIVE assignments (INV-2).
 * Every operation locks the conversation row first (INV-7), so operations on one conversation are
 * serialised and a repeat allocation reports ALREADY_ASSIGNED instead of failing on the index.
 */
@Service
public class ChatAllocationService {

    private static final org.slf4j.Logger log = org.slf4j.LoggerFactory.getLogger(ChatAllocationService.class);

    /** Conversation statuses that consume capacity (CAP-4; names provisional until the real lifecycle exists). */
    private static final Set<String> ALLOCATABLE_STATUSES = Set.of("OPEN", "PENDING", "IN_PROGRESS");

    private static final int HISTORY_LIMIT = 20;

    private static final String SOURCE_API = "api";
    private static final String SOURCE_QUEUE = "queue";

    /** A tenant's waiting count and when it must be read from the database again. */
    private record Depth(AtomicLong waiting, Instant expires) {
    }

    private final Map<Long, Depth> depthCache = new ConcurrentHashMap<>();

    private final TransactionRunner runner;
    private final ConversationRepository conversations;
    private final AssignmentRepository assignments;
    private final AgentStateRepository states;
    private final AgentSnapshotRepository snapshots;
    private final QueueRepository queue;
    private final DecisionRepository decisions;
    private final AuditRepository audit;
    private final DecisionLog decisionLog;
    private final AllocationMetrics metrics;
    private final FlagResolver flags;
    private final StrategyRegistry strategies;
    private final AllocationProperties properties;
    private final Clock clock;
    private final ApplicationEventPublisher events;
    private final CutoverRepository cutover;
    /** Per tenant, the system flag epoch for which this instance last checked the cutover (FLAG-3). */
    private final Map<Long, Long> cutoverEpoch = new ConcurrentHashMap<>();

    public ChatAllocationService(TransactionRunner runner,
                                 ConversationRepository conversations,
                                 AssignmentRepository assignments,
                                 AgentStateRepository states,
                                 AgentSnapshotRepository snapshots,
                                 QueueRepository queue,
                                 DecisionRepository decisions,
                                 AuditRepository audit,
                                 DecisionLog decisionLog,
                                 AllocationMetrics metrics,
                                 FlagResolver flags,
                                 StrategyRegistry strategies,
                                 AllocationProperties properties,
                                 Clock clock,
                                 ApplicationEventPublisher events,
                                 CutoverRepository cutover) {
        this.runner = runner;
        this.conversations = conversations;
        this.assignments = assignments;
        this.states = states;
        this.snapshots = snapshots;
        this.queue = queue;
        this.decisions = decisions;
        this.audit = audit;
        this.decisionLog = decisionLog;
        this.metrics = metrics;
        this.flags = flags;
        this.strategies = strategies;
        this.properties = properties;
        this.clock = clock;
        this.events = events;
        this.cutover = cutover;
    }

    // ------------------------------------------------------------------ allocate

    public AllocationResult allocate(long tenantId, long conversationId) {
        return allocate(tenantId, conversationId, AllocateOptions.NONE);
    }

    public AllocationResult allocate(long tenantId, long conversationId, AllocateOptions options) {
        return metrics.observe("allocate",
                () -> {
                    seedAfterSystemChange(tenantId, conversationId);
                    return runner.run("allocate", status -> allocateInTransaction(tenantId, conversationId, options));
                },
                ChatAllocationService::describeAllocation);
    }

    /**
     * FLAG-3 for the moves that are not an API-8 call. A change of the system-wide flags (system mode, kill switch,
     * tenant allowlist) can put a tenant into NEW without any policy being written, so the conversations that were
     * assigned by hand while it was not in NEW must be adopted before its first request is served, or the agents' counters
     * would not know about them and capacity could be exceeded. It runs once per tenant after each change, in its own
     * transaction and before the allocation transaction takes the conversation lock (so it cannot deadlock with it).
     * Nothing happens until the system flags have changed while this instance was running.
     */
    void seedAfterSystemChange(long tenantId, long conversationId) {
        long epoch = flags.systemEpoch();
        if (epoch == 0 || cutoverEpoch.getOrDefault(tenantId, 0L) >= epoch) {
            return;
        }
        conversations.find(tenantId, conversationId).ifPresent(conversation -> {
            ModeDecision mode = flags.resolve(tenantId, conversation.inboxId(), conversationId);
            boolean inRollout = mode.mode() == EngineMode.NEW || mode.reason().startsWith("ROLLOUT")
                    || "INBOX_NOT_ALLOWLISTED".equals(mode.reason());
            if (inRollout) {
                int imported = runner.run("cutover", status -> cutover.seedTenant(tenantId));
                if (imported > 0) {
                    log.info("Cutover after a change of the system flags: adopted {} conversation(s) assigned by hand", imported);
                }
            }
            cutoverEpoch.merge(tenantId, epoch, Math::max);
        });
    }

    /** The rollout mode and result label an allocation ended as (spec section 11 metric labels). */
    private static AllocationMetrics.Outcome describeAllocation(AllocationResult result) {
        return switch (result) {
            case AllocationResult.Assigned r -> new AllocationMetrics.Outcome("NEW", "assigned");
            case AllocationResult.Queued r -> new AllocationMetrics.Outcome("NEW", "queued");
            case AllocationResult.QueueFull r -> new AllocationMetrics.Outcome("NEW", "queue_full");
            case AllocationResult.NoCapacity r -> new AllocationMetrics.Outcome("NEW", "no_capacity");
            case AllocationResult.NoEligibleAgent r -> new AllocationMetrics.Outcome("NEW", "no_eligible_agent");
            case AllocationResult.EngineDisabled r ->
                    new AllocationMetrics.Outcome(r.mode().name(), "engine_disabled");
            case AllocationResult.AlreadyAssigned r -> new AllocationMetrics.Outcome("NONE", "already_assigned");
            case AllocationResult.ConversationNotFound r ->
                    new AllocationMetrics.Outcome("NONE", "invalid_conversation");
            case AllocationResult.NotAllocatable r -> new AllocationMetrics.Outcome("NONE", "invalid_conversation");
        };
    }

    private static AllocationMetrics.Outcome describeRelease(ReleaseResult result) {
        return switch (result) {
            case ReleaseResult.Released r -> new AllocationMetrics.Outcome("NONE", "released");
            case ReleaseResult.AlreadyReleased r -> new AllocationMetrics.Outcome("NONE", "already_released");
            case ReleaseResult.NeverAssigned r -> new AllocationMetrics.Outcome("NONE", "invalid_conversation");
            case ReleaseResult.ConversationNotFound r -> new AllocationMetrics.Outcome("NONE", "invalid_conversation");
        };
    }

    private static AllocationMetrics.Outcome describeReassign(ReassignResult result) {
        return switch (result) {
            case ReassignResult.Reassigned r -> new AllocationMetrics.Outcome("NONE", "reassigned");
            case ReassignResult.Unchanged r -> new AllocationMetrics.Outcome("NONE", "unchanged");
            case ReassignResult.ConversationNotFound r -> new AllocationMetrics.Outcome("NONE", "invalid_conversation");
            case ReassignResult.AssignmentNotActive r -> new AllocationMetrics.Outcome("NONE", "assignment_not_active");
            case ReassignResult.TargetNotFound r -> new AllocationMetrics.Outcome("NONE", "invalid_conversation");
            case ReassignResult.TargetNotEligible r -> new AllocationMetrics.Outcome("NONE", "agent_not_eligible");
            case ReassignResult.TargetAtCapacity r -> new AllocationMetrics.Outcome("NONE", "target_at_capacity");
        };
    }

    private AllocationResult allocateInTransaction(long tenantId, long conversationId, AllocateOptions options) {
        long started = System.nanoTime();
        Optional<ConversationRow> found = lockConversation(tenantId, conversationId, "allocate");
        if (found.isEmpty()) {
            return new AllocationResult.ConversationNotFound();
        }
        ConversationRow conversation = found.get();
        if (!ALLOCATABLE_STATUSES.contains(conversation.status())) {
            return new AllocationResult.NotAllocatable(conversation.status());
        }
        return allocateChecked(conversation, options, Preference.of(options.preferredAgentId()), started);
    }

    private int positionCap() {
        return properties.getQueue().getPositionCap();
    }

    /** First lock of every operation (INV-7); the time it takes shows contention on a hot conversation. */
    private Optional<ConversationRow> lockConversation(long tenantId, long conversationId, String operation) {
        long begin = System.nanoTime();
        try {
            return conversations.lockForUpdate(tenantId, conversationId);
        } finally {
            metrics.lockWait(System.nanoTime() - begin, operation);
        }
    }

    /** Who a request would like to get, and whether it may only get them (a reopened conversation waits for its agent). */
    private record Preference(Long agentId, boolean exclusive) {
        static final Preference NONE = new Preference(null, false);

        static Preference of(Long agentId) {
            return new Preference(agentId, false);
        }
    }

    /** The order key a new queue row gets: conversation start, or the customer's last message (LONGEST_WAITING). */
    private Instant orderKey(ConversationRow conversation) {
        boolean byWaiting = properties.getQueue().getOrder() == AllocationProperties.QueueOrder.LONGEST_WAITING;
        return byWaiting && conversation.lastCustomerMessageAt() != null
                ? conversation.lastCustomerMessageAt() : conversation.createdAt();
    }

    /** Everything after the lock and the status check, shared by allocate and reopen. */
    private AllocationResult allocateChecked(ConversationRow conversation, AllocateOptions options,
                                             Preference preference, long started) {
        long tenantId = conversation.tenantId();
        long conversationId = conversation.id();
        // FLAG-4: an existing assignment is honoured before any engine, or mode, acts.
        Optional<AssignmentView> existing = assignments.findActive(tenantId, conversationId);
        if (existing.isPresent()) {
            return new AllocationResult.AlreadyAssigned(existing.get());
        }
        // Already waiting: report the place in line and never try to jump ahead of older conversations.
        Optional<QueueEntryView> waiting = queue.findLive(tenantId, conversationId);
        if (waiting.isPresent()) {
            return new AllocationResult.Queued(waiting.get(), queue.position(waiting.get(), positionCap()), null);
        }

        long inboxId = conversation.inboxId();
        // FLAG-1: the mode is resolved once, here, and recorded on the decision row.
        ModeDecision mode = flags.resolve(tenantId, inboxId, conversationId);
        if (mode.mode() != EngineMode.NEW) {
            return notEngineMode(conversation, mode, started);
        }

        Attempt attempt = tryAssign(conversation, mode, started, SOURCE_API, options, preference);
        if (attempt.assignment() != null) {
            return new AllocationResult.Assigned(attempt.assignment(), attempt.trace());
        }
        if (!queueEnabled(attempt.policy())) {
            String outcome = attempt.noEligibleAgent() ? "NO_ELIGIBLE" : "NO_CAPACITY";
            DecisionTrace trace = record(conversation, mode.mode().name(), mode.reason(), outcome, attempt.trace(),
                    null, started);
            return attempt.noEligibleAgent()
                    ? new AllocationResult.NoEligibleAgent(trace)
                    : new AllocationResult.NoCapacity(trace);
        }
        // FR-13: the queue row is written in the transaction that failed to reserve.
        if (queueDepth(tenantId) >= properties.getQueue().getMaxDepth()) {
            record(conversation, mode.mode().name(), mode.reason(), "QUEUE_FULL", attempt.trace(), null, started);
            return new AllocationResult.QueueFull();
        }
        Long waitFor = attempt.waitingForPreferred() ? preference.agentId() : null;
        Instant waitUntil = waitFor == null ? null : clock.instant().plus(properties.getQueue().getPreferredWait());
        QueueEntryView entry = queue.insert(tenantId, inboxId, conversationId, options.priority(),
                orderKey(conversation), waitFor, waitUntil);
        Depth depth = depthCache.get(tenantId);
        if (depth != null) {
            depth.waiting().incrementAndGet();   // count our own enqueue at once; the next refresh re-reads the database
        }
        DecisionTrace trace = record(conversation, mode.mode().name(), mode.reason(), "QUEUED", attempt.trace(),
                null, started);
        String reason = attempt.noEligibleAgent() ? "no_eligible" : "no_capacity";
        audit.record(tenantId, conversationId, "QUEUED", AuditRepository.API, null,
                Map.of("queueEntryId", entry.id(), "reason", reason));
        events.publishEvent(new ConversationQueued(tenantId, inboxId, conversationId, entry.id()));
        metrics.queued(reason);
        return new AllocationResult.Queued(entry, queue.position(entry, positionCap()), trace);
    }

    /**
     * LEGACY and SHADOW leave the committing write to the pre-existing allocator, which in this application means
     * manual assignment only, so nothing is assigned. SHADOW additionally ranks the inbox and records what the engine
     * would have chosen next to the conversation current (manual) assignee, writing no reservation (FLAG-2).
     */
    private AllocationResult notEngineMode(ConversationRow conversation, ModeDecision mode, long started) {
        DecisionTrace trace = new DecisionTrace(null, null, 0, List.of(), null);
        Long wouldChoose = null;
        String outcome = "ENGINE_DISABLED";
        if (mode.mode() == EngineMode.SHADOW) {
            Ranked ranking = rank(conversation.tenantId(), conversation.inboxId(), conversation.id(), AllocateOptions.NONE,
                    Preference.NONE);
            trace = new DecisionTrace(ranking.requestedStrategy(), ranking.strategy().id(),
                    ranking.candidates().size(), ranking.eligibility().rejections(), null);
            wouldChoose = ranking.candidates().stream().findFirst().map(Candidate::agentId).orElse(null);
            outcome = "SHADOW";
        }
        DecisionTrace recorded = record(conversation, mode.mode().name(), mode.reason(), outcome, trace, wouldChoose,
                started);
        return new AllocationResult.EngineDisabled(mode.mode(), mode.reason(), recorded.decisionId());
    }

    /** Writes the decision row for this request and returns the trace carrying its id (FR-20). */
    private DecisionTrace record(ConversationRow conversation, String mode, String modeReason, String outcome,
                                 DecisionTrace trace, Long selectedAgentId, long startedNanos) {
        long id = decisions.insert(new NewDecision(conversation.tenantId(), conversation.inboxId(), conversation.id(),
                mode, modeReason, outcome, trace.strategyRequested(), trace.strategyUsed(),
                trace.candidatesEvaluated(), trace.rejections(), selectedAgentId, conversation.assigneeAgentId(),
                (System.nanoTime() - startedNanos) / 1_000_000));
        decisionLog.log(id, conversation.tenantId(), conversation.inboxId(), conversation.id(), mode, outcome, trace,
                selectedAgentId, (System.nanoTime() - startedNanos) / 1_000_000);
        return trace.withDecisionId(id);
    }

    /**
     * Outcome of one reservation attempt round. {@code assignment} is null when nobody could be reserved;
     * {@code waitingForPreferred} says the only reason was an exclusive preference for an agent who is full.
     */
    private record Attempt(AssignmentView assignment, DecisionTrace trace, boolean noEligibleAgent,
                           boolean waitingForPreferred, EffectivePolicy policy) {
    }

    /**
     * Ranks the inbox agents and tries candidates in order until one reservation succeeds (FR-8). Shared by a
     * direct allocation and by the queue dispatcher, so both use the same strategy, reservation and rules. On success
     * the decision row is written before the assignment so the assignment can point at it.
     */
    private Attempt tryAssign(ConversationRow conversation, ModeDecision mode, long started, String source,
                              AllocateOptions options, Preference preference) {
        long tenantId = conversation.tenantId();
        long inboxId = conversation.inboxId();
        long conversationId = conversation.id();
        Ranked ranking = rank(tenantId, inboxId, conversationId, options, preference);
        AllocationStrategy strategy = ranking.strategy();
        String requested = ranking.requestedStrategy();
        List<Candidate> ranked = ranking.candidates();
        Map<Long, EligibleAgent> eligibleById = ranking.eligibility().eligible().stream()
                .collect(Collectors.toMap(EligibleAgent::agentId, Function.identity()));

        List<Rejection> rejections = new ArrayList<>(ranking.eligibility().rejections());
        int attempts = 0;
        // A failed reservation can still hold the counter row (AgentStateRepository.reserve), and the next candidate is
        // chosen by rank, not by agent id, so a failed attempt is undone before the next one (INV-7). Only needed when
        // there is a next attempt.
        Savepoint beforeAttempt = Math.min(ranked.size(), properties.getMaxCandidateAttempts()) > 1
                ? states.markAttempt() : null;
        for (Candidate candidate : ranked) {
            if (attempts == properties.getMaxCandidateAttempts()) {
                break;
            }
            attempts++;
            EligibleAgent agent = eligibleById.get(candidate.agentId());
            if (states.reserve(tenantId, agent.agentId(), agent.effectiveCapacity())) {
                DecisionTrace trace = record(conversation, mode.mode().name(), mode.reason(), "ASSIGNED",
                        new DecisionTrace(requested, strategy.id(), ranked.size(), List.copyOf(rejections), null),
                        agent.agentId(), started);
                AssignmentView assignment = assignments.insertActive(tenantId, inboxId, conversationId,
                        agent.agentId(), strategy.id(), trace.decisionId());
                conversations.setAssignee(tenantId, conversationId, agent.agentId());
                audit.record(tenantId, conversationId, "ASSIGNED", actorFor(source), null,
                        Map.of("assignmentId", assignment.id(), "agentId", agent.agentId(), "source", source));
                events.publishEvent(new ConversationAssigned(tenantId, inboxId, conversationId, assignment.id(),
                        agent.agentId(), source));
                metrics.success(strategy.id(), mode.mode().name(), source);
                metrics.utilization((double) (agent.activeChatCount() + 1) / agent.effectiveCapacity());
                return new Attempt(assignment, trace, false, false, ranking.policy());
            }
            if (beforeAttempt != null) {
                states.abandonAttempt(beforeAttempt);
            }
            metrics.retry("lost_race");
            rejections.add(new Rejection(agent.agentId(), RejectionReason.LOST_RACE));
        }
        DecisionTrace trace = new DecisionTrace(requested, strategy.id(), ranked.size(), rejections, null);
        boolean noEligible = ranked.isEmpty() && !ranking.waitingForPreferred() && !allRejectedForCapacity(rejections);
        return new Attempt(null, trace, noEligible, ranking.waitingForPreferred(), ranking.policy());
    }

    private static String actorFor(String source) {
        return SOURCE_QUEUE.equals(source) ? AuditRepository.QUEUE : AuditRepository.API;
    }

    /**
     * FR-16 depth of a tenant's queue, counted in the database at most once per {@code allocation.queue.depth-cache-ttl}.
     * Counting on every enqueue was one of the most expensive statements in the load test and grows with the queue.
     */
    private long queueDepth(long tenantId) {
        Instant now = clock.instant();
        Depth cached = depthCache.get(tenantId);
        if (cached == null || !now.isBefore(cached.expires())) {
            cached = new Depth(new AtomicLong(queue.liveDepth(tenantId)), now.plus(properties.getQueue().getDepthCacheTtl()));
            depthCache.put(tenantId, cached);
        }
        return cached.waiting().get();
    }

    /** Queue on/off: inbox policy, then tenant policy, then {@code allocation.queue.enabled}. */
    private boolean queueEnabled(EffectivePolicy policy) {
        return policy.queueEnabled() != null ? policy.queueEnabled() : properties.getQueue().isEnabled();
    }

    // ------------------------------------------------------------------ queue processing (used by QueueDispatcher)

    /**
     * Serves one claimed queue row through the same allocation path as a direct request (FR-14), in its own
     * transaction that starts, like every other operation, by locking the conversation (INV-7).
     */
    QueueOutcome processQueued(QueueEntryView entry) {
        long tenantId = entry.tenantId();
        return runner.run("queue.process", status -> {
            Optional<ConversationRow> found = lockConversation(tenantId, entry.conversationId(), "queue.process");
            boolean gone = found.isEmpty() || !ALLOCATABLE_STATUSES.contains(found.get().status());
            if (gone || assignments.findActive(tenantId, entry.conversationId()).isPresent()) {
                queue.markCancelled(entry.id());   // closed while waiting, or assigned by someone else
                audit.record(tenantId, entry.conversationId(), "QUEUE_CANCELLED", AuditRepository.QUEUE,
                        Map.of("queueEntryId", entry.id()), null);
                return QueueOutcome.CANCELLED;
            }
            // FLAG-3: a tenant moved back out of NEW leaves its waiting rows alone until it returns or they are cancelled.
            ModeDecision mode = flags.resolve(tenantId, entry.inboxId(), entry.conversationId());
            if (mode.mode() != EngineMode.NEW) {
                queue.releaseClaims(List.of(entry.id()));
                return QueueOutcome.SKIPPED;
            }
            // a reopened conversation is held for its previous agent until preferred_until (Q3)
            Preference preference = new Preference(entry.preferredAgentId(), entry.stickyAt(clock.instant()));
            Attempt attempt = tryAssign(found.get(), mode, System.nanoTime(), SOURCE_QUEUE,
                    new AllocateOptions(null, entry.priority(), null), preference);
            if (attempt.assignment() != null) {
                queue.markAssigned(entry.id());
                return QueueOutcome.ASSIGNED;
            }
            // FR-15: exponential backoff 1, 2, 4, 8, 16 then 30 s (capped)
            long backoffSeconds = Math.min(30L, 1L << Math.min(entry.attempts(), 5));
            String next = queue.recordFailedAttempt(entry.id(), properties.getQueue().getMaxAttempts(), backoffSeconds);
            if ("FAILED".equals(next)) {
                audit.record(tenantId, entry.conversationId(), "QUEUE_FAILED", AuditRepository.QUEUE,
                        Map.of("queueEntryId", entry.id()), Map.of("attempts", entry.attempts() + 1));
                metrics.queueFailed();
                return QueueOutcome.FAILED;
            }
            return QueueOutcome.DEFERRED;
        });
    }

    /** API-7: dead-lettered rows return to PENDING with attempts reset; the dispatcher picks them up. */
    public int retryFailed(long tenantId, Long inboxId) {
        return runner.run("queue.retry", status -> {
            List<Long> revived = queue.retryFailed(tenantId, inboxId);
            revived.forEach(conversationId -> audit.record(tenantId, conversationId, "QUEUE_RETRIED",
                    AuditRepository.API, Map.of("status", "FAILED"), Map.of("status", "PENDING")));
            return revived.size();
        });
    }

    /** FR-15: waiting conversations that no longer consume capacity are cancelled, each with an audit row. */
    int cancelObsoleteQueued() {
        return runner.run("queue.sweep", status -> {
            List<QueueRepository.Cancelled> cancelled = queue.cancelObsolete();
            cancelled.forEach(c -> audit.record(c.tenantId(), c.conversationId(), "QUEUE_CANCELLED",
                    AuditRepository.QUEUE, Map.of("status", "PENDING"), Map.of("status", "CANCELLED")));
            return cancelled.size();
        });
    }

    /** Eligibility filters plus the configured strategy's ordering; shared by allocate and preview. */
    private record Ranked(String requestedStrategy, AllocationStrategy strategy,
                          EligibilityChain.Result eligibility, List<Candidate> candidates, EffectivePolicy policy,
                          boolean waitingForPreferred) {
    }

    /** The inbox members, and the skills the conversation needs when skill routing is on for the inbox (FR-1 filter 7). */
    private record Members(List<AgentSnapshot> agents, Set<Long> requiredSkills) {
    }

    private Members loadMembers(long tenantId, long inboxId, long conversationId, EffectivePolicy policy) {
        List<AgentSnapshot> agents = snapshots.loadInboxMembers(tenantId, inboxId,
                properties.getDefault().getMaxActiveChats(), properties.getAgentCapacity().isEnabled());
        Set<Long> required = policy.skillRouting()
                ? snapshots.requiredSkills(tenantId, conversationId) : Set.of();
        if (!required.isEmpty()) {
            Map<Long, Map<Long, Integer>> skills = snapshots.memberSkills(tenantId, inboxId);
            agents = agents.stream().map(a -> a.withSkills(skills.getOrDefault(a.agentId(), Map.of()))).toList();
        }
        return new Members(agents, required);
    }

    private Ranked rank(long tenantId, long inboxId, long conversationId, AllocateOptions options,
                        Preference preference) {
        Instant now = clock.instant();
        EffectivePolicy policy = snapshots.findEffectivePolicy(tenantId, inboxId);
        Members members = loadMembers(tenantId, inboxId, conversationId, policy);
        EligibilityChain.Result eligibility = EligibilityChain.evaluate(members.agents(), now,
                properties.getPresence().getMaxAge(), false, members.requiredSkills());
        String requested = options.strategyOverride() != null ? options.strategyOverride()
                : policy.strategy() != null ? policy.strategy() : properties.getStrategy();
        AllocationStrategy strategy = strategies.resolve(requested);
        List<Candidate> candidates = strategy.rank(
                new AllocationContext(tenantId, inboxId, conversationId, now), eligibility.eligible());
        boolean waiting = false;
        if (preference.agentId() != null) {
            long preferred = preference.agentId();
            List<Candidate> ordered = candidates;
            Optional<Candidate> first = ordered.stream().filter(c -> c.agentId() == preferred).findFirst();
            if (!preference.exclusive()) {
                candidates = first.map(c -> promote(ordered, c)).orElse(ordered);
            } else if (first.isPresent()) {
                candidates = List.of(first.get());
            } else if (eligibility.rejections().stream()
                    .anyMatch(r -> r.agentId() == preferred && r.reason() == RejectionReason.AT_CAPACITY)) {
                candidates = List.of();   // their turn will come as soon as they free a slot; until then the row waits
                waiting = true;
            }                              // rejected for any other reason: no point waiting, anyone may take it
        }
        return new Ranked(requested, strategy, eligibility, candidates, policy, waiting);
    }

    private static List<Candidate> promote(List<Candidate> candidates, Candidate preferred) {
        List<Candidate> reordered = new ArrayList<>(candidates.size());
        reordered.add(preferred);
        candidates.stream().filter(c -> c != preferred).forEach(reordered::add);
        return reordered;
    }

    // ------------------------------------------------------------------ read side (API-4, API-5, API-6)

    /** Current allocation state and the last {@value #HISTORY_LIMIT} assignment episodes (API-4). */
    public StatusResult status(long tenantId, long conversationId) {
        return runner.run(status -> {
            Optional<ConversationRow> conversation = conversations.find(tenantId, conversationId);
            if (conversation.isEmpty()) {
                return new StatusResult.ConversationNotFound();
            }
            List<AssignmentView> history = assignments.history(tenantId, conversationId, HISTORY_LIMIT);
            AssignmentView active = history.stream().filter(AssignmentView::isActive).findFirst().orElse(null);
            DecisionSummary lastDecision = decisions.latest(tenantId, conversationId).orElse(null);
            if (active != null) {
                return new StatusResult.Status("ASSIGNED", active, history, null, lastDecision);
            }
            // FR-11: QUEUED and FAILED are derived from the queue rows, never stored on the conversation
            Optional<QueueEntryView> waiting = queue.findLive(tenantId, conversationId);
            if (waiting.isPresent()) {
                QueueEntryView entry = waiting.get();
                return new StatusResult.Status("QUEUED", null, history, new StatusResult.QueueInfo(
                        queue.position(entry, positionCap()), entry.enqueuedAt(), entry.status(), entry.attempts()), lastDecision);
            }
            Optional<QueueEntryView> deadLettered = queue.findLatest(tenantId, conversationId)
                    .filter(entry -> "FAILED".equals(entry.status()));
            if (deadLettered.isPresent()) {
                QueueEntryView entry = deadLettered.get();
                return new StatusResult.Status("FAILED", null, history,
                        new StatusResult.QueueInfo(null, entry.enqueuedAt(), entry.status(), entry.attempts()),
                        lastDecision);
            }
            // FR-11: PARKED is a snoozed conversation whose last episode ended because of the snooze; history[0] names the
            // agent it will come back to
            boolean parked = "SNOOZED".equals(conversation.get().status()) && !history.isEmpty()
                    && ReleaseReason.SNOOZED.name().equals(history.get(0).releaseReason());
            return new StatusResult.Status(parked ? "PARKED" : "UNASSIGNED", null, history, null, lastDecision);
        });
    }

    /** Ranked candidates and every rejection reason, with no reservation and no side effect (API-5). */
    public PreviewResult preview(long tenantId, long conversationId) {
        return runner.run(status -> {
            Optional<ConversationRow> found = conversations.find(tenantId, conversationId);
            if (found.isEmpty()) {
                return new PreviewResult.ConversationNotFound();
            }
            if (!ALLOCATABLE_STATUSES.contains(found.get().status())) {
                return new PreviewResult.NotAllocatable(found.get().status());
            }
            Ranked ranking = rank(tenantId, found.get().inboxId(), conversationId, AllocateOptions.NONE, Preference.NONE);
            // API-5 changes nothing but this explainability row (mode PREVIEW): no reservation, no queue entry.
            DecisionTrace trace = record(found.get(), "PREVIEW", "PREVIEW", "PREVIEW",
                    new DecisionTrace(ranking.requestedStrategy(), ranking.strategy().id(),
                            ranking.candidates().size(), ranking.eligibility().rejections(), null),
                    ranking.candidates().stream().findFirst().map(Candidate::agentId).orElse(null), System.nanoTime());
            return new PreviewResult.Preview(ranking.requestedStrategy(), ranking.strategy().id(),
                    ranking.candidates(), ranking.eligibility().rejections(), trace.decisionId());
        });
    }

    /** Effective capacity and utilisation of one agent in every inbox they belong to (API-6). */
    public Optional<AgentCapacityView> capacity(long tenantId, long agentId) {
        return runner.run(status -> {
            if (!snapshots.agentExists(tenantId, agentId)) {
                return Optional.empty();
            }
            List<AgentCapacityView.InboxCapacity> perInbox = snapshots
                    .capacityByInbox(tenantId, agentId, properties.getDefault().getMaxActiveChats(),
                            properties.getAgentCapacity().isEnabled());
            // the counter is global, so every row carries the same value
            int active = perInbox.stream().mapToInt(AgentCapacityView.InboxCapacity::activeChatCount)
                    .findFirst().orElse(0);
            return Optional.of(new AgentCapacityView(agentId, active, perInbox));
        });
    }

    /** Every member was eligible except for being full: that is a capacity problem, not an eligibility one. */
    private static boolean allRejectedForCapacity(List<Rejection> rejections) {
        return !rejections.isEmpty()
                && rejections.stream().allMatch(r -> r.reason() == RejectionReason.AT_CAPACITY);
    }

    // ------------------------------------------------------------------ release

    /** Idempotent: a second call returns the already RELEASED row and moves no counter (INV-5). */
    public ReleaseResult release(long tenantId, long conversationId, ReleaseReason reason) {
        return metrics.observe("release",
                () -> runner.run("release", status -> releaseInTransaction(tenantId, conversationId, reason)),
                ChatAllocationService::describeRelease);
    }

    private ReleaseResult releaseInTransaction(long tenantId, long conversationId, ReleaseReason reason) {
        if (lockConversation(tenantId, conversationId, "release").isEmpty()) {
            return new ReleaseResult.ConversationNotFound();
        }
        Optional<AssignmentView> released = assignments.releaseActive(tenantId, conversationId, reason.name());
        if (released.isPresent()) {
            // The counter drops only because this statement really transitioned an ACTIVE row.
            states.decrement(tenantId, released.get().agentId());
            conversations.setAssignee(tenantId, conversationId, null);
            if (reason == ReleaseReason.SNOOZED) {
                conversations.setStatus(tenantId, conversationId, "SNOOZED");   // PARKED: no capacity, agent remembered
            }
            AssignmentView gone = released.get();
            audit.record(tenantId, conversationId, "RELEASED", AuditRepository.API,
                    Map.of("assignmentId", gone.id(), "agentId", gone.agentId()), Map.of("reason", reason.name()));
            events.publishEvent(new AssignmentReleased(tenantId, gone.inboxId(), conversationId, gone.id(),
                    gone.agentId(), reason.name()));
            return new ReleaseResult.Released(released.get());
        }
        return assignments.findLatest(tenantId, conversationId)
                .<ReleaseResult>map(ReleaseResult.AlreadyReleased::new)
                .orElseGet(ReleaseResult.NeverAssigned::new);
    }

    // ------------------------------------------------------------------ snooze and reopen (FR-11 PARKED)

    /**
     * ASSIGNED to PARKED: the assignment is released with reason SNOOZED, the agent's slot is freed and the conversation
     * is marked SNOOZED, so it stops consuming capacity (CAP-4, Q9) but remembers whom it belongs to. Idempotent like release.
     */
    public ReleaseResult snooze(long tenantId, long conversationId) {
        return release(tenantId, conversationId, ReleaseReason.SNOOZED);
    }

    /**
     * PARKED (or RESOLVED) to ASSIGNED or QUEUED. The conversation is set OPEN again and offered to its previous agent;
     * if that agent is full it re-enters its queue at the head (priority {@code allocation.queue.reopen-priority}, original
     * age) and is held for that agent for {@code allocation.queue.preferred-wait}, after which anyone may take it (Q3).
     * An agent who is offline, inactive or excluded is not waited for.
     */
    public AllocationResult reopen(long tenantId, long conversationId) {
        return metrics.observe("reopen",
                () -> runner.run("reopen", status -> reopenInTransaction(tenantId, conversationId)),
                ChatAllocationService::describeAllocation);
    }

    private AllocationResult reopenInTransaction(long tenantId, long conversationId) {
        long started = System.nanoTime();
        Optional<ConversationRow> found = lockConversation(tenantId, conversationId, "reopen");
        if (found.isEmpty()) {
            return new AllocationResult.ConversationNotFound();
        }
        ConversationRow conversation = found.get();
        Optional<AssignmentView> active = assignments.findActive(tenantId, conversationId);
        if (active.isPresent()) {
            return new AllocationResult.AlreadyAssigned(active.get());
        }
        if (!Set.of("SNOOZED", "RESOLVED").contains(conversation.status())) {
            return new AllocationResult.NotAllocatable(conversation.status());
        }
        Long previousAgent = assignments.findLatest(tenantId, conversationId).map(AssignmentView::agentId).orElse(null);
        conversations.setStatus(tenantId, conversationId, "OPEN");
        ConversationRow reopened = new ConversationRow(tenantId, conversationId, conversation.inboxId(), "OPEN",
                conversation.createdAt(), null, conversation.lastCustomerMessageAt());
        AllocateOptions options = new AllocateOptions(null, properties.getQueue().getReopenPriority(), null);
        return allocateChecked(reopened, options, new Preference(previousAgent, previousAgent != null), started);
    }

    // ------------------------------------------------------------------ reassign

    /**
     * Moves the ACTIVE assignment to {@code targetAgentId} in one transaction (INV-6). The target's
     * capacity is never bypassed; {@code force} only skips the presence filters (spec Q6).
     */
    public ReassignResult reassign(long tenantId, long conversationId, long targetAgentId, boolean force) {
        return metrics.observe("reassign",
                () -> runner.run("reassign",
                        status -> reassignInTransaction(status, tenantId, conversationId, targetAgentId, force)),
                ChatAllocationService::describeReassign);
    }

    private ReassignResult reassignInTransaction(TransactionStatus status, long tenantId, long conversationId,
                                                 long targetAgentId, boolean force) {
        Optional<ConversationRow> found = lockConversation(tenantId, conversationId, "reassign");
        if (found.isEmpty()) {
            return new ReassignResult.ConversationNotFound();
        }
        if (!snapshots.agentExists(tenantId, targetAgentId)) {
            return new ReassignResult.TargetNotFound();
        }
        Optional<AssignmentView> active = assignments.findActive(tenantId, conversationId);
        if (active.isEmpty()) {
            return new ReassignResult.AssignmentNotActive();
        }
        AssignmentView current = active.get();
        if (current.agentId() == targetAgentId) {
            return new ReassignResult.Unchanged(current);
        }

        long inboxId = found.get().inboxId();
        // Q6: force skips the presence and skill filters, never capacity
        EffectivePolicy policy = snapshots.findEffectivePolicy(tenantId, inboxId);
        Members members = loadMembers(tenantId, inboxId, conversationId, policy);
        Optional<AgentSnapshot> target = members.agents().stream()
                .filter(s -> s.agentId() == targetAgentId)
                .findFirst();
        if (target.isEmpty()) {
            return new ReassignResult.TargetNotEligible(RejectionReason.NOT_MEMBER);
        }
        EligibilityChain.Result eligibility = EligibilityChain.evaluate(List.of(target.get()), clock.instant(),
                properties.getPresence().getMaxAge(), force, members.requiredSkills());
        if (!eligibility.rejections().isEmpty()) {
            RejectionReason reason = eligibility.rejections().get(0).reason();
            return reason == RejectionReason.AT_CAPACITY
                    ? new ReassignResult.TargetAtCapacity()
                    : new ReassignResult.TargetNotEligible(reason);
        }

        AssignmentView previous = assignments
                .releaseActive(tenantId, conversationId, ReleaseReason.REASSIGNED.name()).orElseThrow();
        // INV-6/INV-7: touch the two counter rows in ascending agent id so crossing reassigns cannot deadlock.
        int capacity = target.get().effectiveCapacity();
        boolean reserved;
        if (previous.agentId() < targetAgentId) {
            states.decrement(tenantId, previous.agentId());
            reserved = states.reserve(tenantId, targetAgentId, capacity);
        } else {
            reserved = states.reserve(tenantId, targetAgentId, capacity);
            if (reserved) {
                states.decrement(tenantId, previous.agentId());
            }
        }
        if (!reserved) {
            status.setRollbackOnly(); // all-or-nothing: the original agent keeps the conversation
            return new ReassignResult.TargetAtCapacity();
        }
        AssignmentView created = assignments.insertActive(tenantId, inboxId, conversationId, targetAgentId,
                current.strategy(), null);
        conversations.setAssignee(tenantId, conversationId, targetAgentId);
        audit.record(tenantId, conversationId, "REASSIGNED", AuditRepository.API,
                Map.of("assignmentId", previous.id(), "agentId", previous.agentId()),
                Map.of("assignmentId", created.id(), "agentId", targetAgentId));
        events.publishEvent(new ConversationReassigned(tenantId, inboxId, conversationId, previous.agentId(),
                targetAgentId, created.id()));   // the previous agent has a free slot now
        return new ReassignResult.Reassigned(previous, created);
    }
}
