package com.javatechie.modulithallocationservice.chatallocation.application;

import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import io.micrometer.observation.ObservationRegistry;
import org.junit.jupiter.api.Test;
import org.springframework.dao.DataAccessResourceFailureException;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.transaction.support.SimpleTransactionStatus;
import org.springframework.transaction.support.TransactionCallback;
import org.springframework.transaction.support.TransactionOperations;

import java.sql.SQLException;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.RETURNS_DEEP_STUBS;
import static org.mockito.Mockito.mock;

/** INV-8: transient faults are retried a bounded number of times; everything else fails fast. */
class TransactionRunnerTest {

    private final TransactionOperations transactions = new TransactionOperations() {
        @Override
        public <T> T execute(TransactionCallback<T> action) {
            return action.doInTransaction(new SimpleTransactionStatus());
        }
    };
    private final JdbcClient jdbc = mock(JdbcClient.class, RETURNS_DEEP_STUBS);
    private final AllocationProperties properties = new AllocationProperties();
    private final SimpleMeterRegistry meters = new SimpleMeterRegistry();
    private final AllocationMetrics metrics = new AllocationMetrics(meters, ObservationRegistry.NOOP);
    private final TransactionRunner runner = new TransactionRunner(transactions, jdbc, properties, metrics);

    private static RuntimeException failure(String sqlState) {
        return new DataAccessResourceFailureException("db", new SQLException("boom", sqlState));
    }

    @Test
    void returnsTheWorkResultOnSuccess() {
        String result = runner.run(status -> "ok");

        assertThat(result).isEqualTo("ok");
    }

    @Test
    void retriesTransientFailuresThenSucceeds() {
        AtomicInteger calls = new AtomicInteger();

        String result = runner.run(status -> {
            if (calls.incrementAndGet() < 3) {
                throw failure(calls.get() == 1 ? "40001" : "40P01");
            }
            return "recovered";
        });

        assertThat(result).isEqualTo("recovered");
        assertThat(calls).hasValue(3);
    }

    @Test
    void lockTimeoutIsTransientToo() {
        AtomicInteger calls = new AtomicInteger();

        runner.run(status -> {
            if (calls.incrementAndGet() == 1) {
                throw failure("55P03");
            }
            return null;
        });

        assertThat(calls).hasValue(2);
    }

    @Test
    void givesUpAfterTheConfiguredNumberOfRetries() {
        properties.getDb().setMaxRetries(2);
        AtomicInteger calls = new AtomicInteger();

        assertThatThrownBy(() -> runner.run(status -> {
            calls.incrementAndGet();
            throw failure("40001");
        })).isInstanceOf(DataAccessResourceFailureException.class);

        assertThat(calls).hasValue(3); // first try + 2 retries
    }

    @Test
    void uniqueViolationIsABusinessOutcomeAndIsNotRetried() {
        AtomicInteger calls = new AtomicInteger();

        assertThatThrownBy(() -> runner.run(status -> {
            calls.incrementAndGet();
            throw new DuplicateKeyException("dup", new SQLException("dup", "23505"));
        })).isInstanceOf(DuplicateKeyException.class);

        assertThat(calls).hasValue(1);
    }

    @Test
    void failureWithoutAnSqlCauseIsNotTransient() {
        AtomicInteger calls = new AtomicInteger();

        assertThatThrownBy(() -> runner.run(status -> {
            calls.incrementAndGet();
            throw new IllegalStateException("bug");
        })).isInstanceOf(IllegalStateException.class);

        assertThat(calls).hasValue(1);
    }

    @Test
    void aFailureWithoutAnSqlStateIsRethrownUnchangedNotTurnedIntoANullPointerException() {
        // what Hikari throws when the pool times out: an SQLException with no SQLState at all
        SQLException poolTimeout = new SQLException("Connection is not available, request timed out after 2000ms", (String) null);
        AtomicInteger calls = new AtomicInteger();

        assertThatThrownBy(() -> runner.run(status -> {
            calls.incrementAndGet();
            throw new DataAccessResourceFailureException("pool exhausted", poolTimeout);
        })).isInstanceOf(DataAccessResourceFailureException.class).hasCause(poolTimeout);

        assertThat(calls).as("not a transient fault, so not retried").hasValue(1);
        assertThat(TransactionRunner.isTransient(poolTimeout)).isFalse();
    }

    @Test
    void transientStateIsFoundAnywhereInTheCauseChain() {
        RuntimeException nested = new RuntimeException("outer",
                new RuntimeException("middle", new SQLException("deep", "40P01")));

        assertThat(TransactionRunner.isTransient(nested)).isTrue();
        assertThat(TransactionRunner.isTransient(new RuntimeException("plain"))).isFalse();
    }
}
