package com.javatechie.modulithallocationservice.chatallocation;

import com.github.dockerjava.api.model.ExposedPort;
import com.github.dockerjava.api.model.PortBinding;
import com.github.dockerjava.api.model.Ports;
import com.javatechie.modulithallocationservice.ModulithAllocationServiceApplication;
import org.junit.jupiter.api.Test;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.builder.SpringApplicationBuilder;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.testcontainers.postgresql.PostgreSQLContainer;

import java.io.IOException;
import java.net.ServerSocket;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;

/**
 * DUR-4: the database is restarted in the middle of a load and the application is restarted afterwards. Nothing may be
 * lost or duplicated (INV-1, INV-2, INV-9) and the event registry must have nothing left in flight. This test owns its
 * PostgreSQL container, because restarting the shared one would break every other test.
 */
class RestartRecoveryTests {

    private static final int AGENTS = 10;
    private static final int CAPACITY = 3;
    private static final int CONVERSATIONS = 24;

    private static int freePort() throws IOException {
        try (ServerSocket socket = new ServerSocket(0)) {
            return socket.getLocalPort();
        }
    }

    private static ConfigurableApplicationContext start(PostgreSQLContainer postgres, int port) {
        // command-line arguments, so they win over application.properties (which fixes the server port)
        Map<String, String> settings = Map.of(
                        "server.port", "0",
                        "spring.datasource.url", "jdbc:postgresql://localhost:" + port + "/" + postgres.getDatabaseName(),
                        "spring.datasource.username", postgres.getUsername(),
                        "spring.datasource.password", postgres.getPassword(),
                        "spring.datasource.hikari.connection-timeout", "1000",
                        "spring.datasource.hikari.maximum-pool-size", "8",
                        "allocation.scheduling.enabled", "true",
                        "allocation.queue.enabled", "false",
                        "allocation.queue.dispatcher-enabled", "false",
                        "allocation.rate-limit.enabled", "false");
        return new SpringApplicationBuilder(ModulithAllocationServiceApplication.class)
                .run(settings.entrySet().stream().map(e -> "--" + e.getKey() + "=" + e.getValue()).toArray(String[]::new));
    }

    /** One request with the retry a client would do: success, or "already assigned" after a lost response, ends it. */
    private static boolean allocateWithRetry(ChatAllocationService service, long tenant, long conversation) {
        for (int attempt = 0; attempt < 400; attempt++) {
            try {
                AllocationResult result = service.allocate(tenant, conversation);
                if (result instanceof AllocationResult.Assigned || result instanceof AllocationResult.AlreadyAssigned) {
                    return true;
                }
                if (!(result instanceof AllocationResult.NoCapacity)) {
                    return false;   // anything but a lost reservation race is a real failure of the test
                }
                sleep(50);          // concurrent requests took the free slots first (queue off): a client tries again
            } catch (RuntimeException databaseDown) {
                sleep(150);
            }
        }
        return false;
    }

    private static void sleep(long millis) {
        try {
            Thread.sleep(millis);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    @Test
    void aDatabaseRestartDuringLoadAndAnApplicationRestartLoseNothing() throws Exception {
        int port = freePort();
        try (PostgreSQLContainer postgres = new PostgreSQLContainer("postgres:17")
                .withCreateContainerCmdModifier(cmd -> cmd.getHostConfig()
                        .withPortBindings(new PortBinding(Ports.Binding.bindPort(port), new ExposedPort(5432))))) {
            postgres.start();

            ConfigurableApplicationContext first = start(postgres, port);
            long tenant;
            List<Long> conversations = new ArrayList<>();
            try {
                ChatAllocationService service = first.getBean(ChatAllocationService.class);
                ChatFixture fx = new ChatFixture(first.getBean(JdbcClient.class));
                tenant = fx.tenant();
                long inbox = fx.inbox(tenant, null);
                for (long agent : fx.onlineAgents(tenant, inbox, AGENTS)) {
                    fx.agentCapacity(tenant, agent, null, CAPACITY);
                }
                for (int i = 0; i < CONVERSATIONS; i++) {
                    conversations.add(fx.openConversation(tenant, inbox));
                }

                AtomicInteger done = new AtomicInteger();
                CountDownLatch someDone = new CountDownLatch(CONVERSATIONS / 3);
                ExecutorService pool = Executors.newFixedThreadPool(8);
                List<Future<Boolean>> results = new ArrayList<>();
                for (long conversation : conversations) {
                    results.add(pool.submit(() -> {
                        boolean ok = allocateWithRetry(service, tenant, conversation);
                        done.incrementAndGet();
                        someDone.countDown();
                        return ok;
                    }));
                }

                // restart PostgreSQL once a third of the work is done, while the rest is in flight
                assertThat(someDone.await(60, java.util.concurrent.TimeUnit.SECONDS)).isTrue();
                postgres.getDockerClient().restartContainerCmd(postgres.getContainerId()).withTimeout(2).exec();

                for (Future<Boolean> result : results) {
                    assertThat(result.get(180, java.util.concurrent.TimeUnit.SECONDS))
                            .as("every request ends assigned once the database is back").isTrue();
                }
                pool.shutdown();

                JdbcClient jdbc = first.getBean(JdbcClient.class);
                AllocationAssertions.assertInvariants(jdbc, tenant, CAPACITY);
                assertThat(fx.totalActiveAssignments(tenant)).as("each conversation assigned exactly once")
                        .isEqualTo(CONVERSATIONS);
            } finally {
                first.close();
            }

            // application restart: a new instance on the same database starts clean, heals nothing it should not, and the
            // event registry has nothing left unprocessed
            ConfigurableApplicationContext second = start(postgres, port);
            try {
                JdbcClient jdbc = second.getBean(JdbcClient.class);
                assertThat(second.getBean(com.javatechie.modulithallocationservice.chatallocation.application.CounterReconciler.class)
                        .reconcile()).as("no counter needed correcting").isZero();
                AllocationAssertions.assertInvariants(jdbc, tenant, CAPACITY);
                await().atMost(Duration.ofSeconds(30)).untilAsserted(() ->
                        assertThat(jdbc.sql("SELECT count(*) FROM event_publication WHERE completionDate IS NULL")
                                .query(Long.class).single()).as("events still in flight").isZero());
            } finally {
                SpringApplication.exit(second);
            }
        }
    }
}
