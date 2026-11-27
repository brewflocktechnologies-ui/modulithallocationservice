package com.javatechie.modulithallocationservice.chatallocation.api;

import com.javatechie.modulithallocationservice.chatallocation.ChatFixture;
import com.javatechie.modulithallocationservice.chatallocation.PostgresIntegrationTest;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.web.context.WebApplicationContext;

import java.time.Instant;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;

/** SEC-1 in JWT mode: the tenant and role come from a signed token and nowhere else. */
@SpringBootTest(properties = {
        "allocation.scheduling.enabled=false",
        "allocation.queue.enabled=false",
        "allocation.queue.dispatcher-enabled=false",
        "allocation.security.mode=JWT",
        "allocation.security.jwt-secret=0123456789abcdef0123456789abcdef",
        "allocation.rate-limit.enabled=false",
        "allocation.engine.cache-ttl=0s"})
@Import(ChatFixture.class)
class JwtApiTests extends PostgresIntegrationTest {

    private static final String SECRET = "0123456789abcdef0123456789abcdef";

    @Autowired
    WebApplicationContext context;
    @Autowired
    CorrelationIdFilter correlationFilter;
    @Autowired
    ChatFixture fx;

    MockMvc mvc;

    @BeforeEach
    void setUp() {
        mvc = MockMvcBuilders.webAppContextSetup(context).addFilters(correlationFilter).build();
    }

    private static String token(long tenant, String role, Long agent, long expiresIn) {
        String claims = "{\"tenant_id\":" + tenant + ",\"role\":\"" + role + "\",\"sub\":\"user-1\""
                + (agent == null ? "" : ",\"agent_id\":" + agent)
                + ",\"exp\":" + (Instant.now().getEpochSecond() + expiresIn) + "}";
        return SecurityUnitTests.hs256(SECRET, claims);
    }

    private static MockHttpServletRequestBuilder bearer(MockHttpServletRequestBuilder request, String token) {
        return request.header("Authorization", "Bearer " + token).header("Idempotency-Key", UUID.randomUUID().toString());
    }

    private static String url(long conversation) {
        return "/api/v1/conversations/" + conversation + "/assignment";
    }

    private record World(long tenant, long inbox, long agent, long conversation) {
    }

    private World world() {
        long tenant = fx.tenant();
        long inbox = fx.inbox(tenant, null);
        return new World(tenant, inbox, fx.onlineAgent(tenant, inbox), fx.openConversation(tenant, inbox));
    }

    @Test
    void aRequestWithoutATokenIs401WithAChallenge() throws Exception {
        MvcResult result = mvc.perform(get(url(1)).header("X-Tenant-Id", 1)).andReturn();

        assertThat(result.getResponse().getStatus()).isEqualTo(401);
        assertThat(result.getResponse().getHeader("WWW-Authenticate")).isEqualTo("Bearer");
        assertThat(result.getResponse().getContentType()).startsWith("application/problem+json");
        assertThat(result.getResponse().getContentAsString()).contains("urn:chatallocation:problem:unauthorized");
    }

    @Test
    void aForgedExpiredOrIncompleteTokenIs401() throws Exception {
        World w = world();
        String forged = SecurityUnitTests.hs256("another-secret-another-secret-12345",
                "{\"tenant_id\":" + w.tenant() + ",\"role\":\"SYSTEM\",\"exp\":" + (Instant.now().getEpochSecond() + 60) + "}");
        String noTenant = SecurityUnitTests.hs256(SECRET,
                "{\"role\":\"SYSTEM\",\"exp\":" + (Instant.now().getEpochSecond() + 60) + "}");
        String noRole = SecurityUnitTests.hs256(SECRET,
                "{\"tenant_id\":1,\"exp\":" + (Instant.now().getEpochSecond() + 60) + "}");

        for (String bad : new String[]{forged, token(w.tenant(), "SYSTEM", null, -5), noTenant, noRole, "garbage"}) {
            assertThat(mvc.perform(bearer(get(url(w.conversation())), bad)).andReturn().getResponse().getStatus())
                    .as(bad).isEqualTo(401);
        }
        assertThat(mvc.perform(get(url(w.conversation())).header("Authorization", "Basic abc")).andReturn()
                .getResponse().getStatus()).isEqualTo(401);
    }

    @Test
    void aValidTokenIsAcceptedAndItsRoleEnforced() throws Exception {
        World w = world();

        assertThat(mvc.perform(bearer(post(url(w.conversation())), token(w.tenant(), "SUPERVISOR", null, 60)))
                .andReturn().getResponse().getStatus()).isEqualTo(201);
        String agentToken = token(w.tenant(), "AGENT", w.agent(), 60);
        assertThat(mvc.perform(bearer(get(url(w.conversation()) + "/candidates"), agentToken)).andReturn()
                .getResponse().getStatus()).isEqualTo(403);
        assertThat(mvc.perform(bearer(get(url(w.conversation())), agentToken)).andReturn()
                .getResponse().getStatus()).isEqualTo(200);
    }

    @Test
    void theTenantHeaderCannotOverrideTheTenantOfTheToken() throws Exception {
        World mine = world();
        World theirs = world();

        // the token says tenant `mine`; the header claims `theirs` and must be ignored
        MvcResult result = mvc.perform(bearer(post(url(theirs.conversation())).header("X-Tenant-Id", theirs.tenant()),
                token(mine.tenant(), "SYSTEM", null, 60))).andReturn();

        assertThat(result.getResponse().getStatus()).isEqualTo(404);
    }

    @Test
    void aStringTenantClaimIsAccepted() throws Exception {
        World w = world();
        String claims = "{\"tenant_id\":\"" + w.tenant() + "\",\"role\":\"supervisor\",\"exp\":"
                + (Instant.now().getEpochSecond() + 60) + "}";

        assertThat(mvc.perform(bearer(post(url(w.conversation())), SecurityUnitTests.hs256(SECRET, claims)))
                .andReturn().getResponse().getStatus()).isEqualTo(201);
        String notANumber = "{\"tenant_id\":\"abc\",\"role\":\"SYSTEM\",\"exp\":" + (Instant.now().getEpochSecond() + 60) + "}";
        assertThat(mvc.perform(bearer(post(url(w.conversation())), SecurityUnitTests.hs256(SECRET, notANumber)))
                .andReturn().getResponse().getStatus()).isEqualTo(401);
    }

    @Test
    void aTooShortSecretStopsTheApplicationFromStarting() {
        com.javatechie.modulithallocationservice.chatallocation.application.AllocationProperties properties =
                new com.javatechie.modulithallocationservice.chatallocation.application.AllocationProperties();
        properties.getSecurity().setMode(com.javatechie.modulithallocationservice.chatallocation.application.AllocationProperties
                .Security.Mode.JWT);
        properties.getSecurity().setJwtSecret("too-short");
        tools.jackson.databind.json.JsonMapper json = tools.jackson.databind.json.JsonMapper.builder().build();

        assertThatThrownBy(() -> new PrincipalInterceptor(properties, new ProblemFactory(json), json,
                java.time.Clock.systemUTC()))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("at least 32 bytes");
    }
}
