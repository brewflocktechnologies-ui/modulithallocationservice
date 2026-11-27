package com.javatechie.modulithallocationservice.chatallocation;

import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.testcontainers.postgresql.PostgreSQLContainer;

/**
 * Base for every test that touches the allocation schema. TST-2: real PostgreSQL (same major version as
 * docker-compose), never H2. One container is shared by the whole test JVM.
 */
@SpringBootTest(properties = {
        "allocation.scheduling.enabled=false",
        "allocation.queue.enabled=false",              // queue tests opt in; the rest assert direct refusals
        "allocation.queue.dispatcher-enabled=false",
        "allocation.rate-limit.enabled=false",         // tests fire hundreds of requests for one tenant; the limit has its own test
        "allocation.engine.cache-ttl=0s"})             // flag changes in tests take effect immediately
public abstract class PostgresIntegrationTest {

    // Every distinct test configuration keeps its own cached Spring context and connection pool for the whole run,
    // so the server needs far more than the default 100 connections.
    private static final PostgreSQLContainer POSTGRES = new PostgreSQLContainer("postgres:17")
            .withCommand("postgres", "-c", "max_connections=500");

    static {
        POSTGRES.start();
    }

    /** The database server log, so a failing concurrency test can show the lock cycle PostgreSQL recorded. */
    protected static String serverLog() {
        return POSTGRES.getLogs();
    }

    @DynamicPropertySource
    static void datasource(DynamicPropertyRegistry registry) {
        registry.add("spring.datasource.url", POSTGRES::getJdbcUrl);
        registry.add("spring.datasource.username", POSTGRES::getUsername);
        registry.add("spring.datasource.password", POSTGRES::getPassword);
    }
}
