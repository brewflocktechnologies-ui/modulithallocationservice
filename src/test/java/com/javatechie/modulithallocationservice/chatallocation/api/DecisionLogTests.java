package com.javatechie.modulithallocationservice.chatallocation.api;

import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import com.javatechie.modulithallocationservice.chatallocation.ChatAllocationService;
import com.javatechie.modulithallocationservice.chatallocation.ChatFixture;
import com.javatechie.modulithallocationservice.chatallocation.PostgresIntegrationTest;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.context.annotation.Import;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.web.context.WebApplicationContext;
import tools.jackson.databind.json.JsonMapper;

import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;

/** OBS-1: exactly one INFO line per decision, as JSON, with the listed fields and nothing sensitive. */
@Import(ChatFixture.class)
class DecisionLogTests extends PostgresIntegrationTest {

    @Autowired
    WebApplicationContext context;
    @Autowired
    CorrelationIdFilter correlationFilter;
    @Autowired
    ChatFixture fx;
    @Autowired
    ChatAllocationService service;
    @Autowired
    JsonMapper json;

    private final ListAppender<ILoggingEvent> appender = new ListAppender<>();
    private Logger logger;

    @BeforeEach
    void attach() {
        logger = (Logger) LoggerFactory.getLogger("chatallocation.decision");
        appender.start();
        logger.addAppender(appender);
    }

    @AfterEach
    void detach() {
        logger.detachAppender(appender);
        appender.stop();
    }

    @SuppressWarnings("unchecked")
    private Map<String, Object> parse(ILoggingEvent event) {
        return json.readValue(event.getFormattedMessage(), Map.class);
    }

    private List<ILoggingEvent> lines() {
        return List.copyOf(appender.list);
    }

    @Test
    void oneJsonLineWithAllTheFieldsPerDecisionAndNeverTheRawKey() throws Exception {
        long tenant = fx.tenant();
        long inbox = fx.inbox(tenant, null);
        long agent = fx.onlineAgent(tenant, inbox);
        long conversation = fx.openConversation(tenant, inbox);
        String key = UUID.randomUUID().toString();
        MockMvc mvc = MockMvcBuilders.webAppContextSetup(context).addFilters(correlationFilter).build();

        mvc.perform(post("/api/v1/conversations/" + conversation + "/assignment")
                .header("X-Tenant-Id", tenant).header("Idempotency-Key", key).header("X-Correlation-Id", "trace-77"));

        assertThat(lines()).hasSize(1);
        ILoggingEvent line = lines().get(0);
        assertThat(line.getLevel().toString()).isEqualTo("INFO");
        Map<String, Object> fields = parse(line);
        assertThat(fields).containsKeys("decisionId", "tenantId", "inboxId", "conversationId", "agentId", "mode",
                "strategy", "result", "candidatesEvaluated", "attempts", "durationMs", "correlationId",
                "idempotencyKeyHash");
        assertThat(((Number) fields.get("conversationId")).longValue()).isEqualTo(conversation);
        assertThat(((Number) fields.get("agentId")).longValue()).isEqualTo(agent);
        assertThat(fields.get("mode")).isEqualTo("NEW");
        assertThat(fields.get("result")).isEqualTo("ASSIGNED");
        assertThat(fields.get("strategy")).isEqualTo("BALANCED");
        assertThat(((Number) fields.get("attempts")).intValue()).isEqualTo(1);
        assertThat(fields.get("correlationId")).isEqualTo("trace-77");
        assertThat((String) fields.get("idempotencyKeyHash")).matches("[0-9a-f]{16}");
        assertThat(line.getFormattedMessage()).as("the raw key is never logged").doesNotContain(key);
        assertThat(fields.keySet()).as("SEC-3: no message content fields")
                .doesNotContain("message", "body", "text", "content");
    }

    @Test
    void aDirectCallHasNoCorrelationOrKeyAndARefusalIsLoggedToo() {
        long tenant = fx.tenant();
        long inbox = fx.inbox(tenant, null);
        long agent = fx.onlineAgent(tenant, inbox);
        fx.agentCapacity(tenant, agent, null, 1);
        service.allocate(tenant, fx.openConversation(tenant, inbox));
        appender.list.clear();

        service.allocate(tenant, fx.openConversation(tenant, inbox));      // refused: the agent is full

        assertThat(lines()).hasSize(1);
        Map<String, Object> fields = parse(lines().get(0));
        assertThat(fields.get("result")).isEqualTo("NO_CAPACITY");
        assertThat(fields.get("agentId")).isNull();
        assertThat(fields.get("correlationId")).isNull();
        assertThat(fields.get("idempotencyKeyHash")).isNull();
        assertThat(((Number) fields.get("attempts")).intValue()).isZero();
    }

    @Test
    void anAlreadyAssignedRequestChangesNothingSoItLogsNoDecision() {
        long tenant = fx.tenant();
        long inbox = fx.inbox(tenant, null);
        fx.onlineAgent(tenant, inbox);
        long conversation = fx.openConversation(tenant, inbox);
        service.allocate(tenant, conversation);
        appender.list.clear();

        service.allocate(tenant, conversation);

        assertThat(lines()).isEmpty();
    }
}
