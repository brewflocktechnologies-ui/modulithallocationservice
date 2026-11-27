package com.javatechie.modulithallocationservice.chatallocation.api;

import com.javatechie.modulithallocationservice.chatallocation.ChatFixture;
import com.javatechie.modulithallocationservice.chatallocation.PostgresIntegrationTest;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.web.context.WebApplicationContext;

import javax.sql.DataSource;
import java.sql.Connection;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;

/**
 * NFR-13: when every connection is busy a request waits a bounded time and is then answered 503 with Retry-After. This was
 * found by a load test: a pool timeout carries no SQLState, and the retry classifier used to crash on it with a 500.
 */
@SpringBootTest(properties = {
        "allocation.scheduling.enabled=false",
        "allocation.queue.enabled=false",
        "allocation.queue.dispatcher-enabled=false",
        "allocation.engine.cache-ttl=0s",
        "spring.datasource.hikari.maximum-pool-size=2",      // start-up itself needs two (Flyway, then Hibernate)
        "spring.datasource.hikari.minimum-idle=0",
        "spring.datasource.hikari.connection-timeout=250"})
@Import(ChatFixture.class)
class PoolExhaustionTests extends PostgresIntegrationTest {

    @Autowired
    WebApplicationContext context;
    @Autowired
    CorrelationIdFilter correlationFilter;
    @Autowired
    DataSource dataSource;
    @Autowired
    ChatFixture fx;

    @Test
    void anExhaustedPoolAnswers503WithRetryAfterInsteadOfCrashing() throws Exception {
        long tenant = fx.tenant();
        long inbox = fx.inbox(tenant, null);
        fx.onlineAgent(tenant, inbox);
        long conversation = fx.openConversation(tenant, inbox);
        MockMvc mvc = MockMvcBuilders.webAppContextSetup(context).addFilters(correlationFilter).build();
        String key = UUID.randomUUID().toString();

        MvcResult exhausted;
        try (Connection first = dataSource.getConnection(); Connection second = dataSource.getConnection()) {   // both taken
            exhausted = mvc.perform(post("/api/v1/conversations/" + conversation + "/assignment")
                    .header("X-Tenant-Id", tenant).header("Idempotency-Key", key)).andReturn();
            assertThat(first.isValid(1) && second.isValid(1)).isTrue();
        }

        assertThat(exhausted.getResponse().getStatus()).isEqualTo(503);
        assertThat(exhausted.getResponse().getHeader("Retry-After")).isEqualTo("1");
        assertThat(exhausted.getResponse().getContentAsString()).contains("urn:chatallocation:problem:allocation-unavailable");
        // nothing was committed, so the same key retried once the pool is free succeeds
        MvcResult retry = mvc.perform(post("/api/v1/conversations/" + conversation + "/assignment")
                .header("X-Tenant-Id", tenant).header("Idempotency-Key", key)).andReturn();
        assertThat(retry.getResponse().getStatus()).isEqualTo(201);
    }
}
