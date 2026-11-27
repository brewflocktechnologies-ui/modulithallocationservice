package com.javatechie.modulithallocationservice.chatallocation;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.simple.JdbcClient;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.Callable;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Barrier-driven scenarios of spec TST-3 against real PostgreSQL. Every run ends with the same
 * database assertions; the verdict never comes from the Java return values alone.
 */
@Import(ChatFixture.class)
class ConcurrencyTests extends PostgresIntegrationTest {

    @Autowired
    ChatAllocationService service;
    @Autowired
    ChatFixture fx;
    @Autowired
    JdbcClient jdbc;
    @Autowired
    io.micrometer.core.instrument.MeterRegistry meters;

    /** Runs every task on its own thread, released together by a barrier. */
    private <T> List<T> concurrently(List<Callable<T>> tasks) throws Exception {
        ExecutorService pool = Executors.newFixedThreadPool(tasks.size());
        try {
            CyclicBarrier barrier = new CyclicBarrier(tasks.size());
            List<Future<T>> futures = new ArrayList<>();
            for (Callable<T> task : tasks) {
                futures.add(pool.submit(() -> {
                    barrier.await(30, TimeUnit.SECONDS);
                    return task.call();
                }));
            }
            List<T> results = new ArrayList<>();
            for (Future<T> f : futures) {
                results.add(f.get(120, TimeUnit.SECONDS));
            }
            return results;
        } finally {
            pool.shutdownNow();
        }
    }

    private static long count(List<AllocationResult> results, Class<? extends AllocationResult> type) {
        return results.stream().filter(type::isInstance).count();
    }

    @Test
    void scenarioA_oneAgentCapacityThree_hundredSimultaneousRequests() throws Exception {
        long tenant = fx.tenant();
        long inbox = fx.inbox(tenant, null);
        long agent = fx.onlineAgent(tenant, inbox);
        List<Long> conversations = new ArrayList<>();
        for (int i = 0; i < 100; i++) {
            conversations.add(fx.openConversation(tenant, inbox));
        }

        // sample the counter continuously: it must never be seen above the limit
        AtomicBoolean running = new AtomicBoolean(true);
        AtomicInteger maxSeen = new AtomicInteger();
        Thread sampler = new Thread(() -> {
            while (running.get()) {
                int seen = fx.counter(tenant, agent);
                maxSeen.accumulateAndGet(seen, Math::max);
            }
        });
        sampler.start();

        List<Callable<AllocationResult>> tasks = new ArrayList<>();
        for (long conversation : conversations) {
            tasks.add(() -> service.allocate(tenant, conversation));
        }
        List<AllocationResult> results = concurrently(tasks);
        running.set(false);
        sampler.join();

        assertThat(count(results, AllocationResult.Assigned.class)).isEqualTo(3);
        assertThat(count(results, AllocationResult.NoCapacity.class)).isEqualTo(97);
        assertThat(fx.counter(tenant, agent)).isEqualTo(3);
        assertThat(fx.totalActiveAssignments(tenant)).isEqualTo(3);
        assertThat(maxSeen.get()).as("highest counter ever sampled").isLessThanOrEqualTo(3);
        AllocationAssertions.assertInvariants(jdbc, tenant, 3);
    }

    @Test
    void scenarioB_tenAgentsThousandRequests() throws Exception {
        long tenant = fx.tenant();
        long inbox = fx.inbox(tenant, null);
        fx.onlineAgents(tenant, inbox, 10);
        int threads = 50;
        int perThread = 20;
        List<Callable<List<AllocationResult>>> tasks = new ArrayList<>();
        for (int t = 0; t < threads; t++) {
            List<Long> mine = new ArrayList<>();
            for (int i = 0; i < perThread; i++) {
                mine.add(fx.openConversation(tenant, inbox));
            }
            tasks.add(() -> {
                List<AllocationResult> out = new ArrayList<>();
                for (long conversation : mine) {
                    out.add(service.allocate(tenant, conversation));
                }
                return out;
            });
        }

        List<AllocationResult> results = concurrently(tasks).stream().flatMap(List::stream).toList();

        long assigned = count(results, AllocationResult.Assigned.class);
        assertThat(results).hasSize(threads * perThread);
        assertThat(assigned).as("never more than 10 agents x 3 chats").isLessThanOrEqualTo(30);
        assertThat(assigned).as("contention may defer a request to the queue, but most capacity is used")
                .isGreaterThanOrEqualTo(20);
        assertThat(count(results, AllocationResult.Assigned.class) + count(results, AllocationResult.NoCapacity.class))
                .isEqualTo(results.size());
        assertThat(fx.totalActiveAssignments(tenant)).isEqualTo((int) assigned);
        AllocationAssertions.assertInvariants(jdbc, tenant, 3);
    }

    @Test
    void sameConversationFromManyInstances_exactlyOneAssignment() throws Exception {
        long tenant = fx.tenant();
        long inbox = fx.inbox(tenant, null);
        long agent = fx.onlineAgent(tenant, inbox);
        long conversation = fx.openConversation(tenant, inbox);
        List<Callable<AllocationResult>> tasks = new ArrayList<>();
        for (int i = 0; i < 30; i++) {
            tasks.add(() -> service.allocate(tenant, conversation));
        }

        List<AllocationResult> results = concurrently(tasks);

        assertThat(count(results, AllocationResult.Assigned.class)).isEqualTo(1);
        assertThat(count(results, AllocationResult.AlreadyAssigned.class)).isEqualTo(29);
        long winnerId = results.stream().filter(AllocationResult.Assigned.class::isInstance)
                .map(r -> ((AllocationResult.Assigned) r).assignment().id()).findFirst().orElseThrow();
        results.stream().filter(AllocationResult.AlreadyAssigned.class::isInstance)
                .forEach(r -> assertThat(((AllocationResult.AlreadyAssigned) r).assignment().id()).isEqualTo(winnerId));
        assertThat(fx.counter(tenant, agent)).isEqualTo(1);
        AllocationAssertions.assertInvariants(jdbc, tenant, 3);
    }

    @Test
    void releaseRacingReassign_oneWinsAndCountersStayExact() throws Exception {
        long tenant = fx.tenant();
        long inbox = fx.inbox(tenant, null);
        long first = fx.onlineAgent(tenant, inbox);
        long second = fx.onlineAgent(tenant, inbox);
        List<Callable<Object>> tasks = new ArrayList<>();
        for (int i = 0; i < 20; i++) {
            long conversation = fx.openConversation(tenant, inbox);
            service.allocate(tenant, conversation);
            tasks.add(() -> service.release(tenant, conversation, ReleaseReason.RESOLVED));
            tasks.add(() -> service.reassign(tenant, conversation, second, false));
            tasks.add(() -> service.reassign(tenant, conversation, first, false));
        }

        concurrently(tasks);

        AllocationAssertions.assertInvariants(jdbc, tenant, 3);
        assertThat(fx.counter(tenant, first)).isEqualTo(fx.activeAssignments(tenant, first));
        assertThat(fx.counter(tenant, second)).isEqualTo(fx.activeAssignments(tenant, second));
    }

    @Test
    void mixedAllocateReleaseReassignDrill_noDeadlocksNoErrorsNoDrift() throws Exception {
        long tenant = fx.tenant();
        long inbox = fx.inbox(tenant, null);
        List<Long> agents = fx.onlineAgents(tenant, inbox, 6);
        List<Long> conversations = new ArrayList<>();
        for (int i = 0; i < 80; i++) {
            conversations.add(fx.openConversation(tenant, inbox));
        }
        long deadlocksBefore = deadlocks();
        double engineDeadlocksBefore = meters.find("allocation.retry").tag("reason", "40P01").counters().stream()
                .mapToDouble(c -> c.count()).sum();
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(4);
        AtomicInteger operations = new AtomicInteger();

        List<Callable<Object>> tasks = new ArrayList<>();
        for (int t = 0; t < 24; t++) {
            tasks.add(() -> {
                ThreadLocalRandom random = ThreadLocalRandom.current();
                while (System.nanoTime() < deadline) {
                    long conversation = conversations.get(random.nextInt(conversations.size()));
                    switch (random.nextInt(3)) {
                        case 0 -> service.allocate(tenant, conversation);
                        case 1 -> service.release(tenant, conversation, ReleaseReason.MANUAL);
                        default -> service.reassign(tenant, conversation, agents.get(random.nextInt(agents.size())), false);
                    }
                    operations.incrementAndGet();
                }
                return null;
            });
        }

        concurrently(tasks); // any exception (deadlock, lock timeout, constraint) fails the test here

        AllocationAssertions.assertInvariants(jdbc, tenant, 3);
        assertThat(operations.get()).isGreaterThan(100);
        Thread.sleep(1500); // pg_stat_database is flushed asynchronously
        // the engine retries a deadlock victim (INV-8), so the retry counter is what shows an engine deadlock
        long deadlocks = deadlocks() - deadlocksBefore;
        assertThat(meters.find("allocation.retry").tag("reason", "40P01").counters().stream()
                .mapToDouble(c -> c.count()).sum() - engineDeadlocksBefore)
                .as("deadlock retries inside the engine's own transactions, server log:%n%s", deadlockLog(deadlocks)).isZero();
        assertThat(deadlocks).as("deadlocks during the drill, server log:%n%s", deadlockLog(deadlocks)).isZero();
    }

    /** Only fetched when a deadlock was counted: the lines PostgreSQL logged around each one. */
    private static String deadlockLog(long deadlocks) {
        if (deadlocks == 0) {
            return "";
        }
        String[] lines = serverLog().split(System.lineSeparator().equals("\r\n") ? "\r?\n" : "\n");
        StringBuilder out = new StringBuilder();
        for (int i = 0; i < lines.length; i++) {
            if (lines[i].contains("deadlock detected")) {
                for (int j = Math.max(0, i - 1); j < Math.min(lines.length, i + 14); j++) {
                    out.append(lines[j]).append(System.lineSeparator());
                }
            }
        }
        return out.toString();
    }

    private long deadlocks() {
        return jdbc.sql("SELECT deadlocks FROM pg_stat_database WHERE datname = current_database()")
                .query(Long.class).single();
    }
}
