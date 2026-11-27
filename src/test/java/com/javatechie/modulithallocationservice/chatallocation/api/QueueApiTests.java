package com.javatechie.modulithallocationservice.chatallocation.api;

import com.jayway.jsonpath.JsonPath;
import com.javatechie.modulithallocationservice.chatallocation.ChatAllocationService;
import com.javatechie.modulithallocationservice.chatallocation.ChatFixture;
import com.javatechie.modulithallocationservice.chatallocation.PostgresIntegrationTest;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.web.context.WebApplicationContext;

import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;

/** The queue seen through HTTP: 202 QUEUED, 503 queue-full, the queue block of the status, and API-7. */
@SpringBootTest(properties = {
        "allocation.scheduling.enabled=false",
        "allocation.queue.enabled=true",
        "allocation.queue.dispatcher-enabled=false",
        "allocation.queue.max-depth=2"})
@Import(ChatFixture.class)
class QueueApiTests extends PostgresIntegrationTest {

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

    private static String key() {
        return UUID.randomUUID().toString();
    }

    private MvcResult allocate(long tenant, long conversation, String key) throws Exception {
        return mvc.perform(post("/api/v1/conversations/" + conversation + "/assignment")
                .header("X-Tenant-Id", tenant).header("Idempotency-Key", key)).andReturn();
    }

    private MvcResult retry(long tenant, String query, String key) throws Exception {
        var request = post("/api/v1/admin/allocation/queue/retry" + query).header("X-Tenant-Id", tenant);
        if (key != null) {
            request.header("Idempotency-Key", key);
        }
        return mvc.perform(request).andReturn();
    }

    private static Object path(MvcResult result, String jsonPath) throws Exception {
        return JsonPath.read(result.getResponse().getContentAsString(), jsonPath);
    }

    /** One inbox whose single agent holds one chat and cannot take another. */
    private long[] fullInbox() {
        long tenant = fx.tenant();
        long inbox = fx.inbox(tenant, null);
        long agent = fx.onlineAgent(tenant, inbox);
        fx.agentCapacity(tenant, agent, null, 1);
        engine.allocate(tenant, fx.openConversation(tenant, inbox));
        return new long[]{tenant, inbox, agent};
    }

    @Test
    void aFullInboxAnswers202WithThePlaceInLine() throws Exception {
        long[] s = fullInbox();
        long first = fx.openConversation(s[0], s[1]);
        long second = fx.openConversation(s[0], s[1]);

        MvcResult one = allocate(s[0], first, key());
        MvcResult two = allocate(s[0], second, key());

        assertThat(one.getResponse().getStatus()).isEqualTo(202);
        assertThat(one.getResponse().getHeader("Location")).as("nothing to point at yet").isNull();
        assertThat(path(one, "$.state")).isEqualTo("QUEUED");
        assertThat(path(one, "$.assignment")).isNull();
        assertThat(path(one, "$.queue.position")).isEqualTo(1);
        assertThat(path(two, "$.queue.position")).isEqualTo(2);
        assertThat(path(one, "$.queue.enqueuedAt")).isNotNull();
    }

    @Test
    void aQueuedAnswerIsReplayedWithTheSameKey() throws Exception {
        long[] s = fullInbox();
        long conversation = fx.openConversation(s[0], s[1]);
        String key = key();

        MvcResult first = allocate(s[0], conversation, key);
        MvcResult replay = allocate(s[0], conversation, key);

        assertThat(replay.getResponse().getStatus()).isEqualTo(202);
        assertThat(replay.getResponse().getContentAsString()).isEqualTo(first.getResponse().getContentAsString());
        assertThat(replay.getResponse().getHeader("Idempotent-Replay")).isEqualTo("true");
        assertThat(fx.queueRows(s[0], "PENDING")).isEqualTo(1);
    }

    @Test
    void statusShowsQueuedAndThenFailed() throws Exception {
        long[] s = fullInbox();
        long conversation = fx.openConversation(s[0], s[1]);
        allocate(s[0], conversation, key());

        MvcResult queued = mvc.perform(get("/api/v1/conversations/" + conversation + "/assignment")
                .header("X-Tenant-Id", s[0])).andReturn();
        assertThat(path(queued, "$.state")).isEqualTo("QUEUED");
        assertThat(path(queued, "$.queue.status")).isEqualTo("PENDING");
        assertThat(path(queued, "$.queue.position")).isEqualTo(1);
        assertThat(path(queued, "$.assignment")).isNull();

        jdbc.sql("UPDATE allocation_queue SET status = 'FAILED', attempts = 20 WHERE tenant_id = :t "
                + "AND conversation_id = :c").param("t", s[0]).param("c", conversation).update();
        MvcResult failed = mvc.perform(get("/api/v1/conversations/" + conversation + "/assignment")
                .header("X-Tenant-Id", s[0])).andReturn();
        assertThat(path(failed, "$.state")).isEqualTo("FAILED");
        assertThat(path(failed, "$.queue.status")).isEqualTo("FAILED");
        assertThat(path(failed, "$.queue.position")).isNull();
        assertThat(path(failed, "$.queue.attempts")).isEqualTo(20);
    }

    @Test
    void aFullQueueAnswers503WithRetryAfter() throws Exception {
        long[] s = fullInbox();
        allocate(s[0], fx.openConversation(s[0], s[1]), key());
        allocate(s[0], fx.openConversation(s[0], s[1]), key());

        MvcResult full = allocate(s[0], fx.openConversation(s[0], s[1]), key());

        assertThat(full.getResponse().getStatus()).isEqualTo(503);
        assertThat(full.getResponse().getHeader("Retry-After")).isEqualTo("5");
        assertThat(path(full, "$.type")).isEqualTo("urn:chatallocation:problem:queue-full");
        assertThat(full.getResponse().getContentType()).startsWith("application/problem+json");
        assertThat(fx.queueRows(s[0], "PENDING")).isEqualTo(2);
    }

    @Test
    void adminRetryReturnsDeadLetteredRowsToTheQueue() throws Exception {
        long[] s = fullInbox();
        long first = fx.openConversation(s[0], s[1]);
        long second = fx.openConversation(s[0], s[1]);
        allocate(s[0], first, key());
        allocate(s[0], second, key());
        jdbc.sql("UPDATE allocation_queue SET status = 'FAILED', attempts = 20 WHERE tenant_id = :t")
                .param("t", s[0]).update();
        long otherInbox = fx.inbox(s[0], null);

        MvcResult none = retry(s[0], "?inboxId=" + otherInbox, null);
        MvcResult all = retry(s[0], "", null);

        assertThat(none.getResponse().getStatus()).isEqualTo(202);
        assertThat(path(none, "$.retried")).isEqualTo(0);
        assertThat(all.getResponse().getStatus()).isEqualTo(202);
        assertThat(path(all, "$.retried")).isEqualTo(2);
        assertThat(fx.queueRows(s[0], "PENDING")).isEqualTo(2);
        assertThat(fx.queueAttempts(s[0], first)).isZero();
    }

    @Test
    void adminRetryIsIdempotentAndValidatesTheKey() throws Exception {
        long[] s = fullInbox();
        long conversation = fx.openConversation(s[0], s[1]);
        allocate(s[0], conversation, key());
        jdbc.sql("UPDATE allocation_queue SET status = 'FAILED' WHERE tenant_id = :t").param("t", s[0]).update();
        String key = key();

        MvcResult first = retry(s[0], "?inboxId=" + s[1], key);
        MvcResult replay = retry(s[0], "?inboxId=" + s[1], key);

        assertThat(path(first, "$.retried")).isEqualTo(1);
        assertThat(replay.getResponse().getContentAsString()).isEqualTo(first.getResponse().getContentAsString());
        assertThat(replay.getResponse().getHeader("Idempotent-Replay")).isEqualTo("true");
        assertThat(retry(s[0], "", "not-a-uuid").getResponse().getStatus()).isEqualTo(400);
        assertThat(retry(s[0], "?inboxId=abc", null).getResponse().getStatus()).isEqualTo(400);
    }
}
