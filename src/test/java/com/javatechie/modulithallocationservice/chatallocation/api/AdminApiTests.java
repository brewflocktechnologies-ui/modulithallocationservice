package com.javatechie.modulithallocationservice.chatallocation.api;

import com.jayway.jsonpath.JsonPath;
import com.javatechie.modulithallocationservice.chatallocation.ChatAllocationService;
import com.javatechie.modulithallocationservice.chatallocation.ChatFixture;
import com.javatechie.modulithallocationservice.chatallocation.PostgresIntegrationTest;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.context.annotation.Import;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.web.context.WebApplicationContext;

import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;

/** API-8 (policies and flags per scope) and API-9 (per-agent capacity overrides), with their audit trail. */
@Import(ChatFixture.class)
class AdminApiTests extends PostgresIntegrationTest {

    private static final String PROBLEM = "urn:chatallocation:problem:";

    @Autowired
    WebApplicationContext context;
    @Autowired
    CorrelationIdFilter correlationFilter;
    @Autowired
    ChatFixture fx;
    @Autowired
    ChatAllocationService engine;
    @Autowired
    JdbcClient jdbc;

    MockMvc mvc;

    @BeforeEach
    void setUp() {
        mvc = MockMvcBuilders.webAppContextSetup(context).addFilters(correlationFilter).build();
    }

    private static String policyUrl(String scope, long id) {
        return "/api/v1/admin/allocation/policies/" + scope + "/" + id;
    }

    private MvcResult getPolicy(long tenant, String scope, long id) throws Exception {
        return mvc.perform(get(policyUrl(scope, id)).header("X-Tenant-Id", tenant)).andReturn();
    }

    private MvcResult putPolicy(long tenant, String scope, long id, String body, String actor) throws Exception {
        MockHttpServletRequestBuilder request = put(policyUrl(scope, id)).header("X-Tenant-Id", tenant)
                .contentType(MediaType.APPLICATION_JSON).content(body);
        if (actor != null) {
            request.header("X-Actor-Id", actor);
        }
        return mvc.perform(request).andReturn();
    }

    private static Object path(MvcResult result, String jsonPath) throws Exception {
        return JsonPath.read(result.getResponse().getContentAsString(), jsonPath);
    }

    private static void assertProblem(MvcResult result, int status, String suffix) throws Exception {
        assertThat(result.getResponse().getStatus()).isEqualTo(status);
        assertThat(path(result, "$.type")).isEqualTo(PROBLEM + suffix);
    }

    private static void assertInvalid(MvcResult result, String messagePart) throws Exception {
        assertProblem(result, 400, "validation-error");
        assertThat((String) path(result, "$.detail")).contains(messagePart);
    }

    // ------------------------------------------------------------------ API-8

    @Test
    void anUnsetScopeIsNotConfiguredAndAnUnknownScopeIsNotFound() throws Exception {
        long tenant = fx.tenant();
        long inbox = fx.inbox(tenant, 5L);
        long otherTenant = fx.tenant();
        long otherInbox = fx.inbox(otherTenant, null);

        assertProblem(getPolicy(tenant, "TENANT", tenant), 404, "policy-not-configured");
        assertProblem(getPolicy(tenant, "inbox", inbox), 404, "policy-not-configured");     // case-insensitive
        assertProblem(getPolicy(tenant, "TEAM", 5), 404, "policy-not-configured");
        assertProblem(getPolicy(tenant, "TENANT", otherTenant), 404, "scope-not-found");
        assertProblem(getPolicy(tenant, "INBOX", otherInbox), 404, "scope-not-found");     // INV-3
        assertProblem(getPolicy(tenant, "TEAM", 999), 404, "scope-not-found");
    }

    @Test
    void aPolicyCanBeWrittenReadAndReplaced() throws Exception {
        long tenant = fx.tenant();
        long inbox = fx.inbox(tenant, null);

        MvcResult saved = putPolicy(tenant, "INBOX", inbox,
                "{\"strategy\":\"ROUND_ROBIN\",\"maxActiveChats\":4,\"queueEnabled\":false,\"skillRoutingEnabled\":false,"
                        + "\"engineMode\":\"SHADOW\",\"rolloutAllowlisted\":true}", "alice");

        assertThat(saved.getResponse().getStatus()).isEqualTo(200);
        assertThat(path(saved, "$.strategy")).isEqualTo("ROUND_ROBIN");
        assertThat(path(saved, "$.maxActiveChats")).isEqualTo(4);
        assertThat(path(saved, "$.queueEnabled")).isEqualTo(false);
        assertThat(path(saved, "$.engineMode")).isEqualTo("SHADOW");
        assertThat(path(saved, "$.rolloutAllowlisted")).isEqualTo(true);
        assertThat(path(saved, "$.version")).isEqualTo(0);
        assertThat(path(saved, "$.importedConversations")).isEqualTo(0);
        MvcResult read = getPolicy(tenant, "INBOX", inbox);
        assertThat(path(read, "$.strategy")).isEqualTo("ROUND_ROBIN");
        assertThat(read.getResponse().getContentAsString()).doesNotContain("importedConversations");

        // PUT replaces: fields left out are cleared, and the version counts the writes
        MvcResult replaced = putPolicy(tenant, "INBOX", inbox, "{\"maxActiveChats\":2}", null);
        assertThat(path(replaced, "$.strategy")).isNull();
        assertThat(path(replaced, "$.engineMode")).isNull();
        assertThat(path(replaced, "$.maxActiveChats")).isEqualTo(2);
        assertThat(path(replaced, "$.version")).isEqualTo(1);
    }

    @Test
    void everyChangeIsAuditedWithItsActorAndUnchangedFieldsAreNot() throws Exception {
        long tenant = fx.tenant();
        long inbox = fx.inbox(tenant, null);
        putPolicy(tenant, "INBOX", inbox, "{\"maxActiveChats\":4,\"strategy\":\"BALANCED\"}", "alice");
        putPolicy(tenant, "INBOX", inbox, "{\"maxActiveChats\":5,\"strategy\":\"BALANCED\"}", "bob");
        putPolicy(tenant, "INBOX", inbox, "{\"maxActiveChats\":5,\"strategy\":\"BALANCED\"}", "carol");   // no change

        assertThat(fx.auditRows(tenant, "max-active-chats")).isEqualTo(2);
        assertThat(fx.auditRows(tenant, "strategy")).isEqualTo(1);
        assertThat(jdbc.sql("SELECT coalesce(old_value, '-') || '>' || coalesce(new_value, '-') || ' by ' "
                        + "|| coalesce(actor_id, '-') FROM allocation_flag_audit "
                        + "WHERE tenant_id = :t AND flag_key = 'max-active-chats' ORDER BY id")
                .param("t", tenant).query(String.class).list())
                .as("a first write has no old value")
                .containsExactly("->4 by alice", "4>5 by bob");
    }

    @Test
    void invalidPoliciesAreRejectedAndChangeNothing() throws Exception {
        long tenant = fx.tenant();
        long inbox = fx.inbox(tenant, 3L);

        assertInvalid(putPolicy(tenant, "INBOX", inbox, "{\"maxActiveChats\":0}", null), "between 1 and 99");
        assertInvalid(putPolicy(tenant, "INBOX", inbox, "{\"maxActiveChats\":100}", null), "between 1 and 99");
        assertInvalid(putPolicy(tenant, "INBOX", inbox, "{\"strategy\":\"MAGIC\"}", null), "strategy must be one of");
        assertInvalid(putPolicy(tenant, "INBOX", inbox, "{\"engineMode\":\"TURBO\"}", null), "engineMode must be one of");
        assertInvalid(putPolicy(tenant, "TEAM", 3, "{\"engineMode\":\"NEW\"}", null), "TENANT or an INBOX");
        assertInvalid(putPolicy(tenant, "TENANT", tenant, "{\"rolloutPercent\":101}", null), "between 0 and 100");
        assertInvalid(putPolicy(tenant, "TENANT", tenant, "{\"rolloutPercent\":-1}", null), "between 0 and 100");
        assertInvalid(putPolicy(tenant, "INBOX", inbox, "{\"rolloutPercent\":10}", null), "TENANT only");
        assertInvalid(putPolicy(tenant, "TENANT", tenant, "{\"rolloutAllowlisted\":true}", null), "INBOX only");
        assertInvalid(putPolicy(tenant, "SYSTEM", 0, "{}", null), "scopeType must be one of");
        assertProblem(mvc.perform(put(policyUrl("INBOX", inbox)).header("X-Tenant-Id", tenant)).andReturn(),
                400, "validation-error");                                                      // no body at all
        assertProblem(putPolicy(tenant, "INBOX", Long.MAX_VALUE, "{}", null), 404, "scope-not-found");
        assertThat(jdbc.sql("SELECT count(*) FROM allocation_policy WHERE tenant_id = :t").param("t", tenant)
                .query(Long.class).single()).isZero();
    }

    @Test
    void aWrittenTeamPolicyAppliesToItsInboxes() throws Exception {
        long tenant = fx.tenant();
        long inbox = fx.inbox(tenant, 8L);
        long agent = fx.onlineAgent(tenant, inbox);

        MvcResult saved = putPolicy(tenant, "TEAM", 8, "{\"maxActiveChats\":1}", null);
        engine.allocate(tenant, fx.openConversation(tenant, inbox));

        assertThat(saved.getResponse().getStatus()).isEqualTo(200);
        assertThat(engine.allocate(tenant, fx.openConversation(tenant, inbox)))
                .as("the team limit of 1 is in force").isNotInstanceOf(com.javatechie.modulithallocationservice.chatallocation.AllocationResult.Assigned.class);
        assertThat(fx.counter(tenant, agent)).isEqualTo(1);
    }

    @Test
    void aFlagWrittenThroughTheApiTakesEffectAtOnce() throws Exception {
        long tenant = fx.tenant();
        long inbox = fx.inbox(tenant, null);
        fx.onlineAgent(tenant, inbox);
        long conversation = fx.openConversation(tenant, inbox);

        putPolicy(tenant, "TENANT", tenant, "{\"engineMode\":\"LEGACY\"}", null);
        MvcResult refused = mvc.perform(post("/api/v1/conversations/" + conversation + "/assignment")
                .header("X-Tenant-Id", tenant).header("Idempotency-Key", UUID.randomUUID().toString())).andReturn();

        assertProblem(refused, 409, "engine-disabled");
        assertThat(path(refused, "$.mode")).isEqualTo("LEGACY");
        assertThat(path(refused, "$.reason")).isEqualTo("TENANT_MODE");
        assertThat(path(refused, "$.decisionId")).isNotNull();

        putPolicy(tenant, "TENANT", tenant, "{\"engineMode\":\"NEW\"}", null);
        MvcResult accepted = mvc.perform(post("/api/v1/conversations/" + conversation + "/assignment")
                .header("X-Tenant-Id", tenant).header("Idempotency-Key", UUID.randomUUID().toString())).andReturn();
        assertThat(accepted.getResponse().getStatus()).isEqualTo(201);
        assertThat(path(accepted, "$.decision.decisionId")).isNotNull();
    }

    @Test
    void movingATenantToNewAdoptsItsHandAssignedConversations() throws Exception {
        long tenant = fx.tenant();
        long inbox = fx.inbox(tenant, null);
        long first = fx.onlineAgent(tenant, inbox);
        long second = fx.onlineAgent(tenant, inbox);
        putPolicy(tenant, "TENANT", tenant, "{\"engineMode\":\"LEGACY\"}", null);
        for (int i = 0; i < 3; i++) {
            fx.assignByHand(tenant, fx.openConversation(tenant, inbox), first);
        }
        fx.assignByHand(tenant, fx.openConversation(tenant, inbox), second);
        fx.assignByHand(tenant, fx.conversation(tenant, inbox, "CLOSED"), second);     // closed: not imported

        MvcResult moved = putPolicy(tenant, "TENANT", tenant, "{\"engineMode\":\"NEW\"}", "ops");

        assertThat(path(moved, "$.importedConversations")).isEqualTo(4);
        assertThat(fx.counter(tenant, first)).isEqualTo(3);
        assertThat(fx.counter(tenant, second)).isEqualTo(1);
        assertThat(fx.totalActiveAssignments(tenant)).isEqualTo(4);
        // the first NEW request respects the capacity the hand-assigned chats already use: 'first' is full
        long fresh = fx.openConversation(tenant, inbox);
        MvcResult next = mvc.perform(post("/api/v1/conversations/" + fresh + "/assignment")
                .header("X-Tenant-Id", tenant).header("Idempotency-Key", UUID.randomUUID().toString())).andReturn();
        assertThat(path(next, "$.assignment.agentId")).isEqualTo((int) second);
        // writing NEW again imports nothing and does not move to NEW a second time
        assertThat(path(putPolicy(tenant, "TENANT", tenant, "{\"engineMode\":\"NEW\"}", null),
                "$.importedConversations")).isEqualTo(0);
    }

    // ------------------------------------------------------------------ API-9

    private MvcResult override(String method, long tenant, long agent, String inboxParam, String body, String actor)
            throws Exception {
        String url = "/api/v1/admin/allocation/agents/" + agent + "/capacity" + inboxParam;
        MockHttpServletRequestBuilder request = switch (method) {
            case "GET" -> get(url);
            case "PUT" -> put(url).contentType(MediaType.APPLICATION_JSON).content(body);
            default -> delete(url);
        };
        request.header("X-Tenant-Id", tenant);
        if (actor != null) {
            request.header("X-Actor-Id", actor);
        }
        return mvc.perform(request).andReturn();
    }

    @Test
    void anAgentOverrideCanBeSetReadChangedAndRemovedGloballyOrPerInbox() throws Exception {
        long tenant = fx.tenant();
        long inbox = fx.inbox(tenant, null);
        long agent = fx.onlineAgent(tenant, inbox);

        assertProblem(override("GET", tenant, agent, "", null, null), 404, "capacity-override-not-found");
        assertThat(path(override("PUT", tenant, agent, "", "{\"maxActiveChats\":5}", "alice"), "$.maxActiveChats"))
                .isEqualTo(5);
        assertThat(path(override("PUT", tenant, agent, "?inboxId=" + inbox, "{\"maxActiveChats\":2}", "alice"),
                "$.maxActiveChats")).isEqualTo(2);
        assertThat(path(override("GET", tenant, agent, "", null, null), "$.maxActiveChats")).isEqualTo(5);
        assertThat(path(override("GET", tenant, agent, "?inboxId=" + inbox, null, null), "$.maxActiveChats")).isEqualTo(2);
        assertThat(path(override("PUT", tenant, agent, "", "{\"maxActiveChats\":6}", "bob"), "$.maxActiveChats"))
                .isEqualTo(6);                                                        // update in place

        assertThat(path(override("DELETE", tenant, agent, "?inboxId=" + inbox, null, "bob"), "$.deleted")).isEqualTo(true);
        assertProblem(override("DELETE", tenant, agent, "?inboxId=" + inbox, null, null), 404, "capacity-override-not-found");
        assertThat(path(override("DELETE", tenant, agent, "", null, null), "$.deleted")).isEqualTo(true);
        assertThat(fx.auditRows(tenant, "agent-capacity.global")).isEqualTo(3);                 // 5, 6, removed
        assertThat(fx.auditRows(tenant, "agent-capacity.inbox." + inbox)).isEqualTo(2);         // 2, removed
    }

    @Test
    void anOverrideChangesWhatTheAgentCanTake() throws Exception {
        long tenant = fx.tenant();
        long inbox = fx.inbox(tenant, null);
        long agent = fx.onlineAgent(tenant, inbox);
        override("PUT", tenant, agent, "", "{\"maxActiveChats\":1}", null);
        engine.allocate(tenant, fx.openConversation(tenant, inbox));

        assertThat(engine.allocate(tenant, fx.openConversation(tenant, inbox)))
                .isNotInstanceOf(com.javatechie.modulithallocationservice.chatallocation.AllocationResult.Assigned.class);
        override("DELETE", tenant, agent, "", null, null);
        assertThat(engine.allocate(tenant, fx.openConversation(tenant, inbox)))
                .isInstanceOf(com.javatechie.modulithallocationservice.chatallocation.AllocationResult.Assigned.class);
    }

    @Test
    void overrideRequestsAreValidated() throws Exception {
        long tenant = fx.tenant();
        long inbox = fx.inbox(tenant, null);
        long agent = fx.onlineAgent(tenant, inbox);
        long otherTenant = fx.tenant();
        long foreignAgent = fx.onlineAgent(otherTenant, fx.inbox(otherTenant, null));
        long foreignInbox = fx.inbox(otherTenant, null);

        assertInvalid(override("PUT", tenant, agent, "", "{\"maxActiveChats\":0}", null), "between 1 and 99");
        assertInvalid(override("PUT", tenant, agent, "", "{\"maxActiveChats\":100}", null), "between 1 and 99");
        assertInvalid(override("PUT", tenant, agent, "", "{}", null), "between 1 and 99");
        assertProblem(override("GET", tenant, foreignAgent, "", null, null), 404, "agent-not-found");   // INV-3
        assertProblem(override("PUT", tenant, foreignAgent, "", "{\"maxActiveChats\":2}", null), 404, "agent-not-found");
        assertProblem(override("DELETE", tenant, foreignAgent, "", null, null), 404, "agent-not-found");
        assertProblem(override("GET", tenant, agent, "?inboxId=" + foreignInbox, null, null), 404, "inbox-not-found");
        assertProblem(override("PUT", tenant, agent, "?inboxId=" + foreignInbox, "{\"maxActiveChats\":2}", null),
                404, "inbox-not-found");
        assertThat(jdbc.sql("SELECT count(*) FROM allocation_agent_capacity WHERE tenant_id IN (:a, :b)")
                .param("a", tenant).param("b", otherTenant).query(Long.class).single()).isZero();
    }

    @Test
    void theEngineDisabledResponseAndStatusExposeTheDecision() throws Exception {
        long tenant = fx.tenant();
        long inbox = fx.inbox(tenant, null);
        fx.onlineAgent(tenant, inbox);
        long conversation = fx.openConversation(tenant, inbox);
        putPolicy(tenant, "TENANT", tenant, "{\"engineMode\":\"SHADOW\"}", null);
        mvc.perform(post("/api/v1/conversations/" + conversation + "/assignment")
                .header("X-Tenant-Id", tenant).header("Idempotency-Key", UUID.randomUUID().toString())).andReturn();

        MvcResult status = mvc.perform(get("/api/v1/conversations/" + conversation + "/assignment")
                .header("X-Tenant-Id", tenant)).andReturn();

        assertThat(path(status, "$.state")).isEqualTo("UNASSIGNED");
        assertThat(path(status, "$.lastDecision.mode")).isEqualTo("SHADOW");
        assertThat(path(status, "$.lastDecision.outcome")).isEqualTo("SHADOW");
        assertThat(path(status, "$.lastDecision.modeReason")).isEqualTo("TENANT_MODE");
        assertThat(path(status, "$.lastDecision.selectedAgentId")).isNotNull();
        MvcResult noDecision = mvc.perform(get("/api/v1/conversations/" + fx.openConversation(tenant, inbox)
                + "/assignment").header("X-Tenant-Id", tenant)).andReturn();
        assertThat(path(noDecision, "$.lastDecision")).isNull();
    }
}
