package com.javatechie.modulithallocationservice.chatallocation;

import com.javatechie.modulithallocationservice.chatallocation.application.FlagResolver;
import com.javatechie.modulithallocationservice.chatallocation.application.StrategyRegistry;
import com.javatechie.modulithallocationservice.chatallocation.application.TransactionRunner;
import com.javatechie.modulithallocationservice.chatallocation.persistence.AgentSnapshotRepository;
import com.javatechie.modulithallocationservice.chatallocation.persistence.CutoverRepository;
import com.javatechie.modulithallocationservice.chatallocation.persistence.FlagAuditRepository;
import com.javatechie.modulithallocationservice.chatallocation.persistence.PolicyRepository;
import com.javatechie.modulithallocationservice.chatallocation.persistence.PolicyRepository.PolicyRow;
import org.springframework.stereotype.Service;

import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.TreeSet;

/**
 * Policy and capacity-override administration (API-8, API-9). Every change is validated, written, and recorded in the
 * append-only flag audit in one transaction; the flag cache is cleared after it commits.
 */
@Service
public class AllocationAdminService {

    private static final Set<String> SCOPES = Set.of("TENANT", "TEAM", "INBOX");
    private static final Set<String> MODES = Set.of("LEGACY", "SHADOW", "NEW");

    private final TransactionRunner runner;
    private final PolicyRepository policies;
    private final FlagAuditRepository audit;
    private final CutoverRepository cutover;
    private final AgentSnapshotRepository snapshots;
    private final StrategyRegistry strategies;
    private final FlagResolver flags;

    public AllocationAdminService(TransactionRunner runner, PolicyRepository policies, FlagAuditRepository audit,
                                  CutoverRepository cutover, AgentSnapshotRepository snapshots,
                                  StrategyRegistry strategies, FlagResolver flags) {
        this.runner = runner;
        this.policies = policies;
        this.audit = audit;
        this.cutover = cutover;
        this.snapshots = snapshots;
        this.strategies = strategies;
        this.flags = flags;
    }

    // ------------------------------------------------------------------ API-8 policies

    public PolicyOutcome getPolicy(long tenantId, String scopeType, long scopeId) {
        return runner.run(status -> {
            Optional<PolicyOutcome> problem = checkScope(tenantId, scopeType, scopeId);
            if (problem.isPresent()) {
                return problem.get();
            }
            return policies.find(tenantId, scopeType, scopeId)
                    .<PolicyOutcome>map(row -> new PolicyOutcome.Found(view(row)))
                    .orElseGet(PolicyOutcome.NotConfigured::new);
        });
    }

    /** Replaces the policy at the scope with {@code desired}; fields left null are cleared. */
    public PolicyOutcome putPolicy(long tenantId, String scopeType, long scopeId, PolicyView desired, String actorId) {
        PolicyOutcome outcome = runner.run(status -> {
            Optional<PolicyOutcome> problem = checkScope(tenantId, scopeType, scopeId);
            if (problem.isPresent()) {
                return problem.get();
            }
            String invalid = validate(scopeType, desired);
            if (invalid != null) {
                return new PolicyOutcome.Invalid(invalid);
            }
            PolicyRow before = policies.find(tenantId, scopeType, scopeId).orElse(null);
            PolicyRow after = policies.upsert(tenantId, new PolicyRow(scopeType, scopeId, desired.strategy(),
                    desired.maxActiveChats(), desired.queueEnabled(), desired.skillRoutingEnabled(),
                    desired.engineMode(), desired.rolloutPercent(), desired.rolloutAllowlisted(), 0));
            recordChanges(tenantId, before, after, actorId);
            // FLAG-3: moving to NEW, or starting a percentage rollout, adopts the conversations that were assigned by
            // hand, so counters start correct.
            boolean movedToNew = "NEW".equals(after.engineMode())
                    && (before == null || !"NEW".equals(before.engineMode()));
            boolean startsRollout = after.rolloutPercent() != null && after.rolloutPercent() > 0
                    && (before == null || before.rolloutPercent() == null || before.rolloutPercent() == 0);
            int imported = 0;
            if (movedToNew || startsRollout) {
                imported = cutover.seedTenant(tenantId);
            }
            return new PolicyOutcome.Saved(view(after), imported);
        });
        if (outcome instanceof PolicyOutcome.Saved) {
            flags.invalidateTenant(tenantId);   // after commit; other instances follow within the cache TTL
        }
        return outcome;
    }

    private Optional<PolicyOutcome> checkScope(long tenantId, String scopeType, long scopeId) {
        if (!SCOPES.contains(scopeType)) {
            return Optional.of(new PolicyOutcome.Invalid(
                    "scopeType must be one of TENANT, TEAM, INBOX (the system scope is configured outside the API)."));
        }
        boolean exists = switch (scopeType) {
            case "TENANT" -> scopeId == tenantId;
            case "INBOX" -> policies.inboxExists(tenantId, scopeId);
            default -> policies.teamExists(tenantId, scopeId);
        };
        return exists ? Optional.empty() : Optional.of(new PolicyOutcome.ScopeNotFound());
    }

    /** @return the first problem found, or null when the policy is acceptable at that scope */
    private String validate(String scopeType, PolicyView p) {
        if (p.maxActiveChats() != null && (p.maxActiveChats() < 1 || p.maxActiveChats() > 99)) {
            return "maxActiveChats must be between 1 and 99.";    // CAP-1
        }
        if (p.strategy() != null && !strategies.knownIds().contains(p.strategy())) {
            return "strategy must be one of " + String.join(", ", new TreeSet<>(strategies.knownIds())) + ".";
        }
        if (p.engineMode() != null) {
            if (!MODES.contains(p.engineMode())) {
                return "engineMode must be one of LEGACY, SHADOW, NEW.";
            }
            if ("TEAM".equals(scopeType)) {
                return "engineMode can be set on a TENANT or an INBOX only.";
            }
        }
        if (p.rolloutPercent() != null) {
            if (p.rolloutPercent() < 0 || p.rolloutPercent() > 100) {
                return "rolloutPercent must be between 0 and 100.";
            }
            if (!"TENANT".equals(scopeType)) {
                return "rolloutPercent can be set on a TENANT only.";
            }
        }
        if (p.rolloutAllowlisted() != null && !"INBOX".equals(scopeType)) {
            return "rolloutAllowlisted can be set on an INBOX only.";
        }
        return null;
    }

    private void recordChanges(long tenantId, PolicyRow before, PolicyRow after, String actorId) {
        String scope = after.scopeType();
        long id = after.scopeId();
        change(tenantId, "strategy", scope, id, before == null ? null : before.strategy(), after.strategy(), actorId);
        change(tenantId, "max-active-chats", scope, id, before == null ? null : before.maxActiveChats(),
                after.maxActiveChats(), actorId);
        change(tenantId, "queue.enabled", scope, id, before == null ? null : before.queueEnabled(),
                after.queueEnabled(), actorId);
        change(tenantId, "skill-routing.enabled", scope, id, before == null ? null : before.skillRoutingEnabled(),
                after.skillRoutingEnabled(), actorId);
        change(tenantId, "engine.mode", scope, id, before == null ? null : before.engineMode(), after.engineMode(),
                actorId);
        change(tenantId, "engine.rollout-percent", scope, id, before == null ? null : before.rolloutPercent(),
                after.rolloutPercent(), actorId);
        change(tenantId, "engine.rollout-allowlisted", scope, id, before == null ? null : before.rolloutAllowlisted(),
                after.rolloutAllowlisted(), actorId);
    }

    private void change(long tenantId, String key, String scopeType, long scopeId, Object oldValue, Object newValue,
                        String actorId) {
        if (!Objects.equals(oldValue, newValue)) {
            audit.record(tenantId, key, scopeType, scopeId, oldValue == null ? null : oldValue.toString(),
                    newValue == null ? null : newValue.toString(), actorId);
        }
    }

    private static PolicyView view(PolicyRow row) {
        return new PolicyView(row.scopeType(), row.scopeId(), row.strategy(), row.maxActiveChats(),
                row.queueEnabled(), row.skillRoutingEnabled(), row.engineMode(), row.rolloutPercent(),
                row.rolloutAllowlisted(), row.version());
    }

    // ------------------------------------------------------------------ API-9 agent capacity overrides

    public CapacityOverrideOutcome getOverride(long tenantId, long agentId, Long inboxId) {
        return runner.run(status -> {
            Optional<CapacityOverrideOutcome> problem = checkAgentAndInbox(tenantId, agentId, inboxId);
            if (problem.isPresent()) {
                return problem.get();
            }
            return policies.findOverride(tenantId, agentId, inboxId)
                    .<CapacityOverrideOutcome>map(CapacityOverrideOutcome.Found::new)
                    .orElseGet(CapacityOverrideOutcome.NotConfigured::new);
        });
    }

    public CapacityOverrideOutcome putOverride(long tenantId, long agentId, Long inboxId, Integer maxActiveChats,
                                               String actorId) {
        if (maxActiveChats == null || maxActiveChats < 1 || maxActiveChats > 99) {
            return new CapacityOverrideOutcome.Invalid("maxActiveChats must be between 1 and 99.");   // CAP-1
        }
        return runner.run(status -> {
            Optional<CapacityOverrideOutcome> problem = checkAgentAndInbox(tenantId, agentId, inboxId);
            if (problem.isPresent()) {
                return problem.get();
            }
            Integer before = policies.findOverride(tenantId, agentId, inboxId).orElse(null);
            policies.upsertOverride(tenantId, agentId, inboxId, maxActiveChats);
            change(tenantId, overrideKey(inboxId), "AGENT", agentId, before, maxActiveChats, actorId);
            return new CapacityOverrideOutcome.Saved(maxActiveChats);
        });
    }

    public CapacityOverrideOutcome deleteOverride(long tenantId, long agentId, Long inboxId, String actorId) {
        return runner.run(status -> {
            Optional<CapacityOverrideOutcome> problem = checkAgentAndInbox(tenantId, agentId, inboxId);
            if (problem.isPresent()) {
                return problem.get();
            }
            Integer before = policies.findOverride(tenantId, agentId, inboxId).orElse(null);
            if (before == null) {
                return new CapacityOverrideOutcome.NotConfigured();
            }
            policies.deleteOverride(tenantId, agentId, inboxId);
            change(tenantId, overrideKey(inboxId), "AGENT", agentId, before, null, actorId);
            return new CapacityOverrideOutcome.Deleted();
        });
    }

    private Optional<CapacityOverrideOutcome> checkAgentAndInbox(long tenantId, long agentId, Long inboxId) {
        if (!snapshots.agentExists(tenantId, agentId)) {
            return Optional.of(new CapacityOverrideOutcome.AgentNotFound());
        }
        if (inboxId != null && !policies.inboxExists(tenantId, inboxId)) {
            return Optional.of(new CapacityOverrideOutcome.InboxNotFound());
        }
        return Optional.empty();
    }

    private static String overrideKey(Long inboxId) {
        return inboxId == null ? "agent-capacity.global" : "agent-capacity.inbox." + inboxId;
    }
}
