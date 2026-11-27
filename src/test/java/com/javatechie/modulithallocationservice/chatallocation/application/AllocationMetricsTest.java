package com.javatechie.modulithallocationservice.chatallocation.application;

import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.Timer;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import io.micrometer.core.instrument.observation.DefaultMeterObservationHandler;
import io.micrometer.observation.ObservationRegistry;
import org.junit.jupiter.api.Test;
import org.springframework.dao.CannotAcquireLockException;
import org.springframework.dao.DataAccessResourceFailureException;
import org.springframework.transaction.CannotCreateTransactionException;
import org.springframework.transaction.TransactionSystemException;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** OBS: counters, the timed observation and the label vocabulary, without Spring. */
class AllocationMetricsTest {

    private final MeterRegistry meters = new SimpleMeterRegistry();
    private final ObservationRegistry observations = ObservationRegistry.create();
    private final AllocationMetrics metrics;

    AllocationMetricsTest() {
        observations.observationConfig().observationHandler(new DefaultMeterObservationHandler(meters));
        metrics = new AllocationMetrics(meters, observations);
    }

    private double counter(String name, String... tags) {
        return meters.find(name).tags(tags).counters().stream().mapToDouble(c -> c.count()).sum();
    }

    @Test
    void aSuccessfulOperationIsTimedAndCountedByModeAndResult() {
        String value = metrics.observe("allocate", () -> "done", r -> new AllocationMetrics.Outcome("NEW", "assigned"));

        assertThat(value).isEqualTo("done");
        assertThat(counter("allocation.requests", "operation", "allocate", "mode", "NEW")).isEqualTo(1);
        assertThat(counter("allocation.failed")).as("an assignment is not a failure").isZero();
        Timer timer = meters.get("allocation.duration").tags("operation", "allocate", "mode", "NEW", "result", "assigned")
                .timer();
        assertThat(timer.count()).isEqualTo(1);
    }

    @Test
    void everyNonSuccessResultCountsAsFailed() {
        for (String result : new String[]{"no_capacity", "already_assigned", "engine_disabled", "queue_full"}) {
            metrics.observe("allocate", () -> 1, r -> new AllocationMetrics.Outcome("NEW", result));
        }
        for (String ok : new String[]{"assigned", "queued", "released", "already_released", "reassigned", "unchanged"}) {
            metrics.observe("allocate", () -> 1, r -> new AllocationMetrics.Outcome("NEW", ok));
        }

        assertThat(counter("allocation.failed")).isEqualTo(4);
        assertThat(counter("allocation.failed", "result", "no_capacity")).isEqualTo(1);
        assertThat(counter("allocation.requests")).isEqualTo(10);
    }

    @Test
    void anExceptionIsCountedAsAnErrorAndRethrown() {
        assertThatThrownBy(() -> metrics.observe("release", () -> {
            throw new IllegalStateException("boom");
        }, r -> new AllocationMetrics.Outcome("NONE", "released"))).isInstanceOf(IllegalStateException.class);

        assertThat(counter("allocation.failed", "result", "error")).isEqualTo(1);
        assertThat(counter("allocation.requests", "operation", "release", "mode", "NONE")).isEqualTo(1);
        assertThat(meters.get("allocation.duration").tags("operation", "release", "result", "error").timer().count())
                .isEqualTo(1);
    }

    @Test
    void aTransientDatabaseFaultHasItsOwnResult() {
        assertThatThrownBy(() -> metrics.observe("allocate", () -> {
            throw new CannotAcquireLockException("locked");
        }, r -> new AllocationMetrics.Outcome("NEW", "assigned"))).isInstanceOf(CannotAcquireLockException.class);

        assertThat(counter("allocation.failed", "result", "db_transient")).isEqualTo(1);
    }

    @Test
    void anUnreachableDatabaseIsLabelledDbUnavailable() {
        assertThatThrownBy(() -> metrics.observe("allocate", () -> {
            throw new DataAccessResourceFailureException("connection refused");
        }, r -> new AllocationMetrics.Outcome("NEW", "assigned"))).isInstanceOf(DataAccessResourceFailureException.class);

        assertThat(counter("allocation.failed", "result", "db_unavailable")).isEqualTo(1);
    }

    @Test
    void aPoolTimeoutAndAFailedCommitHaveTheirOwnLabels() {
        assertThatThrownBy(() -> metrics.observe("allocate", () -> {
            throw new CannotCreateTransactionException("could not open the transaction: pool exhausted");
        }, r -> new AllocationMetrics.Outcome("NEW", "assigned"))).isInstanceOf(CannotCreateTransactionException.class);
        assertThatThrownBy(() -> metrics.observe("allocate", () -> {
            throw new TransactionSystemException("commit failed");
        }, r -> new AllocationMetrics.Outcome("NEW", "assigned"))).isInstanceOf(TransactionSystemException.class);

        assertThat(counter("allocation.failed", "result", "db_unavailable")).isEqualTo(1);
        assertThat(counter("allocation.failed", "result", "commit_uncertain")).isEqualTo(1);
    }

    @Test
    void theRemainingCountersUseTheSpecNames() {
        metrics.success("BALANCED", "NEW", "queue");
        metrics.queued("no_capacity");
        metrics.retry("40P01");
        metrics.retry("lost_race");
        metrics.strategyFallback();
        metrics.queueFailed();
        metrics.drift(3);
        metrics.idempotentReplay();
        metrics.utilization(0.5);
        metrics.utilization(1.0);
        Timer.Sample sample = metrics.startTransaction();
        metrics.stopTransaction(sample, "allocate");

        assertThat(counter("allocation.success", "strategy", "BALANCED", "mode", "NEW", "source", "queue")).isEqualTo(1);
        assertThat(counter("allocation.queued", "reason", "no_capacity")).isEqualTo(1);
        assertThat(counter("allocation.retry", "reason", "40P01")).isEqualTo(1);
        assertThat(counter("allocation.retry", "reason", "lost_race")).isEqualTo(1);
        assertThat(counter("allocation.strategy.fallback")).isEqualTo(1);
        assertThat(counter("allocation.queue.failed")).isEqualTo(1);
        assertThat(counter("allocation.counter.drift")).isEqualTo(3);
        assertThat(counter("allocation.idempotent.replay")).isEqualTo(1);
        assertThat(meters.get("allocation.agent.capacity.utilization").summary().count()).isEqualTo(2);
        assertThat(meters.get("allocation.agent.capacity.utilization").summary().mean()).isEqualTo(0.75);
        assertThat(meters.get("allocation.db.transaction.duration").tag("operation", "allocate").timer().count())
                .isEqualTo(1);
    }
}
