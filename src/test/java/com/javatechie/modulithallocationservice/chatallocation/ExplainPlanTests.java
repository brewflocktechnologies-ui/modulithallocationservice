package com.javatechie.modulithallocationservice.chatallocation;

import com.javatechie.modulithallocationservice.chatallocation.persistence.IdempotencyRepository;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.testcontainers.postgresql.PostgreSQLContainer;

import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * INV-11 / AC-10: the statements on the hot paths must not read the whole assignment or queue table. The database runs with
 * {@code auto_explain}, which logs the plan of every statement the application really sends, so this checks the real SQL
 * rather than copies of it. The plans are written to {@code target/explain-plans.txt}.
 *
 * <p>The dataset has 100,000 assignment rows by default (fast enough for every build). For the spec's one million rows run
 * {@code mvn test -Dtest=ExplainPlanTests -Dallocation.explain.rows=1000000}.
 */
@SpringBootTest(properties = {
        "allocation.scheduling.enabled=false",
        "allocation.queue.enabled=true",
        "allocation.queue.dispatcher-enabled=false",
        "allocation.engine.cache-ttl=0s",
        "allocation.queue.depth-cache-ttl=0s"})
class ExplainPlanTests {

    private static final int ROWS = Integer.getInteger("allocation.explain.rows", 100_000);
    private static final int TENANTS = 10;
    private static final int AGENTS_PER_TENANT = 100;
    private static final int INBOXES_PER_TENANT = 5;

    private static final PostgreSQLContainer POSTGRES = new PostgreSQLContainer("postgres:17")
            .withCommand("postgres", "-c", "shared_preload_libraries=auto_explain", "-c", "auto_explain.log_min_duration=0",
                    "-c", "auto_explain.log_analyze=on", "-c", "auto_explain.log_buffers=on",
                    "-c", "auto_explain.log_nested_statements=on", "-c", "max_connections=100");

    static {
        POSTGRES.start();
    }

    @DynamicPropertySource
    static void datasource(DynamicPropertyRegistry registry) {
        registry.add("spring.datasource.url", POSTGRES::getJdbcUrl);
        registry.add("spring.datasource.username", POSTGRES::getUsername);
        registry.add("spring.datasource.password", POSTGRES::getPassword);
    }

    @Autowired
    JdbcClient jdbc;
    @Autowired
    ChatAllocationService service;
    @Autowired
    QueueDispatcher dispatcher;
    @Autowired
    IdempotencyRepository idempotency;

    private void seed() {
        jdbc.sql("INSERT INTO chat_tenant (name) SELECT 't' || g FROM generate_series(1, :t) g").param("t", TENANTS).update();
        jdbc.sql("INSERT INTO chat_inbox (tenant_id, name) SELECT t.id, 'i' || i FROM chat_tenant t, generate_series(1, :n) i")
                .param("n", INBOXES_PER_TENANT).update();
        jdbc.sql("INSERT INTO chat_agent (tenant_id, name) SELECT t.id, 'a' || k FROM chat_tenant t, generate_series(1, :n) k")
                .param("n", AGENTS_PER_TENANT).update();
        // every agent belongs to one inbox and is online (last seen a day ahead so presence never goes stale mid-test)
        jdbc.sql("""
                INSERT INTO chat_agent_inbox (tenant_id, agent_id, inbox_id)
                SELECT a.tenant_id, a.id, i.id
                  FROM (SELECT id, tenant_id, row_number() OVER (PARTITION BY tenant_id ORDER BY id) AS ord FROM chat_agent) a
                  JOIN (SELECT id, tenant_id, row_number() OVER (PARTITION BY tenant_id ORDER BY id) AS ord FROM chat_inbox) i
                    ON i.tenant_id = a.tenant_id AND i.ord = ((a.ord - 1) % :inboxes) + 1
                """).param("inboxes", INBOXES_PER_TENANT).update();
        jdbc.sql("INSERT INTO chat_agent_presence SELECT tenant_id, id, 'ONLINE', now() + interval '1 day' FROM chat_agent").update();

        // history: a closed conversation with one RELEASED assignment each. This is the bulk of allocation_assignment.
        jdbc.sql("""
                INSERT INTO chat_conversation (tenant_id, inbox_id, status)
                SELECT i.tenant_id, i.id, 'CLOSED'
                  FROM generate_series(1, :perInbox) n
                  CROSS JOIN chat_inbox i
                """).param("perInbox", ROWS / (TENANTS * INBOXES_PER_TENANT)).update();
        jdbc.sql("""
                INSERT INTO allocation_assignment (tenant_id, inbox_id, conversation_id, agent_id, status, released_at,
                                                   release_reason, strategy)
                SELECT c.tenant_id, c.inbox_id, c.id, m.agent_id, 'RELEASED', now(), 'CLOSED', 'BALANCED'
                  FROM chat_conversation c
                  JOIN LATERAL (SELECT agent_id FROM chat_agent_inbox WHERE tenant_id = c.tenant_id AND inbox_id = c.inbox_id
                                 ORDER BY agent_id LIMIT 1) m ON TRUE
                 WHERE c.status = 'CLOSED'
                """).update();

        // a waiting queue: 5 % as many OPEN conversations with PENDING rows (their inbox has no agent with room, see below)
        jdbc.sql("""
                INSERT INTO chat_conversation (tenant_id, inbox_id, status)
                SELECT i.tenant_id, i.id, 'OPEN' FROM generate_series(1, :n) g CROSS JOIN chat_inbox i
                """).param("n", Math.max(1, ROWS / (TENANTS * INBOXES_PER_TENANT) / 20)).update();
        jdbc.sql("""
                INSERT INTO allocation_queue (tenant_id, inbox_id, conversation_id, order_key, status, next_attempt_at)
                SELECT c.tenant_id, c.inbox_id, c.id, c.created_at + (c.id || ' microseconds')::interval, 'PENDING',
                       now() + interval '1 hour'
                  FROM chat_conversation c WHERE c.status = 'OPEN'
                """).update();
        jdbc.sql("INSERT INTO allocation_idempotency (tenant_id, idempotency_key, operation, request_hash, status, expires_at, "
                + "response_status, response_body) SELECT t.id, 'k' || g, 'ALLOCATE', repeat('a', 64), 'COMPLETED', "
                + "now() + interval '1 day', 201, '{}' FROM chat_tenant t, generate_series(1, :n) g")
                .param("n", ROWS / (TENANTS * 2)).update();
        jdbc.sql("ANALYZE").update();
    }

    private static List<String> plansOf(String log) {
        List<String> plans = new ArrayList<>();
        StringBuilder current = null;
        for (String line : log.split("\r?\n")) {
            if (line.contains("duration:") && line.contains("plan:")) {
                if (current != null) {
                    plans.add(current.toString());
                }
                current = new StringBuilder();
            } else if (current != null && (line.matches("^\\d{4}-\\d{2}-\\d{2} .*") && !line.contains("LOG:  "))) {
                plans.add(current.toString());
                current = null;
            }
            if (current != null) {
                current.append(line).append('\n');
            }
        }
        if (current != null) {
            plans.add(current.toString());
        }
        return plans;
    }

    @Test
    void theHotPathsNeverReadAWholeAssignmentOrQueueTable() throws Exception {
        seed();
        long tenant = jdbc.sql("SELECT min(id) FROM chat_tenant").query(Long.class).list().get(0);
        long inbox = jdbc.sql("SELECT min(id) FROM chat_inbox WHERE tenant_id = :t").param("t", tenant).query(Long.class).list().get(0);
        long agent = jdbc.sql("SELECT min(agent_id) FROM chat_agent_inbox WHERE inbox_id = :i").param("i", inbox)
                .query(Long.class).list().get(0);
        jdbc.sql("INSERT INTO allocation_agent_capacity (tenant_id, agent_id, max_active_chats) VALUES (:t, :a, 1)")
                .param("t", tenant).param("a", agent).update();
        // a second inbox whose only agents are offline, so a request there is queued and the head of its queue cannot be served
        long idleInbox = jdbc.sql("SELECT max(id) FROM chat_inbox WHERE tenant_id = :t").param("t", tenant).query(Long.class).list().get(0);
        jdbc.sql("UPDATE chat_agent_presence SET status = 'OFFLINE' WHERE (tenant_id, agent_id) IN "
                + "(SELECT tenant_id, agent_id FROM chat_agent_inbox WHERE inbox_id = :i)").param("i", idleInbox).update();

        int logStart = POSTGRES.getLogs().length();

        // the workload, through the same code paths and SQL the API uses
        for (int i = 0; i < 20; i++) {
            long conversation = jdbc.sql("INSERT INTO chat_conversation (tenant_id, inbox_id, status) VALUES (:t, :i, 'OPEN') "
                    + "RETURNING id").param("t", tenant).param("i", inbox).query(Long.class).list().get(0);
            service.allocate(tenant, conversation);                    // candidate read, reserve, decision, assignment
            idempotency.tryBegin(tenant, "perf-" + i, "ALLOCATE", "b".repeat(64), Duration.ofHours(1));
            idempotency.find(tenant, "perf-" + i, "ALLOCATE", Duration.ofSeconds(30));
            idempotency.complete(tenant, "perf-" + i, "ALLOCATE", 201, "{}");
            service.status(tenant, conversation);
            if (i % 4 == 0) {
                service.release(tenant, conversation, ReleaseReason.RESOLVED);
            }
        }
        for (int i = 0; i < 10; i++) {                                 // enqueue: position, depth, insert
            long conversation = jdbc.sql("INSERT INTO chat_conversation (tenant_id, inbox_id, status) VALUES (:t, :i, 'OPEN') "
                    + "RETURNING id").param("t", tenant).param("i", idleInbox).query(Long.class).list().get(0);
            service.allocate(tenant, conversation);
        }
        jdbc.sql("/* test-setup */ UPDATE allocation_queue SET next_attempt_at = now() WHERE tenant_id = :t AND inbox_id = :i")
                .param("t", tenant).param("i", idleInbox).update();
        dispatcher.dispatchDue();                                      // poll: due inboxes, sweep, reclaim, claim, serve, retry
        dispatcher.dispatchInbox(tenant, idleInbox, true);
        service.cancelObsoleteQueued();
        service.retryFailed(tenant, null);

        Thread.sleep(500);
        String log = POSTGRES.getLogs().substring(logStart);
        List<String> plans = plansOf(log);
        Path out = Path.of("target", "explain-plans.txt");
        Files.createDirectories(out.getParent());
        Files.writeString(out, "Dataset: " + ROWS + " history assignments, " + TENANTS + " tenants\n\n" + String.join("\n----\n", plans));

        List<String> offenders = plans.stream()
                .filter(p -> p.contains("Query Text:") && (p.contains("allocation_assignment") || p.contains("allocation_queue")))
                .filter(p -> p.contains("Seq Scan on allocation_assignment") || p.contains("Seq Scan on allocation_queue"))
                .filter(p -> !p.contains("/* test-setup */"))
                // The one deliberate exception: the maintenance sweep that cancels waiting conversations which were closed
                // meanwhile. It must consider every waiting row, runs every allocation.queue.sweep-interval (30 s) and is
                // not on any request path.
                .filter(p -> !p.contains("SET status = 'CANCELLED'"))
                .map(p -> p.lines().filter(l -> l.contains("Query Text:")).findFirst().orElse(p))
                .toList();
        // The lookup run on every allocation must use the unique per-conversation index, never walk a tenant's active chats.
        List<String> alreadyAssignedLookups = plans.stream()
                .filter(p -> p.contains("Query Text: SELECT id, tenant_id, inbox_id, conversation_id, agent_id, status")
                        && p.contains("status = 'ACTIVE'"))
                .toList();
        assertThat(alreadyAssignedLookups).as("the already-assigned lookup ran").isNotEmpty();
        assertThat(alreadyAssignedLookups).allSatisfy(p -> assertThat(p).contains("uq_assignment_one_active"));
        assertThat(plans).as("auto_explain logged the application's statements").hasSizeGreaterThan(50);
        assertThat(offenders).as("statements that read a whole table; see target/explain-plans.txt").isEmpty();
    }
}
