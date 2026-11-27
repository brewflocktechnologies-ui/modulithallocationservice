package com.javatechie.modulithallocationservice.chatallocation.application;

import io.micrometer.core.instrument.Timer;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Component;
import org.springframework.transaction.TransactionStatus;
import org.springframework.transaction.support.TransactionOperations;

import java.sql.SQLException;
import java.util.Set;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.locks.LockSupport;
import java.util.function.Function;

/**
 * Runs one allocation operation as one READ COMMITTED transaction (INV-10) with a bounded lock
 * timeout, and retries it on transient faults only (INV-8). Business outcomes, including a unique
 * violation, are never retried here.
 */
@Component
public class TransactionRunner {

    /** serialization_failure, deadlock_detected, lock_not_available. */
    private static final Set<String> TRANSIENT_SQL_STATES = Set.of("40001", "40P01", "55P03");

    private final TransactionOperations transactions;
    private final JdbcClient jdbc;
    private final AllocationProperties properties;
    private final AllocationMetrics metrics;

    public TransactionRunner(TransactionOperations transactions, JdbcClient jdbc,
                             AllocationProperties properties, AllocationMetrics metrics) {
        this.transactions = transactions;
        this.jdbc = jdbc;
        this.properties = properties;
        this.metrics = metrics;
    }

    public <T> T run(Function<TransactionStatus, T> work) {
        return run("other", work);
    }

    /** @param operation the label of the {@code allocation.db.transaction.duration} timer */
    public <T> T run(String operation, Function<TransactionStatus, T> work) {
        int retries = 0;
        while (true) {
            Timer.Sample sample = metrics.startTransaction();
            try {
                T result = transactions.execute(status -> {
                    applyLockTimeout();
                    return work.apply(status);
                });
                metrics.stopTransaction(sample, operation);
                return result;
            } catch (RuntimeException e) {
                metrics.stopTransaction(sample, operation);
                String state = transientState(e);
                if (state == null || retries >= properties.getDb().getMaxRetries()) {
                    throw e;
                }
                retries++;
                metrics.retry(state);
                // Jittered 10-50 ms pause; parkNanos has no checked exception to handle.
                LockSupport.parkNanos(TimeUnit.MILLISECONDS.toNanos(ThreadLocalRandom.current().nextLong(10, 51)));
            }
        }
    }

    private void applyLockTimeout() {
        jdbc.sql("SELECT set_config('lock_timeout', :timeout, true)")
                .param("timeout", properties.getDb().getLockTimeout().toMillis() + "ms")
                .query()
                .singleValue();
    }

    static boolean isTransient(Throwable error) {
        return transientState(error) != null;
    }

    /** The SQLSTATE that makes a failure transient (INV-8), or null when it is not. */
    private static String transientState(Throwable error) {
        for (Throwable t = error; t != null; t = t.getCause()) {
            // The state is null for failures that never reached the server, such as a pool that timed out (Set.of rejects null)
            if (t instanceof SQLException sql && sql.getSQLState() != null
                    && TRANSIENT_SQL_STATES.contains(sql.getSQLState())) {
                return sql.getSQLState();
            }
        }
        return null;
    }
}
