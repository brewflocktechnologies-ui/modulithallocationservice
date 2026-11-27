package com.javatechie.modulithallocationservice.chatallocation.api;

import com.jayway.jsonpath.JsonPath;
import com.javatechie.modulithallocationservice.chatallocation.ChatAllocationService;
import com.javatechie.modulithallocationservice.chatallocation.ChatFixture;
import com.javatechie.modulithallocationservice.chatallocation.PostgresIntegrationTest;
import com.javatechie.modulithallocationservice.chatallocation.persistence.IdempotencyRepository;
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

import java.time.Duration;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;

/** The REST contract of spec sections 9 to 11, exercised through the real filter chain on PostgreSQL. */
@Import(ChatFixture.class)
class AllocationApiTests extends PostgresIntegrationTest {

    private static final String PROBLEM = "urn:chatallocation:problem:";

    @Autowired
    WebApplicationContext context;
    @Autowired
    CorrelationIdFilter correlationFilter;
    @Autowired
    ChatFixture fx;
    @Autowired
    JdbcClient jdbc;
    @Autowired
    IdempotencyRepository idempotencyRepository;
    @Autowired
    IdempotencyService idempotencyService;
    @Autowired
    ChatAllocationService engine;

    MockMvc mvc;

    @BeforeEach
    void setUp() {
        mvc = MockMvcBuilders.webAppContextSetup(context).addFilters(correlationFilter).build();
    }

    // ---------------------------------------------------------------- helpers

    private static String key() {
        return UUID.randomUUID().toString();
    }

    private static String assignmentUrl(long conversation) {
        return "/api/v1/conversations/" + conversation + "/assignment";
    }

    private MvcResult call(MockHttpServletRequestBuilder request) throws Exception {
        return mvc.perform(request).andReturn();
    }

    private MvcResult allocate(long tenant, long conversation, String idempotencyKey) throws Exception {
        MockHttpServletRequestBuilder request = post(assignmentUrl(conversation)).header("X-Tenant-Id", tenant);
        if (idempotencyKey != null) {
            request.header("Idempotency-Key", idempotencyKey);
        }
        return call(request);
    }

    private MvcResult release(long tenant, long conversation, String body, String idempotencyKey) throws Exception {
        MockHttpServletRequestBuilder request = delete(assignmentUrl(conversation)).header("X-Tenant-Id", tenant);
        if (body != null) {
            request.contentType(MediaType.APPLICATION_JSON).content(body);
        }
        if (idempotencyKey != null) {
            request.header("Idempotency-Key", idempotencyKey);
        }
        return call(request);
    }

    private MvcResult reassign(long tenant, long conversation, String body, String idempotencyKey) throws Exception {
        MockHttpServletRequestBuilder request = put(assignmentUrl(conversation)).header("X-Tenant-Id", tenant);
        if (body != null) {
            request.contentType(MediaType.APPLICATION_JSON).content(body);
        }
        if (idempotencyKey != null) {
            request.header("Idempotency-Key", idempotencyKey);
        }
        return call(request);
    }

    private static int status(MvcResult result) {
        return result.getResponse().getStatus();
    }

    private static String body(MvcResult result) throws Exception {
        return result.getResponse().getContentAsString();
    }

    private static Object path(MvcResult result, String jsonPath) throws Exception {
        return JsonPath.read(body(result), jsonPath);
    }

    private static void assertProblem(MvcResult result, int status, String typeSuffix) throws Exception {
        assertThat(status(result)).isEqualTo(status);
        assertThat(result.getResponse().getContentType()).startsWith("application/problem+json");
        assertThat(path(result, "$.type")).isEqualTo(PROBLEM + typeSuffix);
        assertThat(path(result, "$.status")).isEqualTo(status);
    }

    private long idOf(MvcResult result, String jsonPath) throws Exception {
        return ((Number) path(result, jsonPath)).longValue();
    }

    // ---------------------------------------------------------------- API-1 allocate

    @Test
    void allocateReturns201WithLocationAndTheAssignment() throws Exception {
        long tenant = fx.tenant();
        long inbox = fx.inbox(tenant, null);
        long agent = fx.onlineAgent(tenant, inbox);
        long conversation = fx.openConversation(tenant, inbox);

        MvcResult result = allocate(tenant, conversation, key());

        assertThat(status(result)).isEqualTo(201);
        assertThat(result.getResponse().getContentType()).startsWith("application/json");
        assertThat(result.getResponse().getHeader("Location")).isEqualTo(assignmentUrl(conversation));
        assertThat(path(result, "$.state")).isEqualTo("ASSIGNED");
        assertThat(idOf(result, "$.assignment.agentId")).isEqualTo(agent);
        assertThat(path(result, "$.assignment.status")).isEqualTo("ACTIVE");
        assertThat(path(result, "$.assignment.strategy")).isEqualTo("BALANCED");
        assertThat(path(result, "$.decision.strategyUsed")).isEqualTo("BALANCED");
        assertThat(path(result, "$.queue")).isNull();
        assertThat((String) path(result, "$.correlationId")).isEqualTo(result.getResponse().getHeader("X-Correlation-Id"));
        assertThat(fx.counter(tenant, agent)).isEqualTo(1);
    }

    @Test
    void callerSuppliedCorrelationIdIsEchoedIntoTheBody() throws Exception {
        long tenant = fx.tenant();
        long inbox = fx.inbox(tenant, null);
        fx.onlineAgent(tenant, inbox);
        long conversation = fx.openConversation(tenant, inbox);

        MvcResult result = call(post(assignmentUrl(conversation)).header("X-Tenant-Id", tenant)
                .header("Idempotency-Key", key()).header("X-Correlation-Id", "trace-42"));

        assertThat(result.getResponse().getHeader("X-Correlation-Id")).isEqualTo("trace-42");
        assertThat(path(result, "$.correlationId")).isEqualTo("trace-42");
    }

    @Test
    void allocateValidatesTheEnvelope() throws Exception {
        long tenant = fx.tenant();
        long inbox = fx.inbox(tenant, null);
        long conversation = fx.openConversation(tenant, inbox);

        assertProblem(allocate(tenant, conversation, null), 400, "validation-error");          // key is required
        assertProblem(allocate(tenant, conversation, "not-a-uuid"), 400, "validation-error");
        assertProblem(call(post(assignmentUrl(conversation)).header("Idempotency-Key", key())),
                400, "validation-error");                                                       // no tenant
        assertProblem(call(post("/api/v1/conversations/abc/assignment").header("X-Tenant-Id", tenant)
                .header("Idempotency-Key", key())), 400, "validation-error");                   // bad path id
        assertThat(fx.totalActiveAssignments(tenant)).isZero();
    }

    @Test
    void retryWithTheSameKeyReplaysTheOriginalResponse() throws Exception {
        long tenant = fx.tenant();
        long inbox = fx.inbox(tenant, null);
        long agent = fx.onlineAgent(tenant, inbox);
        long conversation = fx.openConversation(tenant, inbox);
        String key = key();

        MvcResult first = allocate(tenant, conversation, key);
        MvcResult retry = allocate(tenant, conversation, key);

        assertThat(status(retry)).isEqualTo(201);
        assertThat(body(retry)).isEqualTo(body(first));                        // byte for byte
        assertThat(retry.getResponse().getHeader("Idempotent-Replay")).isEqualTo("true");
        assertThat(first.getResponse().getHeader("Idempotent-Replay")).isNull();
        assertThat(fx.counter(tenant, agent)).isEqualTo(1);
        assertThat(fx.totalActiveAssignments(tenant)).isEqualTo(1);
    }

    @Test
    void sameKeyForADifferentRequestIsRejected() throws Exception {
        long tenant = fx.tenant();
        long inbox = fx.inbox(tenant, null);
        fx.onlineAgents(tenant, inbox, 2);
        String key = key();
        allocate(tenant, fx.openConversation(tenant, inbox), key);

        MvcResult reused = allocate(tenant, fx.openConversation(tenant, inbox), key);

        assertProblem(reused, 422, "idempotency-key-reused");
        assertThat(fx.totalActiveAssignments(tenant)).isEqualTo(1);
    }

    @Test
    void sameKeyInAnotherTenantOrForAnotherOperationIsADifferentKey() throws Exception {
        long tenantA = fx.tenant();
        long inboxA = fx.inbox(tenantA, null);
        fx.onlineAgent(tenantA, inboxA);
        long conversationA = fx.openConversation(tenantA, inboxA);
        long tenantB = fx.tenant();
        long inboxB = fx.inbox(tenantB, null);
        fx.onlineAgent(tenantB, inboxB);
        long conversationB = fx.openConversation(tenantB, inboxB);
        String shared = key();

        assertThat(status(allocate(tenantA, conversationA, shared))).isEqualTo(201);
        assertThat(status(allocate(tenantB, conversationB, shared))).isEqualTo(201);
        // the key was used for ALLOCATE; the same text is free for RELEASE
        assertThat(status(release(tenantA, conversationA, "{\"reason\":\"RESOLVED\"}", shared))).isEqualTo(200);
    }

    @Test
    void secondAllocationWithAnotherKeyReportsAlreadyAssigned() throws Exception {
        long tenant = fx.tenant();
        long inbox = fx.inbox(tenant, null);
        long agent = fx.onlineAgent(tenant, inbox);
        long conversation = fx.openConversation(tenant, inbox);
        allocate(tenant, conversation, key());

        MvcResult again = allocate(tenant, conversation, key());

        assertProblem(again, 409, "already-assigned");
        assertThat(idOf(again, "$.assignment.agentId")).isEqualTo(agent);
        assertThat(fx.totalActiveAssignments(tenant)).isEqualTo(1);
    }

    @Test
    void refusalsAreProblemDetailsWithReasonCodesOnly() throws Exception {
        long tenant = fx.tenant();
        long inbox = fx.inbox(tenant, null);
        long agent = fx.onlineAgent(tenant, inbox);
        fx.agentCapacity(tenant, agent, null, 1);
        allocate(tenant, fx.openConversation(tenant, inbox), key());

        MvcResult full = allocate(tenant, fx.openConversation(tenant, inbox), key());
        assertProblem(full, 409, "no-capacity");
        assertThat(path(full, "$.state")).isEqualTo("UNASSIGNED");
        assertThat(idOf(full, "$.rejections[0].agentId")).isEqualTo(agent);
        assertThat(path(full, "$.rejections[0].reason")).isEqualTo("AT_CAPACITY");

        long emptyInbox = fx.inbox(tenant, null);
        assertProblem(allocate(tenant, fx.openConversation(tenant, emptyInbox), key()), 409, "no-eligible-agent");

        MvcResult resolved = allocate(tenant, fx.conversation(tenant, inbox, "RESOLVED"), key());
        assertProblem(resolved, 422, "conversation-not-allocatable");
        assertThat(path(resolved, "$.conversationStatus")).isEqualTo("RESOLVED");

        assertProblem(allocate(tenant, Long.MAX_VALUE, key()), 404, "conversation-not-found");
        // another tenant's conversation looks exactly like a missing one (SEC-1)
        assertProblem(allocate(fx.tenant(), fx.openConversation(tenant, inbox), key()), 404, "conversation-not-found");
    }

    @Test
    void refusedOutcomesAreReplayedToo() throws Exception {
        long tenant = fx.tenant();
        long inbox = fx.inbox(tenant, null);
        long conversation = fx.openConversation(tenant, inbox);
        String key = key();
        MvcResult first = allocate(tenant, conversation, key);
        fx.onlineAgent(tenant, inbox);               // the world changed: a fresh call would now succeed

        MvcResult retry = allocate(tenant, conversation, key);

        assertProblem(first, 409, "no-eligible-agent");
        assertThat(status(retry)).isEqualTo(409);
        assertThat(body(retry)).isEqualTo(body(first));
        assertThat(retry.getResponse().getHeader("Idempotent-Replay")).isEqualTo("true");
    }

    // ---------------------------------------------------------------- idempotency edge cases (FR-18)

    private String hashOfAllocate(long conversation) {
        return RequestHasher.hash(AllocationApiService.OP_ALLOCATE, conversation, java.util.Map.of());
    }

    @Test
    void aRequestStillInProgressIsToldToWait() throws Exception {
        long tenant = fx.tenant();
        long inbox = fx.inbox(tenant, null);
        fx.onlineAgent(tenant, inbox);
        long conversation = fx.openConversation(tenant, inbox);
        String key = key();
        idempotencyRepository.tryBegin(tenant, key, AllocationApiService.OP_ALLOCATE, hashOfAllocate(conversation),
                Duration.ofHours(1));

        MvcResult result = allocate(tenant, conversation, key);

        assertProblem(result, 409, "request-in-progress");
        assertThat(result.getResponse().getHeader("Retry-After")).isEqualTo("1");
        assertThat(fx.totalActiveAssignments(tenant)).isZero();
    }

    @Test
    void anAbandonedRecordWithNothingCommittedAllocatesNormally() throws Exception {
        long tenant = fx.tenant();
        long inbox = fx.inbox(tenant, null);
        long agent = fx.onlineAgent(tenant, inbox);
        long conversation = fx.openConversation(tenant, inbox);
        String key = key();
        idempotencyRepository.tryBegin(tenant, key, AllocationApiService.OP_ALLOCATE, hashOfAllocate(conversation),
                Duration.ofHours(1));
        age(tenant, key);                                       // the instance "died" 10 minutes ago

        MvcResult result = allocate(tenant, conversation, key);

        assertThat(status(result)).isEqualTo(201);
        assertThat(idOf(result, "$.assignment.agentId")).isEqualTo(agent);
        assertThat(recordStatus(tenant, key)).isEqualTo("COMPLETED");
        assertThat(allocate(tenant, conversation, key).getResponse().getHeader("Idempotent-Replay")).isEqualTo("true");
    }

    @Test
    void anAbandonedRecordWhoseAllocationDidCommitIsCompletedWithoutAllocatingAgain() throws Exception {
        long tenant = fx.tenant();
        long inbox = fx.inbox(tenant, null);
        long agent = fx.onlineAgent(tenant, inbox);
        long conversation = fx.openConversation(tenant, inbox);
        String key = key();
        idempotencyRepository.tryBegin(tenant, key, AllocationApiService.OP_ALLOCATE, hashOfAllocate(conversation),
                Duration.ofHours(1));
        engine.allocate(tenant, conversation);                  // committed, then the instance died before completing
        age(tenant, key);

        MvcResult result = allocate(tenant, conversation, key);

        assertThat(status(result)).isEqualTo(201);              // the original answer, not 409 already-assigned
        assertThat(idOf(result, "$.assignment.agentId")).isEqualTo(agent);
        assertThat(fx.counter(tenant, agent)).isEqualTo(1);
        assertThat(fx.totalActiveAssignments(tenant)).isEqualTo(1);
        assertThat(recordStatus(tenant, key)).isEqualTo("COMPLETED");
    }

    @Test
    void anExpiredRecordIsReplacedInsteadOfBlockingTheKey() throws Exception {
        long tenant = fx.tenant();
        long inbox = fx.inbox(tenant, null);
        fx.onlineAgents(tenant, inbox, 2);
        String key = key();
        allocate(tenant, fx.openConversation(tenant, inbox), key);
        jdbc.sql("UPDATE allocation_idempotency SET expires_at = now() - interval '1 minute' "
                + "WHERE tenant_id = :t AND idempotency_key = :k").param("t", tenant).param("k", key).update();

        // different conversation, same key: would be 422 if the old record were still live
        MvcResult result = allocate(tenant, fx.openConversation(tenant, inbox), key);

        assertThat(status(result)).isEqualTo(201);
        assertThat(result.getResponse().getHeader("Idempotent-Replay")).isNull();
    }

    @Test
    void purgeRemovesOnlyExpiredRecords() {
        long tenant = fx.tenant();
        idempotencyRepository.tryBegin(tenant, "expired", "ALLOCATE", "h".repeat(64), Duration.ofHours(1));
        idempotencyRepository.tryBegin(tenant, "live", "ALLOCATE", "h".repeat(64), Duration.ofHours(1));
        jdbc.sql("UPDATE allocation_idempotency SET expires_at = now() - interval '1 second' "
                + "WHERE tenant_id = :t AND idempotency_key = 'expired'").param("t", tenant).update();

        assertThat(idempotencyService.purgeExpired()).isGreaterThanOrEqualTo(1);
        idempotencyService.scheduledPurge();

        assertThat(recordCount(tenant)).isEqualTo(1);
        assertThat(recordStatus(tenant, "live")).isEqualTo("IN_PROGRESS");
    }

    @Test
    void takeOverOfAnAbandonedRecordHappensOnlyOnce() {
        long tenant = fx.tenant();
        String hash = "a".repeat(64);
        idempotencyRepository.tryBegin(tenant, "k", "ALLOCATE", hash, Duration.ofHours(1));

        assertThat(idempotencyRepository.takeOver(tenant, "k", "ALLOCATE", hash, Duration.ofSeconds(30)))
                .as("not abandoned yet").isFalse();
        age(tenant, "k");
        assertThat(idempotencyRepository.takeOver(tenant, "k", "ALLOCATE", hash, Duration.ofSeconds(30))).isTrue();
        assertThat(idempotencyRepository.takeOver(tenant, "k", "ALLOCATE", hash, Duration.ofSeconds(30)))
                .as("the clock restarted, so a second retry loses").isFalse();
    }

    private void age(long tenant, String key) {
        jdbc.sql("UPDATE allocation_idempotency SET created_at = now() - interval '10 minutes' "
                + "WHERE tenant_id = :t AND idempotency_key = :k").param("t", tenant).param("k", key).update();
    }

    private String recordStatus(long tenant, String key) {
        return jdbc.sql("SELECT status FROM allocation_idempotency WHERE tenant_id = :t AND idempotency_key = :k")
                .param("t", tenant).param("k", key).query(String.class).single();
    }

    private long recordCount(long tenant) {
        return jdbc.sql("SELECT count(*) FROM allocation_idempotency WHERE tenant_id = :t")
                .param("t", tenant).query(Long.class).single();
    }

    // ---------------------------------------------------------------- API-2 release

    @Test
    void releaseFreesCapacityAndIsIdempotent() throws Exception {
        long tenant = fx.tenant();
        long inbox = fx.inbox(tenant, null);
        long agent = fx.onlineAgent(tenant, inbox);
        long conversation = fx.openConversation(tenant, inbox);
        allocate(tenant, conversation, key());

        MvcResult first = release(tenant, conversation, "{\"reason\":\"RESOLVED\"}", null);
        MvcResult second = release(tenant, conversation, "{\"reason\":\"RESOLVED\"}", null);

        assertThat(status(first)).isEqualTo(200);
        assertThat(path(first, "$.state")).isEqualTo("UNASSIGNED");
        assertThat(path(first, "$.assignment.status")).isEqualTo("RELEASED");
        assertThat(path(first, "$.assignment.releaseReason")).isEqualTo("RESOLVED");
        assertThat(status(second)).isEqualTo(200);
        assertThat(fx.counter(tenant, agent)).isZero();
    }

    @Test
    void releaseWithoutBodyDefaultsToManualAndSupportsAKey() throws Exception {
        long tenant = fx.tenant();
        long inbox = fx.inbox(tenant, null);
        fx.onlineAgent(tenant, inbox);
        long conversation = fx.openConversation(tenant, inbox);
        allocate(tenant, conversation, key());
        String key = key();

        MvcResult first = release(tenant, conversation, null, key);
        MvcResult retry = release(tenant, conversation, null, key);

        assertThat(path(first, "$.assignment.releaseReason")).isEqualTo("MANUAL");
        assertThat(body(retry)).isEqualTo(body(first));
        assertThat(retry.getResponse().getHeader("Idempotent-Replay")).isEqualTo("true");
        assertThat(status(release(tenant, conversation, "{}", null))).isEqualTo(200);   // empty body object
    }

    @Test
    void releaseRejectsBadInput() throws Exception {
        long tenant = fx.tenant();
        long inbox = fx.inbox(tenant, null);
        fx.onlineAgent(tenant, inbox);
        long conversation = fx.openConversation(tenant, inbox);
        allocate(tenant, conversation, key());

        assertProblem(release(tenant, conversation, "{\"reason\":\"REASSIGNED\"}", null), 400, "validation-error");
        assertProblem(release(tenant, conversation, "{\"reason\":\"nonsense\"}", null), 400, "validation-error");
        assertProblem(release(tenant, conversation, "{\"reason\":\"MANUAL\"}", "not-a-uuid"), 400, "validation-error");
        assertThat(fx.totalActiveAssignments(tenant)).isEqualTo(1);
    }

    @Test
    void releaseOfMissingThingsIs404() throws Exception {
        long tenant = fx.tenant();
        long inbox = fx.inbox(tenant, null);
        long neverAssigned = fx.openConversation(tenant, inbox);

        assertProblem(release(tenant, neverAssigned, null, null), 404, "assignment-not-found");
        assertProblem(release(tenant, Long.MAX_VALUE, null, null), 404, "conversation-not-found");
    }

    // ---------------------------------------------------------------- API-3 reassign

    @Test
    void reassignMovesTheConversationAndRemembersThePreviousEpisode() throws Exception {
        long tenant = fx.tenant();
        long inbox = fx.inbox(tenant, null);
        long first = fx.onlineAgent(tenant, inbox);
        long second = fx.onlineAgent(tenant, inbox);
        long conversation = fx.openConversation(tenant, inbox);
        allocate(tenant, conversation, key());

        MvcResult moved = reassign(tenant, conversation, "{\"targetAgentId\":" + second + "}", null);

        assertThat(status(moved)).isEqualTo(200);
        assertThat(idOf(moved, "$.assignment.agentId")).isEqualTo(second);
        assertThat(idOf(moved, "$.previous.agentId")).isEqualTo(first);
        assertThat(path(moved, "$.previous.releaseReason")).isEqualTo("REASSIGNED");
        assertThat(fx.counter(tenant, first)).isZero();
        assertThat(fx.counter(tenant, second)).isEqualTo(1);
        // already there: nothing changes
        MvcResult same = reassign(tenant, conversation, "{\"targetAgentId\":" + second + "}", null);
        assertThat(status(same)).isEqualTo(200);
        assertThat(same.getResponse().getContentAsString()).doesNotContain("previous");
    }

    @Test
    void reassignIsIdempotentPerKeyAndHashesTheTarget() throws Exception {
        long tenant = fx.tenant();
        long inbox = fx.inbox(tenant, null);
        long first = fx.onlineAgent(tenant, inbox);
        long second = fx.onlineAgent(tenant, inbox);
        long conversation = fx.openConversation(tenant, inbox);
        allocate(tenant, conversation, key());
        String key = key();
        String toSecond = "{\"targetAgentId\":" + second + "}";

        MvcResult moved = reassign(tenant, conversation, toSecond, key);
        MvcResult retry = reassign(tenant, conversation, toSecond, key);
        MvcResult differentBody = reassign(tenant, conversation, "{\"targetAgentId\":" + first + "}", key);

        assertThat(body(retry)).isEqualTo(body(moved));
        assertThat(retry.getResponse().getHeader("Idempotent-Replay")).isEqualTo("true");
        assertProblem(differentBody, 422, "idempotency-key-reused");
        assertThat(fx.counter(tenant, second)).isEqualTo(1);
    }

    @Test
    void reassignRefusalsAreExplained() throws Exception {
        long tenant = fx.tenant();
        long inbox = fx.inbox(tenant, null);
        fx.onlineAgent(tenant, inbox);
        long offline = fx.onlineAgent(tenant, inbox);
        fx.presence(tenant, offline, "OFFLINE", Duration.ZERO);
        long full = fx.onlineAgent(tenant, inbox);
        fx.agentCapacity(tenant, full, null, 1);
        long conversation = fx.openConversation(tenant, inbox);
        long unassigned = fx.openConversation(tenant, inbox);
        allocate(tenant, conversation, key());
        reassign(tenant, allocateAnother(tenant, inbox), "{\"targetAgentId\":" + full + "}", null);   // fills 'full' (1 of 1)
        long otherTenant = fx.tenant();
        long otherTenantAgent = fx.onlineAgent(otherTenant, fx.inbox(otherTenant, null));

        MvcResult notEligible = reassign(tenant, conversation, "{\"targetAgentId\":" + offline + "}", null);
        assertProblem(notEligible, 409, "agent-not-eligible");
        assertThat(path(notEligible, "$.reason")).isEqualTo("OFFLINE");
        assertThat(status(reassign(tenant, conversation, "{\"targetAgentId\":" + offline + ",\"force\":true}", null)))
                .isEqualTo(200);                                  // force skips presence (Q6)
        assertProblem(reassign(tenant, conversation, "{\"targetAgentId\":" + full + "}", null),
                409, "target-at-capacity");
        assertProblem(reassign(tenant, unassigned, "{\"targetAgentId\":" + offline + "}", null),
                409, "assignment-not-active");
        assertProblem(reassign(tenant, conversation, "{\"targetAgentId\":" + otherTenantAgent + "}", null),
                404, "agent-not-found");
        assertProblem(reassign(tenant, Long.MAX_VALUE, "{\"targetAgentId\":" + offline + "}", null),
                404, "conversation-not-found");
    }

    /** Allocates a fresh conversation through the engine and returns its id. */
    private long allocateAnother(long tenant, long inbox) {
        long conversation = fx.openConversation(tenant, inbox);
        engine.allocate(tenant, conversation);
        return conversation;
    }

    @Test
    void reassignRejectsMalformedRequests() throws Exception {
        long tenant = fx.tenant();
        long inbox = fx.inbox(tenant, null);
        long agent = fx.onlineAgent(tenant, inbox);
        long conversation = fx.openConversation(tenant, inbox);

        assertProblem(reassign(tenant, conversation, "{}", null), 400, "validation-error");          // no target
        assertProblem(reassign(tenant, conversation, null, null), 400, "validation-error");          // no body
        assertProblem(reassign(tenant, conversation, "{not json", null), 400, "validation-error");
        assertProblem(reassign(tenant, conversation, "{\"targetAgentId\":" + agent + "}", "nope"),
                400, "validation-error");
    }

    // ---------------------------------------------------------------- API-4 status, API-5 candidates, API-6 capacity

    @Test
    void statusShowsStateAndHistory() throws Exception {
        long tenant = fx.tenant();
        long inbox = fx.inbox(tenant, null);
        fx.onlineAgent(tenant, inbox);
        long conversation = fx.openConversation(tenant, inbox);

        MvcResult before = call(get(assignmentUrl(conversation)).header("X-Tenant-Id", tenant));
        assertThat(path(before, "$.state")).isEqualTo("UNASSIGNED");
        assertThat(path(before, "$.assignment")).isNull();

        allocate(tenant, conversation, key());
        release(tenant, conversation, null, null);
        allocate(tenant, conversation, key());
        MvcResult after = call(get(assignmentUrl(conversation)).header("X-Tenant-Id", tenant));

        assertThat(path(after, "$.state")).isEqualTo("ASSIGNED");
        assertThat(path(after, "$.assignment.status")).isEqualTo("ACTIVE");
        assertThat(JsonPath.<java.util.List<?>>read(body(after), "$.history")).hasSize(2);   // latest first
        assertThat(path(after, "$.history[0].status")).isEqualTo("ACTIVE");
        assertThat(path(after, "$.history[1].status")).isEqualTo("RELEASED");
        assertProblem(call(get(assignmentUrl(Long.MAX_VALUE)).header("X-Tenant-Id", tenant)), 404, "conversation-not-found");
        assertProblem(call(get(assignmentUrl(conversation)).header("X-Tenant-Id", fx.tenant())), 404, "conversation-not-found");
    }

    @Test
    void candidatesPreviewRanksAndExplainsWithoutChangingAnything() throws Exception {
        long tenant = fx.tenant();
        long inbox = fx.inbox(tenant, null);
        long busy = fx.onlineAgent(tenant, inbox);
        long idle = fx.onlineAgent(tenant, inbox);
        long offline = fx.onlineAgent(tenant, inbox);
        fx.presence(tenant, offline, "OFFLINE", Duration.ZERO);
        engine.allocate(tenant, fx.openConversation(tenant, inbox));                // -> busy (lowest id)
        long conversation = fx.openConversation(tenant, inbox);

        MvcResult result = call(get(assignmentUrl(conversation) + "/candidates").header("X-Tenant-Id", tenant));

        assertThat(status(result)).isEqualTo(200);
        assertThat(path(result, "$.strategyUsed")).isEqualTo("BALANCED");
        assertThat(idOf(result, "$.candidates[0].agentId")).isEqualTo(idle);
        assertThat(idOf(result, "$.candidates[1].agentId")).isEqualTo(busy);
        assertThat(path(result, "$.candidates[0].rankReason")).isEqualTo("utilization=0/3");
        assertThat(idOf(result, "$.rejections[0].agentId")).isEqualTo(offline);
        assertThat(path(result, "$.rejections[0].reason")).isEqualTo("OFFLINE");
        assertThat(fx.totalActiveAssignments(tenant)).as("preview never reserves").isEqualTo(1);
        assertThat(fx.counter(tenant, idle)).isZero();

        assertProblem(call(get(assignmentUrl(Long.MAX_VALUE) + "/candidates").header("X-Tenant-Id", tenant)),
                404, "conversation-not-found");
        assertProblem(call(get(assignmentUrl(fx.conversation(tenant, inbox, "CLOSED")) + "/candidates")
                .header("X-Tenant-Id", tenant)), 422, "conversation-not-allocatable");
    }

    @Test
    void capacityReportsTheLimitPerInboxAndTheSharedCounter() throws Exception {
        long tenant = fx.tenant();
        long inboxX = fx.inbox(tenant, null);
        long inboxY = fx.inbox(tenant, null);
        long agent = fx.onlineAgent(tenant, inboxX);
        fx.join(tenant, agent, inboxY);
        fx.policy(tenant, "INBOX", inboxX, 2, null);
        fx.policy(tenant, "INBOX", inboxY, 4, null);
        engine.allocate(tenant, fx.openConversation(tenant, inboxY));

        MvcResult result = call(get("/api/v1/agents/" + agent + "/allocation-capacity").header("X-Tenant-Id", tenant));

        assertThat(status(result)).isEqualTo(200);
        assertThat(idOf(result, "$.agentId")).isEqualTo(agent);
        assertThat(((Number) path(result, "$.activeChatCount")).intValue()).isEqualTo(1);
        assertThat(idOf(result, "$.inboxes[0].inboxId")).isEqualTo(inboxX);
        assertThat(((Number) path(result, "$.inboxes[0].effectiveCapacity")).intValue()).isEqualTo(2);
        assertThat(((Number) path(result, "$.inboxes[0].utilization")).doubleValue()).isEqualTo(0.5);
        assertThat(((Number) path(result, "$.inboxes[1].effectiveCapacity")).intValue()).isEqualTo(4);
        assertThat(((Number) path(result, "$.inboxes[1].utilization")).doubleValue()).isEqualTo(0.25);
    }

    @Test
    void capacityOfAnAgentWithoutInboxesOrFromAnotherTenant() throws Exception {
        long tenant = fx.tenant();
        long loner = fx.agent(tenant, true, true);

        MvcResult result = call(get("/api/v1/agents/" + loner + "/allocation-capacity").header("X-Tenant-Id", tenant));

        assertThat(status(result)).isEqualTo(200);
        assertThat(((Number) path(result, "$.activeChatCount")).intValue()).isZero();
        assertThat(JsonPath.<java.util.List<?>>read(body(result), "$.inboxes")).isEmpty();
        assertProblem(call(get("/api/v1/agents/" + loner + "/allocation-capacity").header("X-Tenant-Id", fx.tenant())),
                404, "agent-not-found");
    }
}
