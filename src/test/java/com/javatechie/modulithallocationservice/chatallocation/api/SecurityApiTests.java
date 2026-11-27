package com.javatechie.modulithallocationservice.chatallocation.api;

import com.jayway.jsonpath.JsonPath;
import com.javatechie.modulithallocationservice.chatallocation.ChatFixture;
import com.javatechie.modulithallocationservice.chatallocation.PostgresIntegrationTest;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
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

/**
 * SEC-1 to SEC-5 in HEADER mode: the role matrix row by row, tenant isolation, attribution of the caller, and the rate
 * limits (switched on here with small values; every other test class runs with them off).
 */
@SpringBootTest(properties = {
        "allocation.scheduling.enabled=false",
        "allocation.queue.enabled=false",
        "allocation.queue.dispatcher-enabled=false",
        "allocation.rate-limit.enabled=true",
        "allocation.rate-limit.allocate-per-second=6",
        "allocation.rate-limit.preview-per-second=1",
        "allocation.engine.cache-ttl=0s"})
@Import(ChatFixture.class)
class SecurityApiTests extends PostgresIntegrationTest {

    private static final String PROBLEM = "urn:chatallocation:problem:";

    @Autowired
    WebApplicationContext context;
    @Autowired
    CorrelationIdFilter correlationFilter;
    @Autowired
    ChatFixture fx;
    @Autowired
    JdbcClient jdbc;

    MockMvc mvc;

    @BeforeEach
    void setUp() {
        mvc = MockMvcBuilders.webAppContextSetup(context).addFilters(correlationFilter).build();
    }

    // ---------------------------------------------------------------- helpers

    private static String url(long conversation) {
        return "/api/v1/conversations/" + conversation + "/assignment";
    }

    private static MockHttpServletRequestBuilder as(MockHttpServletRequestBuilder request, long tenant, String role,
                                                    Long agent) {
        request.header("X-Tenant-Id", tenant).header("Idempotency-Key", UUID.randomUUID().toString());
        if (role != null) {
            request.header("X-Role", role);
        }
        if (agent != null) {
            request.header("X-Agent-Id", agent);
        }
        return request;
    }

    private int status(MockHttpServletRequestBuilder request) throws Exception {
        return mvc.perform(request).andReturn().getResponse().getStatus();
    }

    private MvcResult call(MockHttpServletRequestBuilder request) throws Exception {
        return mvc.perform(request).andReturn();
    }

    private static Object path(MvcResult result, String jsonPath) throws Exception {
        return JsonPath.read(result.getResponse().getContentAsString(), jsonPath);
    }

    private static void assertProblem(MvcResult result, int status, String typeSuffix) throws Exception {
        assertThat(result.getResponse().getStatus()).isEqualTo(status);
        assertThat(path(result, "$.type")).isEqualTo(PROBLEM + typeSuffix);
    }

    private record World(long tenant, long inbox, long agent, long otherAgent, long conversation) {
    }

    private World world() {
        long tenant = fx.tenant();
        long inbox = fx.inbox(tenant, null);
        long agent = fx.onlineAgent(tenant, inbox);
        long other = fx.onlineAgent(tenant, inbox);
        return new World(tenant, inbox, agent, other, fx.openConversation(tenant, inbox));
    }

    // ---------------------------------------------------------------- authentication in HEADER mode

    @Test
    void aMissingOrMalformedTenantHeaderIsABadRequest() throws Exception {
        assertProblem(call(get(url(1))), 400, "validation-error");
        assertProblem(call(get(url(1)).header("X-Tenant-Id", "abc")), 400, "validation-error");
        assertProblem(call(get(url(1)).header("X-Tenant-Id", " ")), 400, "validation-error");
    }

    @Test
    void anUnknownRoleOrABadAgentIdIsABadRequest() throws Exception {
        assertProblem(call(get(url(1)).header("X-Tenant-Id", 1).header("X-Role", "BOSS")), 400, "validation-error");
        assertProblem(call(get(url(1)).header("X-Tenant-Id", 1).header("X-Agent-Id", "x")), 400, "validation-error");
        assertProblem(call(get(url(1)).header("X-Tenant-Id", 1).header("X-Agent-Id", "")), 400, "validation-error");
    }

    @Test
    void withoutARoleHeaderTheCallerGetsTheConfiguredDefaultWhichIsTenantAdmin() throws Exception {
        World w = world();

        assertThat(status(as(post(url(w.conversation())), w.tenant(), null, null))).isEqualTo(201);
    }

    // ---------------------------------------------------------------- SEC-2 role matrix

    @Test
    void anAgentMayAllocateInTheirOwnInboxButNotElsewhereAndNeverWithAnOverride() throws Exception {
        World w = world();
        long foreignInbox = fx.inbox(w.tenant(), null);
        long foreignConversation = fx.openConversation(w.tenant(), foreignInbox);

        assertThat(status(as(post(url(w.conversation())), w.tenant(), "AGENT", w.agent()))).isEqualTo(201);
        assertProblem(call(as(post(url(foreignConversation)), w.tenant(), "AGENT", w.agent())), 403, "forbidden");
        assertProblem(call(as(post(url(fx.openConversation(w.tenant(), w.inbox()))).contentType(MediaType.APPLICATION_JSON)
                .content("{\"strategyOverride\":\"ROUND_ROBIN\"}"), w.tenant(), "AGENT", w.agent())), 403, "forbidden");
        assertProblem(call(as(post(url(w.conversation())), w.tenant(), "AGENT", null)), 403, "forbidden");
    }

    @Test
    void aSupervisorMayOverrideTheStrategy() throws Exception {
        World w = world();

        MvcResult result = call(as(post(url(w.conversation())).contentType(MediaType.APPLICATION_JSON)
                .content("{\"strategyOverride\":\"ROUND_ROBIN\",\"priority\":3}"), w.tenant(), "SUPERVISOR", null));

        assertThat(result.getResponse().getStatus()).isEqualTo(201);
        assertThat(path(result, "$.decision.strategyRequested")).isEqualTo("ROUND_ROBIN");
    }

    @Test
    void anAgentMayReleaseOnlyTheirOwnAssignment() throws Exception {
        World w = world();
        call(as(post(url(w.conversation())).contentType(MediaType.APPLICATION_JSON)
                .content("{\"preferredAgentId\":" + w.agent() + "}"), w.tenant(), "SUPERVISOR", null));

        assertProblem(call(as(delete(url(w.conversation())), w.tenant(), "AGENT", w.otherAgent())), 403, "forbidden");
        assertThat(status(as(delete(url(w.conversation())), w.tenant(), "AGENT", w.agent()))).isEqualTo(200);
    }

    @Test
    void anAgentMayHandOverOnlyAConversationThatIsTheirs() throws Exception {
        World w = world();
        call(as(post(url(w.conversation())).contentType(MediaType.APPLICATION_JSON)
                .content("{\"preferredAgentId\":" + w.agent() + "}"), w.tenant(), "SUPERVISOR", null));
        String toOther = "{\"targetAgentId\":" + w.otherAgent() + "}";

        assertProblem(call(as(put(url(w.conversation())).contentType(MediaType.APPLICATION_JSON).content(toOther),
                w.tenant(), "AGENT", w.otherAgent())), 403, "forbidden");
        assertThat(status(as(put(url(w.conversation())).contentType(MediaType.APPLICATION_JSON).content(toOther),
                w.tenant(), "AGENT", w.agent()))).isEqualTo(200);
    }

    @Test
    void forcingAReassignmentIsForSupervisorsOnly() throws Exception {
        World w = world();
        call(as(post(url(w.conversation())).contentType(MediaType.APPLICATION_JSON)
                .content("{\"preferredAgentId\":" + w.agent() + "}"), w.tenant(), "SUPERVISOR", null));
        String forced = "{\"targetAgentId\":" + w.otherAgent() + ",\"force\":true}";

        assertProblem(call(as(put(url(w.conversation())).contentType(MediaType.APPLICATION_JSON).content(forced),
                w.tenant(), "AGENT", w.agent())), 403, "forbidden");
        assertThat(status(as(put(url(w.conversation())).contentType(MediaType.APPLICATION_JSON).content(forced),
                w.tenant(), "SUPERVISOR", null))).isEqualTo(200);
    }

    @Test
    void anAgentSeesTheStatusOfTheirOwnInboxesOnly() throws Exception {
        World w = world();
        long foreign = fx.openConversation(w.tenant(), fx.inbox(w.tenant(), null));

        assertThat(status(as(get(url(w.conversation())), w.tenant(), "AGENT", w.agent()))).isEqualTo(200);
        assertProblem(call(as(get(url(foreign)), w.tenant(), "AGENT", w.agent())), 403, "forbidden");
    }

    @Test
    void previewNeedsASupervisor() throws Exception {
        World w = world();
        String candidates = url(w.conversation()) + "/candidates";

        assertProblem(call(as(get(candidates), w.tenant(), "AGENT", w.agent())), 403, "forbidden");
        assertThat(status(as(get(candidates), w.tenant(), "SUPERVISOR", null))).isEqualTo(200);
    }

    @Test
    void anAgentReadsOnlyTheirOwnCapacity() throws Exception {
        World w = world();
        String own = "/api/v1/agents/" + w.agent() + "/allocation-capacity";
        String other = "/api/v1/agents/" + w.otherAgent() + "/allocation-capacity";

        assertThat(status(as(get(own), w.tenant(), "AGENT", w.agent()))).isEqualTo(200);
        assertProblem(call(as(get(other), w.tenant(), "AGENT", w.agent())), 403, "forbidden");
        assertThat(status(as(get(other), w.tenant(), "SUPERVISOR", null))).isEqualTo(200);
    }

    @Test
    void retryingTheQueueNeedsATenantAdminOrTheSystem() throws Exception {
        long tenant = fx.tenant();
        String retry = "/api/v1/admin/allocation/queue/retry";

        assertProblem(call(as(post(retry), tenant, "AGENT", 1L)), 403, "forbidden");
        assertProblem(call(as(post(retry), tenant, "SUPERVISOR", null)), 403, "forbidden");
        assertThat(status(as(post(retry), tenant, "TENANT_ADMIN", null))).isEqualTo(202);
        assertThat(status(as(post(retry), tenant, "SYSTEM", null))).isEqualTo(202);
    }

    @Test
    void policiesAndCapacityOverridesBelongToTheTenantAdminOnly() throws Exception {
        World w = world();
        String policy = "/api/v1/admin/allocation/policies/INBOX/" + w.inbox();
        String override = "/api/v1/admin/allocation/agents/" + w.agent() + "/capacity";
        String body = "{\"maxActiveChats\":4}";

        for (String role : new String[]{"AGENT", "SUPERVISOR", "SYSTEM"}) {
            Long agent = "AGENT".equals(role) ? w.agent() : null;
            assertProblem(call(as(put(policy).contentType(MediaType.APPLICATION_JSON).content(body), w.tenant(), role, agent)),
                    403, "forbidden");
            assertProblem(call(as(get(policy), w.tenant(), role, agent)), 403, "forbidden");
            assertProblem(call(as(put(override).contentType(MediaType.APPLICATION_JSON).content(body), w.tenant(), role, agent)),
                    403, "forbidden");
            assertProblem(call(as(get(override), w.tenant(), role, agent)), 403, "forbidden");
            assertProblem(call(as(delete(override), w.tenant(), role, agent)), 403, "forbidden");
        }
        assertThat(status(as(put(policy).contentType(MediaType.APPLICATION_JSON).content(body), w.tenant(),
                "TENANT_ADMIN", null))).isEqualTo(200);
        assertThat(status(as(put(override).contentType(MediaType.APPLICATION_JSON).content(body), w.tenant(),
                "TENANT_ADMIN", null))).isEqualTo(200);
    }

    // ---------------------------------------------------------------- SEC-1 tenant isolation

    @Test
    void aConversationOfAnotherTenantDoesNotExistForTheCaller() throws Exception {
        World mine = world();
        World theirs = world();

        MvcResult result = call(as(post(url(theirs.conversation())), mine.tenant(), "SUPERVISOR", null));

        assertProblem(result, 404, "conversation-not-found");
        assertThat(jdbc.sql("SELECT count(*) FROM allocation_assignment WHERE tenant_id = :t AND conversation_id = :c")
                .param("t", theirs.tenant()).param("c", theirs.conversation()).query(Long.class).single()).isZero();
        assertProblem(call(as(get(url(theirs.conversation())), mine.tenant(), "AGENT", mine.agent())), 404,
                "conversation-not-found");
    }

    @Test
    void aTenantIdInTheBodyIsIgnored() throws Exception {
        World mine = world();
        World theirs = world();

        MvcResult result = call(as(post(url(mine.conversation())).contentType(MediaType.APPLICATION_JSON)
                .content("{\"tenantId\":" + theirs.tenant() + "}"), mine.tenant(), "SUPERVISOR", null));

        assertThat(result.getResponse().getStatus()).isEqualTo(201);
        assertThat(jdbc.sql("SELECT count(*) FROM allocation_assignment WHERE tenant_id = :t")
                .param("t", theirs.tenant()).query(Long.class).single()).isZero();
    }

    // ---------------------------------------------------------------- SEC-5 attribution

    @Test
    void theCallerIsWrittenIntoTheAuditTrail() throws Exception {
        World w = world();

        call(as(post(url(w.conversation())).header("X-Actor-Id", "supervisor-42"), w.tenant(), "SUPERVISOR", null));

        assertThat(jdbc.sql("SELECT actor_id FROM allocation_audit WHERE tenant_id = :t AND conversation_id = :c "
                + "AND event_type = 'ASSIGNED'").param("t", w.tenant()).param("c", w.conversation())
                .query(String.class).single()).isEqualTo("supervisor-42");
    }

    @Test
    void aPolicyChangeNamesWhoMadeIt() throws Exception {
        World w = world();

        call(as(put("/api/v1/admin/allocation/policies/INBOX/" + w.inbox()).header("X-Actor-Id", "admin-7")
                .contentType(MediaType.APPLICATION_JSON).content("{\"queueEnabled\":true}"), w.tenant(), "TENANT_ADMIN", null));

        assertThat(jdbc.sql("SELECT DISTINCT actor_id FROM allocation_flag_audit WHERE tenant_id = :t")
                .param("t", w.tenant()).query(String.class).list()).containsExactly("admin-7");
    }

    // ---------------------------------------------------------------- API-1 body

    @Test
    void theOptionsOfApi1AreValidated() throws Exception {
        World w = world();
        MockHttpServletRequestBuilder base = post(url(w.conversation())).contentType(MediaType.APPLICATION_JSON);

        assertProblem(call(as(post(url(w.conversation())).contentType(MediaType.APPLICATION_JSON)
                .content("{\"strategyOverride\":\"NOPE\"}"), w.tenant(), "SUPERVISOR", null)), 400, "validation-error");
        assertProblem(call(as(post(url(w.conversation())).contentType(MediaType.APPLICATION_JSON)
                .content("{\"priority\":-1}"), w.tenant(), "SUPERVISOR", null)), 400, "validation-error");
        assertProblem(call(as(post(url(w.conversation())).contentType(MediaType.APPLICATION_JSON)
                .content("{\"priority\":1001}"), w.tenant(), "SUPERVISOR", null)), 400, "validation-error");
        assertProblem(call(as(base.content("{\"preferredAgentId\":999999999}"), w.tenant(), "SUPERVISOR", null)), 404,
                "agent-not-found");
    }

    // ---------------------------------------------------------------- snooze and reopen endpoints

    @Test
    void snoozeAndReopenOverHttp() throws Exception {
        World w = world();
        call(as(post(url(w.conversation())).contentType(MediaType.APPLICATION_JSON)
                .content("{\"preferredAgentId\":" + w.agent() + "}"), w.tenant(), "SUPERVISOR", null));

        MvcResult snoozed = call(as(post(url(w.conversation()) + "/snooze"), w.tenant(), "AGENT", w.agent()));
        MvcResult status = call(as(get(url(w.conversation())), w.tenant(), "SUPERVISOR", null));
        MvcResult reopened = call(as(post(url(w.conversation()) + "/reopen"), w.tenant(), "AGENT", w.agent()));

        assertThat(snoozed.getResponse().getStatus()).isEqualTo(200);
        assertThat(path(snoozed, "$.state")).isEqualTo("PARKED");
        assertThat(path(status, "$.state")).isEqualTo("PARKED");
        assertThat(((Number) path(status, "$.preferredAgentId")).longValue()).isEqualTo(w.agent());
        assertThat(reopened.getResponse().getStatus()).isEqualTo(201);
        assertThat(path(reopened, "$.state")).isEqualTo("ASSIGNED");
    }

    @Test
    void snoozingAnotherAgentsConversationIsForbiddenAndSnoozingNothingIs404() throws Exception {
        World w = world();
        call(as(post(url(w.conversation())).contentType(MediaType.APPLICATION_JSON)
                .content("{\"preferredAgentId\":" + w.agent() + "}"), w.tenant(), "SUPERVISOR", null));
        long neverAssigned = fx.openConversation(w.tenant(), w.inbox());

        assertProblem(call(as(post(url(w.conversation()) + "/snooze"), w.tenant(), "AGENT", w.otherAgent())), 403, "forbidden");
        assertProblem(call(as(post(url(neverAssigned) + "/snooze"), w.tenant(), "SUPERVISOR", null)), 404,
                "assignment-not-found");
        assertProblem(call(as(post(url(-5) + "/snooze"), w.tenant(), "SUPERVISOR", null)), 404, "conversation-not-found");
    }

    // ---------------------------------------------------------------- SEC-4 rate limits

    @Test
    void allocateIsLimitedPerTenantWith429AndRetryAfter() throws Exception {
        World w = world();
        World otherTenant = world();
        long[] conversations = new long[14];
        for (int i = 0; i < conversations.length; i++) {
            conversations[i] = fx.openConversation(w.tenant(), w.inbox());
        }

        int admitted = 0;
        MvcResult refused = null;
        for (long conversation : conversations) {
            MvcResult result = call(as(post(url(conversation)), w.tenant(), "SUPERVISOR", null));
            if (result.getResponse().getStatus() == 429) {
                refused = result;
                break;
            }
            admitted++;
        }

        assertThat(admitted).as("burst of one second at 6 per second").isBetween(6, 8);
        assertThat(refused).isNotNull();
        assertProblem(refused, 429, "rate-limited");
        assertThat(refused.getResponse().getHeader("Retry-After")).isNotNull();
        assertThat(status(as(post(url(otherTenant.conversation())), otherTenant.tenant(), "SUPERVISOR", null)))
                .as("another tenant has its own bucket").isEqualTo(201);
    }

    @Test
    void previewIsLimitedMoreTightlyThanAllocate() throws Exception {
        World w = world();
        String candidates = url(w.conversation()) + "/candidates";

        assertThat(status(as(get(candidates), w.tenant(), "SUPERVISOR", null))).isEqualTo(200);
        MvcResult second = call(as(get(candidates), w.tenant(), "SUPERVISOR", null));

        assertProblem(second, 429, "rate-limited");
        assertThat(second.getResponse().getHeader("Retry-After")).isEqualTo("1");
    }
}
