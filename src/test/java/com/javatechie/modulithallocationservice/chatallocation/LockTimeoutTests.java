package com.javatechie.modulithallocationservice.chatallocation;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;

import javax.sql.DataSource;
import java.sql.Connection;
import java.sql.SQLException;
import java.sql.Statement;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.catchThrowable;

/** INV-8/INV-10: a blocked lock fails after the configured timeout and is retried a bounded number of times. */
@SpringBootTest(properties = {
        "allocation.scheduling.enabled=false",
        "allocation.queue.enabled=false",
        "allocation.queue.dispatcher-enabled=false",
        "allocation.db.lock-timeout=300ms",
        "allocation.db.max-retries=1"})
@Import(ChatFixture.class)
class LockTimeoutTests extends PostgresIntegrationTest {

    @Autowired
    ChatAllocationService service;
    @Autowired
    ChatFixture fx;
    @Autowired
    DataSource dataSource;

    @Test
    void blockedConversationRowTimesOutRetriesOnceThenFailsAndRecoversWhenFreed() throws Exception {
        long tenant = fx.tenant();
        long inbox = fx.inbox(tenant, null);
        long agent = fx.onlineAgent(tenant, inbox);
        long conversation = fx.openConversation(tenant, inbox);

        try (Connection blocker = dataSource.getConnection()) {
            blocker.setAutoCommit(false);
            try (Statement lock = blocker.createStatement()) {
                lock.execute("SELECT 1 FROM chat_conversation WHERE id = " + conversation + " FOR UPDATE");
            }

            long started = System.nanoTime();
            Throwable thrown = catchThrowable(() -> service.allocate(tenant, conversation));
            long elapsedMillis = (System.nanoTime() - started) / 1_000_000;

            assertThat(thrown).isNotNull();
            Throwable root = thrown;
            while (root.getCause() != null) {
                root = root.getCause();
            }
            assertThat(root).isInstanceOf(SQLException.class);
            assertThat(((SQLException) root).getSQLState()).isEqualTo("55P03");   // lock_not_available
            assertThat(elapsedMillis).as("first try + one retry, each waiting ~300 ms").isGreaterThanOrEqualTo(550);
            blocker.rollback();
        }

        // nothing was committed by the failed attempts, and the conversation is allocatable once freed
        assertThat(fx.counter(tenant, agent)).isZero();
        assertThat(service.allocate(tenant, conversation)).isInstanceOf(AllocationResult.Assigned.class);
    }
}
