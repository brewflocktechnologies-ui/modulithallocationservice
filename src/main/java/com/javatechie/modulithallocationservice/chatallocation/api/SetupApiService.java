package com.javatechie.modulithallocationservice.chatallocation.api;

import com.javatechie.modulithallocationservice.chatallocation.api.SetupRequests.AgentRequest;
import com.javatechie.modulithallocationservice.chatallocation.api.SetupRequests.AgentSkillsRequest;
import com.javatechie.modulithallocationservice.chatallocation.api.SetupRequests.ConversationRequest;
import com.javatechie.modulithallocationservice.chatallocation.api.SetupRequests.ExclusionRequest;
import com.javatechie.modulithallocationservice.chatallocation.api.SetupRequests.InboxIdsRequest;
import com.javatechie.modulithallocationservice.chatallocation.api.SetupRequests.NameRequest;
import com.javatechie.modulithallocationservice.chatallocation.api.SetupRequests.PresenceRequest;
import com.javatechie.modulithallocationservice.chatallocation.api.SetupRequests.SkillLevel;
import com.javatechie.modulithallocationservice.chatallocation.application.AllocationProperties;
import com.javatechie.modulithallocationservice.chatallocation.application.TransactionRunner;
import com.javatechie.modulithallocationservice.chatallocation.persistence.SetupRepository;
import com.javatechie.modulithallocationservice.chatallocation.persistence.SetupRepository.AgentRow;
import com.javatechie.modulithallocationservice.chatallocation.persistence.SetupRepository.AgentSkill;
import com.javatechie.modulithallocationservice.chatallocation.persistence.SetupRepository.Membership;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.stereotype.Service;

import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.function.Supplier;
import java.util.stream.Collectors;

/**
 * Development setup of the stand-in reference data (tenant, inbox, agent, presence, skill, conversation). A future
 * agent and conversation module will own this data; until then these operations let a tester build a scenario over HTTP
 * instead of SQL. Everything is scoped to the tenant of the caller, except the creation of a tenant itself.
 */
@Service
public class SetupApiService {

    static final Set<String> PRESENCE = Set.of("ONLINE", "AWAY", "OFFLINE");
    static final Set<String> CONVERSATION_STATUS = Set.of("OPEN", "PENDING", "IN_PROGRESS", "SNOOZED", "RESOLVED", "CLOSED");
    private static final int MAX_NAME = 100;
    private static final int MAX_LEVEL = 10;
    private static final int MAX_LIST = 100;
    private static final int MAX_VALID_MINUTES = 1440;
    private static final String VALID_FOR_MESSAGE = "validForMinutes must be between 0 and 1440.";
    private static final String NULL_ID_MESSAGE = "inboxIds must not contain null.";

    private final SetupRepository repository;
    private final TransactionRunner runner;
    private final ProblemFactory problems;
    private final AllocationProperties properties;

    public SetupApiService(SetupRepository repository, TransactionRunner runner, ProblemFactory problems,
                           AllocationProperties properties) {
        this.repository = repository;
        this.runner = runner;
        this.problems = problems;
        this.properties = properties;
    }

    // ------------------------------------------------------------------ tenant, inbox, skill

    public ApiResponse createTenant(NameRequest request) {
        Optional<ApiResponse> bad = checkName(request == null ? null : request.name());
        if (bad.isPresent()) {
            return bad.get();
        }
        String name = request.name().trim();
        long id = repository.createTenant(name);
        return problems.ok(201, named(id, name));
    }

    public ApiResponse createInbox(long tenantId, NameRequest request) {
        return inTenant(tenantId, () -> {
            Optional<ApiResponse> bad = checkName(request == null ? null : request.name());
            if (bad.isPresent()) {
                return bad.get();
            }
            String name = request.name().trim();
            return problems.ok(201, named(repository.createInbox(tenantId, name), name));
        });
    }

    public ApiResponse listInboxes(long tenantId) {
        return inTenant(tenantId, () -> problems.ok(200, Map.of("inboxes",
                repository.inboxes(tenantId).stream().map(i -> named(i.id(), i.name())).toList())));
    }

    public ApiResponse createSkill(long tenantId, NameRequest request) {
        return inTenant(tenantId, () -> {
            Optional<ApiResponse> bad = checkName(request == null ? null : request.name());
            if (bad.isPresent()) {
                return bad.get();
            }
            String name = request.name().trim();
            try {
                return problems.ok(201, named(repository.createSkill(tenantId, name), name));
            } catch (DuplicateKeyException e) {
                return problems.problem(409, "already-exists", "Already exists",
                        "The tenant already has a skill with this name.");
            }
        });
    }

    public ApiResponse listSkills(long tenantId) {
        return inTenant(tenantId, () -> problems.ok(200, Map.of("skills",
                repository.skills(tenantId).stream().map(s -> named(s.id(), s.name())).toList())));
    }

    // ------------------------------------------------------------------ agents

    public ApiResponse createAgent(long tenantId, AgentRequest request) {
        return inTenant(tenantId, () -> {
            Optional<ApiResponse> bad = checkName(request == null ? null : request.name());
            if (bad.isPresent()) {
                return bad.get();
            }
            String presence = request.presence() == null ? "OFFLINE" : request.presence().trim().toUpperCase(Locale.ROOT);
            if (!PRESENCE.contains(presence)) {
                return problems.validation("presence must be one of ONLINE, AWAY, OFFLINE.");
            }
            if (hasNull(request.inboxIds())) {
                return problems.validation(NULL_ID_MESSAGE);
            }
            Set<Long> inboxIds = distinct(request.inboxIds());
            bad = checkInboxes(tenantId, inboxIds);
            if (bad.isPresent()) {
                return bad.get();
            }
            Optional<Integer> ahead = aheadSeconds(request.validForMinutes());
            if (ahead.isEmpty()) {
                return problems.validation(VALID_FOR_MESSAGE);
            }
            String name = request.name().trim();
            return runner.run("setup", status -> {
                long id = repository.createAgent(tenantId, name);
                repository.replaceMemberships(tenantId, id, inboxIds);
                Instant lastSeen = repository.upsertPresence(tenantId, id, presence, ahead.get());
                Map<String, Object> body = named(id, name);
                body.put("inboxIds", inboxIds);
                body.put("presence", presenceJson(presence, lastSeen));
                return problems.ok(201, body);
            });
        });
    }

    public ApiResponse listAgents(long tenantId) {
        return inTenant(tenantId, () -> {
            Map<Long, List<Long>> inboxesByAgent = repository.memberships(tenantId).stream()
                    .collect(Collectors.groupingBy(Membership::agentId,
                            Collectors.mapping(Membership::inboxId, Collectors.toList())));
            Map<Long, List<AgentSkill>> skillsByAgent = repository.agentSkills(tenantId).stream()
                    .collect(Collectors.groupingBy(AgentSkill::agentId));
            List<Map<String, Object>> agents = new ArrayList<>();
            for (AgentRow agent : repository.agents(tenantId)) {
                Map<String, Object> row = named(agent.id(), agent.name());
                row.put("presence", agent.presence() == null ? null : presenceJson(agent.presence(), agent.lastSeenAt()));
                row.put("inboxIds", inboxesByAgent.getOrDefault(agent.id(), List.of()));
                row.put("skills", skillsByAgent.getOrDefault(agent.id(), List.of()).stream()
                        .map(s -> skillJson(s.skillId(), s.level())).toList());
                agents.add(row);
            }
            return problems.ok(200, Map.of("agents", agents));
        });
    }

    public ApiResponse setMemberships(long tenantId, long agentId, InboxIdsRequest request) {
        return inTenant(tenantId, () -> {
            if (!repository.agentExists(tenantId, agentId)) {
                return agentNotFound();
            }
            if (request == null || request.inboxIds() == null) {
                return problems.validation("inboxIds is required (send [] to remove the agent from every inbox).");
            }
            if (hasNull(request.inboxIds())) {
                return problems.validation(NULL_ID_MESSAGE);
            }
            Set<Long> inboxIds = distinct(request.inboxIds());
            Optional<ApiResponse> bad = checkInboxes(tenantId, inboxIds);
            if (bad.isPresent()) {
                return bad.get();
            }
            runner.run("setup", status -> {
                repository.replaceMemberships(tenantId, agentId, inboxIds);
                return null;
            });
            return problems.ok(200, ordered("agentId", agentId, "inboxIds", inboxIds));
        });
    }

    /** Sets the presence and refreshes the heartbeat to now, which is what keeps an agent from going stale. */
    public ApiResponse setPresence(long tenantId, long agentId, PresenceRequest request) {
        return inTenant(tenantId, () -> {
            if (!repository.agentExists(tenantId, agentId)) {
                return agentNotFound();
            }
            String status = request == null || request.status() == null ? "" : request.status().trim().toUpperCase(Locale.ROOT);
            if (!PRESENCE.contains(status)) {
                return problems.validation("status must be one of ONLINE, AWAY, OFFLINE.");
            }
            Optional<Integer> ahead = aheadSeconds(request.validForMinutes());
            if (ahead.isEmpty()) {
                return problems.validation(VALID_FOR_MESSAGE);
            }
            Instant lastSeen = repository.upsertPresence(tenantId, agentId, status, ahead.get());
            return problems.ok(200, ordered("agentId", agentId, "presence", presenceJson(status, lastSeen)));
        });
    }

    public ApiResponse setSkills(long tenantId, long agentId, AgentSkillsRequest request) {
        return inTenant(tenantId, () -> {
            if (!repository.agentExists(tenantId, agentId)) {
                return agentNotFound();
            }
            if (request == null || request.skills() == null) {
                return problems.validation("skills is required (send [] to remove every skill).");
            }
            List<SkillLevel> requested = request.skills();
            Map<Long, Integer> levels = new LinkedHashMap<>();
            for (SkillLevel skill : requested) {
                if (skill == null || skill.skillId() == null || skill.level() == null
                        || skill.level() < 1 || skill.level() > MAX_LEVEL) {
                    return problems.validation("Every skill needs a skillId and a level from 1 to 10.");
                }
                levels.put(skill.skillId(), skill.level());
            }
            Set<Long> known = repository.existingSkills(tenantId, levels.keySet());
            if (!known.containsAll(levels.keySet())) {
                return problems.validation("Unknown skill id(s): " + missing(levels.keySet(), known) + ".");
            }
            List<AgentSkill> rows = levels.entrySet().stream()
                    .map(e -> new AgentSkill(agentId, e.getKey(), e.getValue())).toList();
            runner.run("setup", status -> {
                repository.replaceAgentSkills(tenantId, agentId, rows);
                return null;
            });
            return problems.ok(200, ordered("agentId", agentId, "skills", rows.stream()
                    .map(s -> skillJson(s.skillId(), s.level())).toList()));
        });
    }

    public ApiResponse addExclusion(long tenantId, long inboxId, long agentId, ExclusionRequest request) {
        return inTenant(tenantId, () -> {
            Optional<ApiResponse> missing = inboxAndAgent(tenantId, inboxId, agentId);
            if (missing.isPresent()) {
                return missing.get();
            }
            String reason = request == null || request.reason() == null ? null : request.reason().trim();
            if (reason != null && reason.length() > MAX_NAME) {
                return problems.validation("reason is at most 100 characters.");
            }
            repository.addExclusion(tenantId, inboxId, agentId, reason);
            Map<String, Object> body = new LinkedHashMap<>();
            body.put("inboxId", inboxId);
            body.put("agentId", agentId);
            body.put("reason", reason);
            return problems.ok(200, body);
        });
    }

    public ApiResponse removeExclusion(long tenantId, long inboxId, long agentId) {
        return inTenant(tenantId, () -> {
            Optional<ApiResponse> missing = inboxAndAgent(tenantId, inboxId, agentId);
            if (missing.isPresent()) {
                return missing.get();
            }
            int removed = repository.removeExclusion(tenantId, inboxId, agentId);
            return problems.ok(200, ordered("inboxId", inboxId, "agentId", agentId, "removed", removed));
        });
    }

    // ------------------------------------------------------------------ conversations

    public ApiResponse createConversation(long tenantId, ConversationRequest request) {
        return inTenant(tenantId, () -> {
            if (request == null || request.inboxId() == null) {
                return problems.validation("inboxId is required.");
            }
            if (!repository.inboxExists(tenantId, request.inboxId())) {
                return problems.problem(404, "inbox-not-found", "Inbox not found", "The inbox does not exist.");
            }
            if (hasNull(request.skillIds())) {
                return problems.validation("skillIds must not contain null.");
            }
            Set<Long> skillIds = distinct(request.skillIds());
            Set<Long> known = repository.existingSkills(tenantId, skillIds);
            if (!known.containsAll(skillIds)) {
                return problems.validation("Unknown skill id(s): " + missing(skillIds, known) + ".");
            }
            return runner.run("setup", status -> {
                long id = repository.createConversation(tenantId, request.inboxId(), request.lastCustomerMessageAt());
                repository.addConversationSkills(tenantId, id, skillIds);
                Map<String, Object> body = new LinkedHashMap<>();
                body.put("id", id);
                body.put("inboxId", request.inboxId());
                body.put("status", "OPEN");
                body.put("skillIds", skillIds);
                return problems.ok(201, body);
            });
        });
    }

    public ApiResponse listConversations(long tenantId, Long inboxId, String status, Integer limit) {
        return inTenant(tenantId, () -> {
            String wanted = status == null || status.isBlank() ? null : status.trim().toUpperCase(Locale.ROOT);
            if (wanted != null && !CONVERSATION_STATUS.contains(wanted)) {
                return problems.validation("status must be one of " + String.join(", ", CONVERSATION_STATUS.stream().sorted().toList()) + ".");
            }
            if (limit != null && (limit < 1 || limit > MAX_LIST)) {
                return problems.validation("limit must be between 1 and 100.");
            }
            int max = limit == null ? 50 : limit;
            List<Map<String, Object>> rows = repository.conversations(tenantId, inboxId, wanted, max).stream().map(c -> {
                Map<String, Object> row = new LinkedHashMap<>();
                row.put("id", c.id());
                row.put("inboxId", c.inboxId());
                row.put("status", c.status());
                row.put("assigneeAgentId", c.assigneeAgentId());
                row.put("createdAt", c.createdAt().toString());
                return row;
            }).toList();
            return problems.ok(200, Map.of("conversations", rows));
        });
    }

    // ------------------------------------------------------------------ helpers

    /** Runs {@code work} once the caller's tenant is known to exist; otherwise 404 instead of a foreign key failure. */
    private ApiResponse inTenant(long tenantId, Supplier<ApiResponse> work) {
        if (!repository.tenantExists(tenantId)) {
            return problems.problem(404, "tenant-not-found", "Tenant not found",
                    "The tenant of the caller does not exist. Create it first (SYSTEM role).");
        }
        return work.get();
    }

    private Optional<ApiResponse> checkName(String name) {
        if (name == null || name.isBlank()) {
            return Optional.of(problems.validation("name is required."));
        }
        if (name.trim().length() > MAX_NAME) {
            return Optional.of(problems.validation("name is at most 100 characters."));
        }
        return Optional.empty();
    }

    private Optional<ApiResponse> checkInboxes(long tenantId, Set<Long> inboxIds) {
        Set<Long> known = repository.existingInboxes(tenantId, inboxIds);
        return known.containsAll(inboxIds) ? Optional.empty()
                : Optional.of(problems.validation("Unknown inbox id(s): " + missing(inboxIds, known) + "."));
    }

    private Optional<ApiResponse> inboxAndAgent(long tenantId, long inboxId, long agentId) {
        if (!repository.inboxExists(tenantId, inboxId)) {
            return Optional.of(problems.problem(404, "inbox-not-found", "Inbox not found", "The inbox does not exist."));
        }
        return repository.agentExists(tenantId, agentId) ? Optional.empty() : Optional.of(agentNotFound());
    }

    private ApiResponse agentNotFound() {
        return problems.problem(404, "agent-not-found", "Agent not found", "The agent does not exist.");
    }

    /** validForMinutes as seconds; empty when it is outside 0 to 1440 (null means 0). */
    private static Optional<Integer> aheadSeconds(Integer validForMinutes) {
        int minutes = validForMinutes == null ? 0 : validForMinutes;
        return minutes < 0 || minutes > MAX_VALID_MINUTES ? Optional.empty() : Optional.of(minutes * 60);
    }

    private static boolean hasNull(List<Long> ids) {
        return ids != null && ids.stream().anyMatch(java.util.Objects::isNull);
    }

    /** A map that keeps its keys in the order given, so a response always reads the same way (Map.of does not). */
    private static Map<String, Object> ordered(Object... keysAndValues) {
        Map<String, Object> map = new LinkedHashMap<>();
        for (int i = 0; i < keysAndValues.length; i += 2) {
            map.put((String) keysAndValues[i], keysAndValues[i + 1]);
        }
        return map;
    }

    private static Map<String, Object> skillJson(long skillId, int level) {
        return ordered("skillId", skillId, "level", level);
    }

    /**
     * The presence of an agent, the same shape in every response. {@code fresh} says whether the heartbeat is recent
     * enough for the engine (allocation.presence.max-age); a heartbeat dated ahead with validForMinutes stays fresh.
     */
    private Map<String, Object> presenceJson(String status, Instant lastSeenAt) {
        boolean fresh = lastSeenAt != null
                && Duration.between(lastSeenAt, Instant.now()).compareTo(properties.getPresence().getMaxAge()) <= 0;
        return ordered("status", status, "lastSeenAt", lastSeenAt == null ? null : lastSeenAt.toString(), "fresh", fresh);
    }

    private static Set<Long> distinct(List<Long> ids) {
        Set<Long> set = new LinkedHashSet<>();
        if (ids != null) {
            ids.stream().filter(java.util.Objects::nonNull).forEach(set::add);
        }
        return set;
    }

    private static List<Long> missing(Set<Long> wanted, Set<Long> known) {
        return wanted.stream().filter(id -> !known.contains(id)).toList();
    }

    private static Map<String, Object> named(long id, String name) {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("id", id);
        body.put("name", name);
        return body;
    }
}
