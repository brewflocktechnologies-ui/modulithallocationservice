package com.javatechie.modulithallocationservice.chatallocation;

import com.javatechie.modulithallocationservice.chatallocation.domain.RejectionReason;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.slf4j.MDC;
import org.springframework.stereotype.Component;
import tools.jackson.databind.json.JsonMapper;

import java.util.LinkedHashMap;
import java.util.Map;

/**
 * OBS-1: exactly one INFO line per stored decision, as a JSON object so it can be parsed by any log pipeline. It carries
 * ids, modes, counts and timings only (SEC-3): never message content, never the raw idempotency key.
 */
@Component
public class DecisionLog {

    static final String LOGGER_NAME = "chatallocation.decision";

    private static final Logger LOG = LoggerFactory.getLogger(LOGGER_NAME);

    private final JsonMapper json;

    public DecisionLog(JsonMapper json) {
        this.json = json;
    }

    /**
     * @param selectedAgentId the agent the decision picked, or null
     * @param result          the decision outcome (ASSIGNED, QUEUED, NO_CAPACITY, ...)
     */
    void log(long decisionId, long tenantId, long inboxId, long conversationId, String mode, String result,
             DecisionTrace trace, Long selectedAgentId, long durationMs) {
        long lostRaces = trace.rejections().stream().filter(r -> r.reason() == RejectionReason.LOST_RACE).count();
        Map<String, Object> fields = new LinkedHashMap<>();
        fields.put("decisionId", decisionId);
        fields.put("tenantId", tenantId);
        fields.put("inboxId", inboxId);
        fields.put("conversationId", conversationId);
        fields.put("agentId", selectedAgentId);
        fields.put("mode", mode);
        fields.put("strategy", trace.strategyUsed());
        fields.put("result", result);
        fields.put("candidatesEvaluated", trace.candidatesEvaluated());
        fields.put("attempts", lostRaces + (selectedAgentId == null ? 0 : 1));
        fields.put("durationMs", durationMs);
        fields.put("correlationId", MDC.get("correlationId"));
        fields.put("idempotencyKeyHash", MDC.get("idempotencyKeyHash"));
        LOG.info(json.writeValueAsString(fields));
    }
}
