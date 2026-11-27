package com.javatechie.modulithallocationservice.chatallocation.api;

import com.jayway.jsonpath.JsonPath;
import com.javatechie.modulithallocationservice.chatallocation.PostgresIntegrationTest;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.http.MediaType;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.web.context.WebApplicationContext;

import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;

/**
 * FR-9 for a per-request override: a strategy that exists but is switched off (allocation.strategies.enabled) falls back
 * to BALANCED, like a policy naming it does, and the decision records what was asked and what was used. A name that does
 * not exist is a mistake and is refused.
 */
@SpringBootTest(properties = {
        "allocation.strategies.enabled=BALANCED",
        "allocation.scheduling.enabled=false",
        "allocation.queue.enabled=false",
        "allocation.queue.dispatcher-enabled=false",
        "allocation.rate-limit.enabled=false"})
class StrategyOverrideFallbackTests extends PostgresIntegrationTest {

    @Autowired
    WebApplicationContext context;
    @Autowired
    CorrelationIdFilter correlationFilter;

    MockMvc mvc;
    long tenant;
    long inbox;

    private MockHttpServletResponse send(String path, long tenantId, String role, String body) throws Exception {
        var request = post(path).header("X-Tenant-Id", tenantId).header("X-Role", role)
                .header("Idempotency-Key", UUID.randomUUID().toString()).contentType(MediaType.APPLICATION_JSON);
        return mvc.perform(body == null ? request : request.content(body)).andReturn().getResponse();
    }

    private long create(String path, long tenantId, String role, String body) throws Exception {
        return ((Number) JsonPath.read(send(path, tenantId, role, body).getContentAsString(), "$.id")).longValue();
    }

    @BeforeEach
    void setUp() throws Exception {
        mvc = MockMvcBuilders.webAppContextSetup(context).addFilters(correlationFilter).build();
        tenant = create("/api/v1/setup/tenants", 0, "SYSTEM", "{\"name\":\"t\"}");
        inbox = create("/api/v1/setup/inboxes", tenant, "TENANT_ADMIN", "{\"name\":\"i\"}");
        create("/api/v1/setup/agents", tenant, "TENANT_ADMIN",
                "{\"name\":\"a\",\"presence\":\"ONLINE\",\"validForMinutes\":60,\"inboxIds\":[" + inbox + "]}");
    }

    private long conversation() throws Exception {
        return create("/api/v1/setup/conversations", tenant, "TENANT_ADMIN", "{\"inboxId\":" + inbox + "}");
    }

    @Test
    void aSwitchedOffStrategyFallsBackToBalancedAndTheDecisionSaysSo() throws Exception {
        MockHttpServletResponse response = send("/api/v1/conversations/" + conversation() + "/assignment", tenant,
                "SUPERVISOR", "{\"strategyOverride\":\"ROUND_ROBIN\"}");

        assertThat(response.getStatus()).isEqualTo(201);
        String body = response.getContentAsString();
        assertThat((String) JsonPath.read(body, "$.decision.strategyRequested")).isEqualTo("ROUND_ROBIN");
        assertThat((String) JsonPath.read(body, "$.decision.strategyUsed")).isEqualTo("BALANCED");
    }

    @Test
    void aStrategyThatDoesNotExistIsRefusedAndTheMessageListsTheKnownOnes() throws Exception {
        MockHttpServletResponse response = send("/api/v1/conversations/" + conversation() + "/assignment", tenant,
                "SUPERVISOR", "{\"strategyOverride\":\"NOPE\"}");

        assertThat(response.getStatus()).isEqualTo(400);
        assertThat((String) JsonPath.read(response.getContentAsString(), "$.detail"))
                .contains("BALANCED", "ROUND_ROBIN", "LEAST_LOADED", "SKILL_BASED", "WEIGHTED_ROUND_ROBIN");
    }
}
