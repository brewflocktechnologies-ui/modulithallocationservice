package com.javatechie.modulithallocationservice.chatallocation;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.simple.JdbcClient;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.Callable;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Spec scenario K, scaled: several dispatchers (standing in for several application instances) drain one queue
 * at the same time. Exactly the freed slots are filled, nothing twice, and strictly oldest first.
 */
@SpringBootTest(properties = {
        "allocation.scheduling.enabled=false",
        "allocation.queue.enabled=true",
        "allocation.queue.dispatcher-enabled=false",
        "allocation.queue.max-attempts=100000"})
@Import(ChatFixture.class)
class QueueConcurrencyTests extends PostgresIntegrationTest {

    @Autowired
    ChatAllocationService service;
    @Autowired
    QueueDispatcher dispatcher;
    @Autowired
    ChatFixture fx;
    @Autowired
    JdbcClient jdbc;

    @Test
    void fourDispatchersFillExactlyTheFreedSlotsOldestFirst() throws Exception {
        long tenant = fx.tenant();
        long inbox = fx.inbox(tenant, null);
        fx.onlineAgents(tenant, inbox, 10);                         // 10 agents x 3 chats = 30 slots

        List<Long> holders = new ArrayList<>();
        for (int i = 0; i < 30; i++) {
            long conversation = fx.openConversation(tenant, inbox);
            assertThat(service.allocate(tenant, conversation)).isInstanceOf(AllocationResult.Assigned.class);
            holders.add(conversation);
        }
        List<Long> waiting = new ArrayList<>();
        for (int i = 0; i < 120; i++) {
            long conversation = fx.openConversation(tenant, inbox);
            assertThat(service.allocate(tenant, conversation)).isInstanceOf(AllocationResult.Queued.class);
            waiting.add(conversation);
        }
        for (long holder : holders) {
            service.release(tenant, holder, ReleaseReason.RESOLVED);   // 30 slots free, queue untouched
        }
        assertThat(fx.totalActiveAssignments(tenant)).isZero();

        AtomicInteger assigned = new AtomicInteger();
        List<Callable<Void>> dispatchers = new ArrayList<>();
        for (int d = 0; d < 4; d++) {
            dispatchers.add(() -> {
                for (int round = 0; round < 25; round++) {
                    assigned.addAndGet(dispatcher.dispatchInbox(tenant, inbox, true));
                }
                return null;
            });
        }
        runTogether(dispatchers);

        assertThat(assigned.get()).as("exactly the freed slots, no more").isEqualTo(30);
        assertThat(fx.totalActiveAssignments(tenant)).isEqualTo(30);
        assertThat(fx.queueRows(tenant, "ASSIGNED")).isEqualTo(30);
        assertThat(fx.queueRows(tenant, "PENDING")).isEqualTo(90);
        assertThat(fx.queueRows(tenant, "CLAIMED")).isZero();
        // FIFO held across all four: the 30 served are the 30 that waited longest
        List<Long> served = jdbc.sql("SELECT conversation_id FROM allocation_queue WHERE tenant_id = :t "
                        + "AND status = 'ASSIGNED' ORDER BY order_key, id")
                .param("t", tenant).query(Long.class).list();
        assertThat(served).containsExactlyElementsOf(waiting.subList(0, 30));
        AllocationAssertions.assertInvariants(jdbc, tenant, 3);
    }

    private void runTogether(List<Callable<Void>> tasks) throws Exception {
        ExecutorService pool = Executors.newFixedThreadPool(tasks.size());
        try {
            CyclicBarrier barrier = new CyclicBarrier(tasks.size());
            List<Future<Void>> futures = new ArrayList<>();
            for (Callable<Void> task : tasks) {
                futures.add(pool.submit(() -> {
                    barrier.await(30, TimeUnit.SECONDS);
                    return task.call();
                }));
            }
            for (Future<Void> future : futures) {
                future.get(180, TimeUnit.SECONDS);
            }
        } finally {
            pool.shutdownNow();
        }
    }
}
