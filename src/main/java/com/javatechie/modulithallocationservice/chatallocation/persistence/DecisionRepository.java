package com.javatechie.modulithallocationservice.chatallocation.persistence;

import com.javatechie.modulithallocationservice.chatallocation.DecisionSummary;
import com.javatechie.modulithallocationservice.chatallocation.domain.Rejection;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;
import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.json.JsonMapper;

import java.util.List;
import java.util.Optional;

/** The explainability trace: one row per decision, including shadow, preview and refused ones (spec section 2). */
@Repository
public class DecisionRepository {

    /**
     * @param mode LEGACY, SHADOW, NEW or PREVIEW
     * @param outcome ASSIGNED, QUEUED, NO_CAPACITY, NO_ELIGIBLE, QUEUE_FULL, ENGINE_DISABLED, SHADOW or PREVIEW
     */
    public record NewDecision(long tenantId, long inboxId, long conversationId, String mode, String modeReason,
                              String outcome, String strategyRequested, String strategyUsed,
                              int candidatesEvaluated, List<Rejection> rejections, Long selectedAgentId,
                              Long legacyAgentId, long durationMs) {
    }

    private static final TypeReference<List<Rejection>> REJECTIONS = new TypeReference<>() {
    };

    private final JdbcClient jdbc;
    private final JsonMapper json;

    public DecisionRepository(JdbcClient jdbc, JsonMapper json) {
        this.jdbc = jdbc;
        this.json = json;
    }

    public long insert(NewDecision d) {
        return jdbc.sql("""
                        INSERT INTO allocation_decision
                            (tenant_id, inbox_id, conversation_id, mode, mode_reason, outcome, strategy_requested,
                             strategy_used, candidates_evaluated, rejections, selected_agent_id, legacy_agent_id,
                             duration_ms)
                        VALUES (:tenantId, :inboxId, :conversationId, :mode, :modeReason, :outcome, :requested,
                                :used, :candidates, CAST(:rejections AS jsonb), :selected, :legacy, :durationMs)
                        RETURNING id
                        """)
                .param("tenantId", d.tenantId())
                .param("inboxId", d.inboxId())
                .param("conversationId", d.conversationId())
                .param("mode", d.mode())
                .param("modeReason", d.modeReason())
                .param("outcome", d.outcome())
                .param("requested", d.strategyRequested())
                .param("used", d.strategyUsed())
                .param("candidates", d.candidatesEvaluated())
                .param("rejections", json.writeValueAsString(d.rejections()))
                .param("selected", d.selectedAgentId())
                .param("legacy", d.legacyAgentId())
                .param("durationMs", (int) Math.min(d.durationMs(), Integer.MAX_VALUE))
                .query(Long.class)
                .list()
                .stream()
                .mapToLong(Long::longValue)
                .findFirst()
                .orElseThrow();
    }

    public Optional<DecisionSummary> latest(long tenantId, long conversationId) {
        return jdbc.sql("""
                        SELECT id, mode, mode_reason, outcome, strategy_used, rejections::text AS rejections,
                               selected_agent_id, legacy_agent_id, created_at
                          FROM allocation_decision
                         WHERE tenant_id = :tenantId AND conversation_id = :conversationId
                         ORDER BY id DESC LIMIT 1
                        """)
                .param("tenantId", tenantId)
                .param("conversationId", conversationId)
                .query((rs, n) -> new DecisionSummary(
                        rs.getLong("id"),
                        rs.getString("mode"),
                        rs.getString("mode_reason"),
                        rs.getString("outcome"),
                        rs.getString("strategy_used"),
                        json.readValue(rs.getString("rejections"), REJECTIONS),
                        (Long) rs.getObject("selected_agent_id"),
                        (Long) rs.getObject("legacy_agent_id"),
                        rs.getTimestamp("created_at").toInstant()))
                .optional();
    }
}
