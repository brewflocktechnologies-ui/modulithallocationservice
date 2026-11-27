package com.javatechie.modulithallocationservice.chatallocation.api;

import com.jayway.jsonpath.JsonPath;
import com.javatechie.modulithallocationservice.chatallocation.PostgresIntegrationTest;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.web.context.WebApplicationContext;

import java.util.List;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;

/** The development setup API: building a whole scenario over HTTP and then allocating with it. */
@SpringBootTest(properties = {
        "allocation.scheduling.enabled=false",
        "allocation.queue.enabled=false",
        "allocation.queue.dispatcher-enabled=false",
        "allocation.engine.cache-ttl=0s"})
class SetupApiTests extends PostgresIntegrationTest {

    private static final String BASE = "/api/v1/setup";

    @Autowired
    WebApplicationContext context;
    @Autowired
    CorrelationIdFilter correlationFilter;
    @Autowired
    JdbcClient jdbc;

    MockMvc mvc;

    @BeforeEach
    void setUp() {
        mvc = MockMvcBuilders.webAppContextSetup(context).addFilters(correlationFilter).build();
    }

    // ---------------------------------------------------------------- helpers

    private MvcResult send(MockHttpServletRequestBuilder request, long tenant, String role, String body) throws Exception {
        request.header("X-Tenant-Id", tenant);
        if (role != null) {
            request.header("X-Role", role);
        }
        if (body != null) {
            request.contentType(MediaType.APPLICATION_JSON).content(body);
        }
        return mvc.perform(request).andReturn();
    }

    private MvcResult admin(MockHttpServletRequestBuilder request, long tenant, String body) throws Exception {
        return send(request, tenant, "TENANT_ADMIN", body);
    }

    private static int status(MvcResult result) {
        return result.getResponse().getStatus();
    }

    private static String text(MvcResult result) throws Exception {
        return result.getResponse().getContentAsString();
    }

    private static long id(MvcResult result) throws Exception {
        return ((Number) JsonPath.read(text(result), "$.id")).longValue();
    }

    private static String problem(MvcResult result) throws Exception {
        return JsonPath.read(text(result), "$.type");
    }

    private long newTenant() throws Exception {
        MvcResult created = send(post(BASE + "/tenants"), 0, "SYSTEM", "{\"name\":\"t-" + UUID.randomUUID() + "\"}");
        assertThat(status(created)).isEqualTo(201);
        return id(created);
    }

    private long newInbox(long tenant, String name) throws Exception {
        MvcResult created = admin(post(BASE + "/inboxes"), tenant, "{\"name\":\"" + name + "\"}");
        assertThat(status(created)).isEqualTo(201);
        return id(created);
    }

    private long newAgent(long tenant, String name, String presence, long... inboxes) throws Exception {
        String ids = java.util.Arrays.stream(inboxes).mapToObj(String::valueOf).collect(java.util.stream.Collectors.joining(","));
        MvcResult created = admin(post(BASE + "/agents"), tenant,
                "{\"name\":\"" + name + "\",\"presence\":\"" + presence + "\",\"inboxIds\":[" + ids + "]}");
        assertThat(status(created)).isEqualTo(201);
        return id(created);
    }

    private long newConversation(long tenant, long inbox) throws Exception {
        MvcResult created = admin(post(BASE + "/conversations"), tenant, "{\"inboxId\":" + inbox + "}");
        assertThat(status(created)).isEqualTo(201);
        return id(created);
    }

    // ---------------------------------------------------------------- the whole scenario

    @Test
    void aScenarioBuiltOverHttpCanBeAllocated() throws Exception {
        long tenant = newTenant();
        long support = newInbox(tenant, "support");
        long sales = newInbox(tenant, "sales");

        MvcResult spanish = admin(post(BASE + "/skills"), tenant, "{\"name\":\"spanish\"}");
        assertThat(status(spanish)).isEqualTo(201);
        long spanishId = id(spanish);

        long ana = newAgent(tenant, "ana", "ONLINE", support, sales);
        long bo = newAgent(tenant, "bo", "ONLINE", support);

        MvcResult skills = admin(put(BASE + "/agents/" + ana + "/skills"), tenant,
                "{\"skills\":[{\"skillId\":" + spanishId + ",\"level\":8}]}");
        assertThat(status(skills)).isEqualTo(200);
        assertThat((Integer) JsonPath.read(text(skills), "$.skills[0].level")).isEqualTo(8);

        MvcResult exclusion = admin(put(BASE + "/inboxes/" + sales + "/exclusions/" + bo), tenant, "{\"reason\":\"trainee\"}");
        assertThat(status(exclusion)).isEqualTo(200);
        assertThat((String) JsonPath.read(text(exclusion), "$.reason")).isEqualTo("trainee");

        MvcResult conversation = admin(post(BASE + "/conversations"), tenant,
                "{\"inboxId\":" + support + ",\"skillIds\":[" + spanishId + "],\"lastCustomerMessageAt\":\"2026-01-01T10:00:00Z\"}");
        assertThat(status(conversation)).isEqualTo(201);
        long conversationId = id(conversation);

        // the lists show what was built
        assertThat((List<?>) JsonPath.read(text(send(get(BASE + "/inboxes"), tenant, "SUPERVISOR", null)), "$.inboxes")).hasSize(2);
        assertThat((List<?>) JsonPath.read(text(send(get(BASE + "/skills"), tenant, "SUPERVISOR", null)), "$.skills")).hasSize(1);
        String agents = text(send(get(BASE + "/agents"), tenant, "SUPERVISOR", null));
        assertThat((List<?>) JsonPath.read(agents, "$.agents")).hasSize(2);
        assertThat((String) JsonPath.read(agents, "$.agents[0].name")).isEqualTo("ana");
        assertThat((String) JsonPath.read(agents, "$.agents[0].presence.status")).isEqualTo("ONLINE");
        assertThat((List<?>) JsonPath.read(agents, "$.agents[0].inboxIds")).hasSize(2);
        assertThat((Integer) JsonPath.read(agents, "$.agents[0].skills[0].level")).isEqualTo(8);

        // and the engine can use it: skill routing off, so the conversation goes to an agent of the inbox
        MvcResult allocated = admin(post("/api/v1/conversations/" + conversationId + "/assignment")
                .header("Idempotency-Key", UUID.randomUUID().toString()), tenant, null);
        assertThat(status(allocated)).isEqualTo(201);
        long assigned = ((Number) JsonPath.read(text(allocated), "$.assignment.agentId")).longValue();
        assertThat(assigned).isIn(ana, bo);

        String conversations = text(send(get(BASE + "/conversations?inboxId=" + support + "&status=open&limit=5"), tenant, "SUPERVISOR", null));
        assertThat((Integer) JsonPath.read(conversations, "$.conversations[0].assigneeAgentId")).isEqualTo((int) assigned);
    }

    // ---------------------------------------------------------------- roles

    @Test
    void theRoleMatrixOfTheSetupApi() throws Exception {
        long tenant = newTenant();
        long inbox = newInbox(tenant, "support");

        // only SYSTEM creates tenants
        assertThat(status(send(post(BASE + "/tenants"), tenant, "TENANT_ADMIN", "{\"name\":\"x\"}"))).isEqualTo(403);
        assertThat(status(send(post(BASE + "/tenants"), tenant, "SUPERVISOR", "{\"name\":\"x\"}"))).isEqualTo(403);

        // writes: tenant admin and system; reads: supervisor and above; agents may do neither
        for (String role : List.of("AGENT", "SUPERVISOR")) {
            assertThat(status(send(post(BASE + "/inboxes"), tenant, role, "{\"name\":\"x\"}"))).as(role).isEqualTo(403);
            assertThat(status(send(put(BASE + "/agents/1/presence"), tenant, role, "{\"status\":\"ONLINE\"}"))).as(role).isEqualTo(403);
        }
        assertThat(status(send(get(BASE + "/inboxes"), tenant, "AGENT", null))).isEqualTo(403);
        assertThat(status(send(get(BASE + "/inboxes"), tenant, "SUPERVISOR", null))).isEqualTo(200);
        assertThat(status(send(get(BASE + "/inboxes"), tenant, "SYSTEM", null))).isEqualTo(200);
        assertThat(status(send(post(BASE + "/inboxes"), tenant, "SYSTEM", "{\"name\":\"from-system\"}"))).isEqualTo(201);
        assertThat(problem(send(post(BASE + "/inboxes"), tenant, "AGENT", "{\"name\":\"x\"}"))).endsWith("forbidden");
        assertThat(inbox).isPositive();
    }

    // ---------------------------------------------------------------- validation

    @Test
    void namesAreValidated() throws Exception {
        long tenant = newTenant();
        String tooLong = "n".repeat(101);
        for (String path : List.of("/inboxes", "/skills", "/agents")) {
            assertThat(status(admin(post(BASE + path), tenant, "{\"name\":\"  \"}"))).as(path).isEqualTo(400);
            assertThat(status(admin(post(BASE + path), tenant, "{}"))).as(path).isEqualTo(400);
            assertThat(status(admin(post(BASE + path), tenant, null))).as(path).isEqualTo(400);
            assertThat(status(admin(post(BASE + path), tenant, "{\"name\":\"" + tooLong + "\"}"))).as(path).isEqualTo(400);
        }
        assertThat(status(send(post(BASE + "/tenants"), 0, "SYSTEM", "{\"name\":\"\"}"))).isEqualTo(400);
        assertThat(status(send(post(BASE + "/tenants"), 0, "SYSTEM", null))).isEqualTo(400);
        assertThat(status(admin(post(BASE + "/inboxes"), tenant, "{not json"))).isEqualTo(400);
    }

    @Test
    void anAgentIsValidatedAndDefaultsToOffline() throws Exception {
        long tenant = newTenant();
        long inbox = newInbox(tenant, "support");

        assertThat(status(admin(post(BASE + "/agents"), tenant, "{\"name\":\"a\",\"presence\":\"BUSY\"}"))).isEqualTo(400);
        MvcResult unknownInbox = admin(post(BASE + "/agents"), tenant, "{\"name\":\"a\",\"inboxIds\":[999999]}");
        assertThat(status(unknownInbox)).isEqualTo(400);
        assertThat((String) JsonPath.read(text(unknownInbox), "$.detail")).contains("999999");

        // no presence given: OFFLINE; no inbox given: none; repeated ids are collapsed, a null id is refused
        MvcResult plain = admin(post(BASE + "/agents"), tenant, "{\"name\":\" plain \"}");
        assertThat(status(plain)).isEqualTo(201);
        assertThat((String) JsonPath.read(text(plain), "$.presence.status")).isEqualTo("OFFLINE");
        assertThat((Boolean) JsonPath.read(text(plain), "$.presence.fresh")).isTrue();
        assertThat((String) JsonPath.read(text(plain), "$.name")).isEqualTo("plain");
        assertThat((List<?>) JsonPath.read(text(plain), "$.inboxIds")).isEmpty();

        MvcResult repeated = admin(post(BASE + "/agents"), tenant,
                "{\"name\":\"r\",\"presence\":\"away\",\"inboxIds\":[" + inbox + "," + inbox + "]}");
        assertThat(status(repeated)).isEqualTo(201);
        assertThat((List<?>) JsonPath.read(text(repeated), "$.inboxIds")).hasSize(1);
        assertThat((String) JsonPath.read(text(repeated), "$.presence.status")).isEqualTo("AWAY");
        assertThat(status(admin(post(BASE + "/agents"), tenant, "{\"name\":\"n\",\"inboxIds\":[" + inbox + ",null]}"))).isEqualTo(400);
    }

    @Test
    void aSkillNameIsUniquePerTenant() throws Exception {
        long tenant = newTenant();
        assertThat(status(admin(post(BASE + "/skills"), tenant, "{\"name\":\"billing\"}"))).isEqualTo(201);

        MvcResult again = admin(post(BASE + "/skills"), tenant, "{\"name\":\"billing\"}");

        assertThat(status(again)).isEqualTo(409);
        assertThat(problem(again)).endsWith("already-exists");
        // another tenant may use the same name
        assertThat(status(admin(post(BASE + "/skills"), newTenant(), "{\"name\":\"billing\"}"))).isEqualTo(201);
    }

    @Test
    void agentSkillsAreValidated() throws Exception {
        long tenant = newTenant();
        long agent = newAgent(tenant, "ana", "ONLINE");
        long skill = id(admin(post(BASE + "/skills"), tenant, "{\"name\":\"s\"}"));
        String path = BASE + "/agents/" + agent + "/skills";

        assertThat(status(admin(put(path), tenant, "{\"skills\":[{\"skillId\":" + skill + ",\"level\":0}]}"))).isEqualTo(400);
        assertThat(status(admin(put(path), tenant, "{\"skills\":[{\"skillId\":" + skill + ",\"level\":11}]}"))).isEqualTo(400);
        assertThat(status(admin(put(path), tenant, "{\"skills\":[{\"skillId\":" + skill + "}]}"))).isEqualTo(400);
        assertThat(status(admin(put(path), tenant, "{\"skills\":[{\"level\":5}]}"))).isEqualTo(400);
        assertThat(status(admin(put(path), tenant, "{\"skills\":[null]}"))).isEqualTo(400);
        assertThat(status(admin(put(path), tenant, "{\"skills\":[{\"skillId\":999999,\"level\":5}]}"))).isEqualTo(400);

        // a later entry for the same skill wins; an empty list clears the skills, a missing one is refused
        MvcResult set = admin(put(path), tenant, "{\"skills\":[{\"skillId\":" + skill + ",\"level\":2},{\"skillId\":" + skill + ",\"level\":9}]}");
        assertThat(status(set)).isEqualTo(200);
        assertThat((List<?>) JsonPath.read(text(set), "$.skills")).hasSize(1);
        assertThat((Integer) JsonPath.read(text(set), "$.skills[0].level")).isEqualTo(9);
        assertThat(status(admin(put(path), tenant, null))).isEqualTo(400);
        assertThat(status(admin(put(path), tenant, "{}"))).isEqualTo(400);
        assertThat((List<?>) JsonPath.read(text(admin(put(path), tenant, "{\"skills\":[]}")), "$.skills")).isEmpty();
    }

    // ---------------------------------------------------------------- membership, presence, exclusion

    @Test
    void membershipIsReplacedAndPresenceIsAHeartbeat() throws Exception {
        long tenant = newTenant();
        long one = newInbox(tenant, "one");
        long two = newInbox(tenant, "two");
        long agent = newAgent(tenant, "ana", "OFFLINE", one);

        MvcResult moved = admin(put(BASE + "/agents/" + agent + "/inboxes"), tenant, "{\"inboxIds\":[" + two + "]}");
        assertThat(status(moved)).isEqualTo(200);
        assertThat(jdbc.sql("SELECT inbox_id FROM chat_agent_inbox WHERE tenant_id = :t AND agent_id = :a")
                .param("t", tenant).param("a", agent).query(Long.class).list()).containsExactly(two);
        assertThat(status(admin(put(BASE + "/agents/" + agent + "/inboxes"), tenant, "{\"inboxIds\":[999999]}"))).isEqualTo(400);
        // a missing or null list must not wipe the memberships by accident; an empty list does it on purpose
        assertThat(status(admin(put(BASE + "/agents/" + agent + "/inboxes"), tenant, null))).isEqualTo(400);
        assertThat(status(admin(put(BASE + "/agents/" + agent + "/inboxes"), tenant, "{\"inboxId\":[1]}"))).isEqualTo(400);
        assertThat(status(admin(put(BASE + "/agents/" + agent + "/inboxes"), tenant, "{\"inboxIds\":[null]}"))).isEqualTo(400);
        assertThat(jdbc.sql("SELECT inbox_id FROM chat_agent_inbox WHERE tenant_id = :t AND agent_id = :a")
                .param("t", tenant).param("a", agent).query(Long.class).list()).containsExactly(two);
        assertThat((List<?>) JsonPath.read(text(admin(put(BASE + "/agents/" + agent + "/inboxes"), tenant, "{\"inboxIds\":[]}")), "$.inboxIds")).isEmpty();

        // the heartbeat stamps the time with the database clock
        jdbc.sql("UPDATE chat_agent_presence SET last_seen_at = now() - interval '1 hour' WHERE tenant_id = :t AND agent_id = :a")
                .param("t", tenant).param("a", agent).update();
        MvcResult online = admin(put(BASE + "/agents/" + agent + "/presence"), tenant, "{\"status\":\"online\"}");
        assertThat(status(online)).isEqualTo(200);
        assertThat((String) JsonPath.read(text(online), "$.presence.status")).isEqualTo("ONLINE");
        assertThat((Boolean) JsonPath.read(text(online), "$.presence.fresh")).isTrue();
        assertThat(jdbc.sql("SELECT last_seen_at > now() - interval '1 minute' FROM chat_agent_presence WHERE tenant_id = :t AND agent_id = :a")
                .param("t", tenant).param("a", agent).query(Boolean.class).single()).isTrue();

        assertThat(status(admin(put(BASE + "/agents/" + agent + "/presence"), tenant, "{\"status\":\"BUSY\"}"))).isEqualTo(400);
        assertThat(status(admin(put(BASE + "/agents/" + agent + "/presence"), tenant, "{}"))).isEqualTo(400);
        assertThat(status(admin(put(BASE + "/agents/" + agent + "/presence"), tenant, null))).isEqualTo(400);
    }

    @Test
    void aHeartbeatCanBeDatedAheadSoATestSessionDoesNotGoStale() throws Exception {
        long tenant = newTenant();
        long agent = newAgent(tenant, "ana", "ONLINE");

        MvcResult ahead = admin(put(BASE + "/agents/" + agent + "/presence"), tenant, "{\"status\":\"ONLINE\",\"validForMinutes\":120}");
        assertThat(status(ahead)).isEqualTo(200);
        assertThat(jdbc.sql("SELECT last_seen_at > now() + interval '119 minutes' FROM chat_agent_presence WHERE tenant_id = :t AND agent_id = :a")
                .param("t", tenant).param("a", agent).query(Boolean.class).single()).isTrue();

        // the same on creation
        MvcResult created = admin(post(BASE + "/agents"), tenant, "{\"name\":\"bo\",\"presence\":\"ONLINE\",\"validForMinutes\":1440}");
        assertThat(status(created)).isEqualTo(201);
        assertThat(jdbc.sql("SELECT last_seen_at > now() + interval '1439 minutes' FROM chat_agent_presence WHERE tenant_id = :t AND agent_id = :a")
                .param("t", tenant).param("a", id(created)).query(Boolean.class).single()).isTrue();

        // out of range is refused and changes nothing
        for (String value : List.of("-1", "1441")) {
            assertThat(status(admin(put(BASE + "/agents/" + agent + "/presence"), tenant, "{\"status\":\"ONLINE\",\"validForMinutes\":" + value + "}"))).isEqualTo(400);
            assertThat(status(admin(post(BASE + "/agents"), tenant, "{\"name\":\"c\",\"validForMinutes\":" + value + "}"))).isEqualTo(400);
        }
        assertThat(jdbc.sql("SELECT count(*) FROM chat_agent WHERE tenant_id = :t").param("t", tenant).query(Long.class).single()).isEqualTo(2L);
    }

    @Test
    void exclusionsAreAddedAndRemoved() throws Exception {
        long tenant = newTenant();
        long inbox = newInbox(tenant, "support");
        long agent = newAgent(tenant, "ana", "ONLINE", inbox);
        String path = BASE + "/inboxes/" + inbox + "/exclusions/" + agent;

        assertThat(status(admin(put(path), tenant, null))).isEqualTo(200);                       // no reason
        assertThat(status(admin(put(path), tenant, "{\"reason\":\"changed\"}"))).isEqualTo(200); // replaced
        assertThat(jdbc.sql("SELECT reason FROM allocation_routing_exclusion WHERE tenant_id = :t AND agent_id = :a")
                .param("t", tenant).param("a", agent).query(String.class).single()).isEqualTo("changed");
        assertThat(status(admin(put(path), tenant, "{\"reason\":\"" + "r".repeat(101) + "\"}"))).isEqualTo(400);

        assertThat((Integer) JsonPath.read(text(admin(delete(path), tenant, null)), "$.removed")).isEqualTo(1);
        assertThat((Integer) JsonPath.read(text(admin(delete(path), tenant, null)), "$.removed")).isEqualTo(0);
    }

    // ---------------------------------------------------------------- conversations

    @Test
    void conversationsAreValidatedAndListed() throws Exception {
        long tenant = newTenant();
        long one = newInbox(tenant, "one");
        long two = newInbox(tenant, "two");
        long first = newConversation(tenant, one);
        long second = newConversation(tenant, two);
        newConversation(tenant, two);

        assertThat(status(admin(post(BASE + "/conversations"), tenant, "{}"))).isEqualTo(400);
        assertThat(status(admin(post(BASE + "/conversations"), tenant, null))).isEqualTo(400);
        MvcResult noInbox = admin(post(BASE + "/conversations"), tenant, "{\"inboxId\":999999}");
        assertThat(status(noInbox)).isEqualTo(404);
        assertThat(problem(noInbox)).endsWith("inbox-not-found");
        assertThat(status(admin(post(BASE + "/conversations"), tenant, "{\"inboxId\":" + one + ",\"skillIds\":[999999]}"))).isEqualTo(400);
        assertThat(status(admin(post(BASE + "/conversations"), tenant, "{\"inboxId\":" + one + ",\"skillIds\":[null]}"))).isEqualTo(400);

        // newest first; filters; the limit must be between 1 and 100
        assertThat((List<?>) JsonPath.read(text(send(get(BASE + "/conversations"), tenant, "SUPERVISOR", null)), "$.conversations")).hasSize(3);
        assertThat((List<?>) JsonPath.read(text(send(get(BASE + "/conversations?inboxId=" + two), tenant, "SUPERVISOR", null)), "$.conversations")).hasSize(2);
        assertThat((List<?>) JsonPath.read(text(send(get(BASE + "/conversations?status=CLOSED"), tenant, "SUPERVISOR", null)), "$.conversations")).isEmpty();
        assertThat((List<?>) JsonPath.read(text(send(get(BASE + "/conversations?limit=1"), tenant, "SUPERVISOR", null)), "$.conversations")).hasSize(1);
        assertThat((List<?>) JsonPath.read(text(send(get(BASE + "/conversations?limit=100&status="), tenant, "SUPERVISOR", null)), "$.conversations")).hasSize(3);
        assertThat(status(send(get(BASE + "/conversations?limit=0"), tenant, "SUPERVISOR", null))).isEqualTo(400);
        assertThat(status(send(get(BASE + "/conversations?limit=101"), tenant, "SUPERVISOR", null))).isEqualTo(400);
        assertThat(((Number) JsonPath.read(text(send(get(BASE + "/conversations?inboxId=" + one), tenant, "SUPERVISOR", null)), "$.conversations[0].id")).longValue()).isEqualTo(first);
        assertThat(status(send(get(BASE + "/conversations?status=NOPE"), tenant, "SUPERVISOR", null))).isEqualTo(400);
        assertThat(status(send(get(BASE + "/conversations?inboxId=abc"), tenant, "SUPERVISOR", null))).isEqualTo(400);
        assertThat(second).isGreaterThan(first);
    }

    // ---------------------------------------------------------------- not found, isolation

    @Test
    void anUnknownTenantAndUnknownIdsAreNotFound() throws Exception {
        long unknownTenant = 987654321L;
        assertThat(problem(admin(post(BASE + "/inboxes"), unknownTenant, "{\"name\":\"x\"}"))).endsWith("tenant-not-found");
        assertThat(status(send(get(BASE + "/inboxes"), unknownTenant, "SUPERVISOR", null))).isEqualTo(404);
        assertThat(status(send(get(BASE + "/agents"), unknownTenant, "SUPERVISOR", null))).isEqualTo(404);

        long tenant = newTenant();
        long inbox = newInbox(tenant, "support");
        long agent = newAgent(tenant, "ana", "ONLINE", inbox);
        assertThat(status(admin(put(BASE + "/agents/999999/presence"), tenant, "{\"status\":\"ONLINE\"}"))).isEqualTo(404);
        assertThat(status(admin(put(BASE + "/agents/999999/inboxes"), tenant, "{}"))).isEqualTo(404);
        assertThat(status(admin(put(BASE + "/agents/999999/skills"), tenant, "{}"))).isEqualTo(404);
        assertThat(problem(admin(put(BASE + "/inboxes/" + inbox + "/exclusions/999999"), tenant, null))).endsWith("agent-not-found");
        assertThat(problem(admin(put(BASE + "/inboxes/999999/exclusions/" + agent), tenant, null))).endsWith("inbox-not-found");
        assertThat(status(admin(delete(BASE + "/inboxes/999999/exclusions/" + agent), tenant, null))).isEqualTo(404);

        // another tenant cannot touch this tenant's agent
        long other = newTenant();
        assertThat(status(admin(put(BASE + "/agents/" + agent + "/presence"), other, "{\"status\":\"OFFLINE\"}"))).isEqualTo(404);
        assertThat((List<?>) JsonPath.read(text(send(get(BASE + "/agents"), other, "SUPERVISOR", null)), "$.agents")).isEmpty();
    }

    @Test
    void anAgentCreatedBehindTheApisBackHasNoPresenceYet() throws Exception {
        long tenant = newTenant();
        jdbc.sql("INSERT INTO chat_agent(tenant_id, name) VALUES (:t, 'sql-agent')").param("t", tenant).update();

        String agents = text(send(get(BASE + "/agents"), tenant, "SUPERVISOR", null));

        assertThat((List<?>) JsonPath.read(agents, "$.agents")).hasSize(1);
        assertThat((Object) JsonPath.read(agents, "$.agents[0].presence")).isNull();
        assertThat((List<?>) JsonPath.read(agents, "$.agents[0].inboxIds")).isEmpty();
    }

    @Test
    void presenceSaysWhetherTheEngineWouldStillAcceptTheHeartbeat() throws Exception {
        long tenant = newTenant();
        long agent = newAgent(tenant, "ana", "ONLINE");
        jdbc.sql("UPDATE chat_agent_presence SET last_seen_at = now() - interval '2 minutes' WHERE tenant_id = :t AND agent_id = :a")
                .param("t", tenant).param("a", agent).update();

        String agents = text(send(get(BASE + "/agents"), tenant, "SUPERVISOR", null));
        assertThat((Boolean) JsonPath.read(agents, "$.agents[0].presence.fresh")).isFalse();

        MvcResult beat = admin(put(BASE + "/agents/" + agent + "/presence"), tenant, "{\"status\":\"ONLINE\"}");
        assertThat((Boolean) JsonPath.read(text(beat), "$.presence.fresh")).isTrue();
        // keys always come in the same order (Map.of would shuffle them from one run to the next)
        assertThat(text(beat)).startsWith("{\"agentId\":" + agent + ",\"presence\":{\"status\":\"ONLINE\",\"lastSeenAt\":");
        long inbox = newInbox(tenant, "one");
        assertThat(text(admin(put(BASE + "/agents/" + agent + "/inboxes"), tenant, "{\"inboxIds\":[" + inbox + "]}")))
                .startsWith("{\"agentId\":" + agent + ",\"inboxIds\":");
        assertThat(text(admin(put(BASE + "/agents/" + agent + "/skills"), tenant, "{\"skills\":[]}")))
                .startsWith("{\"agentId\":" + agent + ",\"skills\":");
    }
}
