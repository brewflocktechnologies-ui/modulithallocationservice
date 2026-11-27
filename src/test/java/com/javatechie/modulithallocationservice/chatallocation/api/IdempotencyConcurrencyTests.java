package com.javatechie.modulithallocationservice.chatallocation.api;

import com.javatechie.modulithallocationservice.chatallocation.AllocationAssertions;
import com.javatechie.modulithallocationservice.chatallocation.ChatFixture;
import com.javatechie.modulithallocationservice.chatallocation.PostgresIntegrationTest;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.web.context.WebApplicationContext;

import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;

/** Spec scenario C, scaled down: simultaneous duplicate requests must never create a second assignment. */
@Import(ChatFixture.class)
class IdempotencyConcurrencyTests extends PostgresIntegrationTest {

    @Autowired
    WebApplicationContext context;
    @Autowired
    CorrelationIdFilter correlationFilter;
    @Autowired
    ChatFixture fx;
    @Autowired
    JdbcClient jdbc;

    private int send(MockMvc mvc, long tenant, long conversation, String key) throws Exception {
        return mvc.perform(post("/api/v1/conversations/" + conversation + "/assignment")
                        .header("X-Tenant-Id", tenant).header("Idempotency-Key", key))
                .andReturn().getResponse().getStatus();
    }

    @Test
    void duplicatesOfEveryRequestNeverAssignTwice() throws Exception {
        MockMvc mvc = MockMvcBuilders.webAppContextSetup(context).addFilters(correlationFilter).build();
        long tenant = fx.tenant();
        long inbox = fx.inbox(tenant, null);
        fx.onlineAgents(tenant, inbox, 30);                       // 90 slots
        int conversations = 60;
        int copies = 3;
        List<Long> ids = new ArrayList<>();
        List<String> keys = new ArrayList<>();
        for (int i = 0; i < conversations; i++) {
            ids.add(fx.openConversation(tenant, inbox));
            keys.add(UUID.randomUUID().toString());
        }

        List<Callable<Integer>> tasks = new ArrayList<>();
        for (int copy = 0; copy < copies; copy++) {
            for (int i = 0; i < conversations; i++) {
                long conversation = ids.get(i);
                String key = keys.get(i);
                tasks.add(() -> send(mvc, tenant, conversation, key));
            }
        }
        List<Integer> statuses = runTogether(tasks);

        // a duplicate that arrives while the first is still running is told to wait; nothing else may fail
        assertThat(statuses).allMatch(s -> s == 201 || s == 409);
        // retried sequentially, every key now returns its stored answer
        int assigned = 0;
        List<String> refusals = new ArrayList<>();
        for (int i = 0; i < conversations; i++) {
            var retry = mvc.perform(post("/api/v1/conversations/" + ids.get(i) + "/assignment")
                    .header("X-Tenant-Id", tenant).header("Idempotency-Key", keys.get(i))).andReturn().getResponse();
            assertThat(retry.getHeader("Idempotent-Replay")).as("a finished key is always a replay").isEqualTo("true");
            if (retry.getStatus() == 201) {
                assigned++;
            } else {
                refusals.add(retry.getStatus() + " " + retry.getContentAsString());
            }
        }
        // FR-8: with 180 simultaneous requests all ranking the same three emptiest agents, a request can lose
        // the reservation race three times although other agents are free. That is the only way to be refused
        // here, it is reported as such, and the durable queue (a later slice) is what absorbs it.
        assertThat(refusals).allSatisfy(r -> assertThat(r).startsWith("409").contains("no-capacity", "LOST_RACE"));
        assertThat(assigned).as("most requests still succeed").isGreaterThanOrEqualTo(conversations * 8 / 10);
        assertThat(fx.totalActiveAssignments(tenant)).isEqualTo(assigned);
        AllocationAssertions.assertInvariants(jdbc, tenant, 3);
        assertThat(jdbc.sql("SELECT count(*) FROM allocation_idempotency WHERE tenant_id = :t AND status = 'COMPLETED'")
                .param("t", tenant).query(Long.class).single()).isEqualTo((long) conversations);
    }

    private List<Integer> runTogether(List<Callable<Integer>> tasks) throws Exception {
        ExecutorService pool = Executors.newFixedThreadPool(tasks.size());
        try {
            CyclicBarrier barrier = new CyclicBarrier(tasks.size());
            List<Future<Integer>> futures = new ArrayList<>();
            for (Callable<Integer> task : tasks) {
                futures.add(pool.submit(() -> {
                    barrier.await(30, TimeUnit.SECONDS);
                    return task.call();
                }));
            }
            List<Integer> results = new ArrayList<>();
            for (Future<Integer> future : futures) {
                results.add(future.get(120, TimeUnit.SECONDS));
            }
            return results;
        } finally {
            pool.shutdownNow();
        }
    }
}
