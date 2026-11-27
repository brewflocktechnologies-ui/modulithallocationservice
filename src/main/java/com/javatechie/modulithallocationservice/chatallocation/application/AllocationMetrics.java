package com.javatechie.modulithallocationservice.chatallocation.application;

import io.micrometer.core.instrument.DistributionSummary;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.Timer;
import io.micrometer.observation.Observation;
import io.micrometer.observation.ObservationRegistry;
import org.springframework.dao.DataAccessResourceFailureException;
import org.springframework.dao.TransientDataAccessException;
import org.springframework.stereotype.Component;
import org.springframework.transaction.CannotCreateTransactionException;
import org.springframework.transaction.TransactionSystemException;

import java.util.Set;
import java.util.function.Function;
import java.util.function.Supplier;

/**
 * Every metric and timed span of the engine (spec section 15). The tags are a short, fixed vocabulary (operation, mode,
 * result, strategy, source, reason): tenant, agent, conversation, idempotency key and correlation ids are never tags
 * (OBS-3); they go to logs and traces instead.
 *
 * <p>Each use case runs inside an {@link Observation}: the metrics handler turns it into the
 * {@code allocation.duration} timer and, when a tracing bridge is present, into a span named
 * {@code allocation.<operation>}.
 */
@Component
public class AllocationMetrics {

    /** What an operation ended as: the rollout mode and a result label from the spec's error table (section 11). */
    public record Outcome(String mode, String result) {
    }

    /** Results that are not failures; everything else also counts in {@code allocation.failed}. */
    private static final Set<String> SUCCESS = Set.of(
            "assigned", "queued", "released", "already_released", "reassigned", "unchanged");

    private final MeterRegistry registry;
    private final ObservationRegistry observations;

    public AllocationMetrics(MeterRegistry registry, ObservationRegistry observations) {
        this.registry = registry;
        this.observations = observations;
    }

    /** Runs one use case as a timed observation and counts it by mode and result. */
    public <T> T observe(String operation, Supplier<T> work, Function<T, Outcome> classify) {
        Observation observation = Observation.createNotStarted("allocation.duration", observations)
                .contextualName("allocation." + operation)
                .lowCardinalityKeyValue("operation", operation)
                .start();
        try (Observation.Scope scope = observation.openScope()) {
            T result = work.get();
            Outcome outcome = classify.apply(result);
            finish(observation, operation, outcome);
            return result;
        } catch (RuntimeException e) {
            observation.error(e);
            finish(observation, operation, new Outcome("NONE", failureLabel(e)));
            throw e;
        } finally {
            observation.stop();
        }
    }

    /** Spec section 11 labels for failures that are not business outcomes. */
    private static String failureLabel(RuntimeException e) {
        if (e instanceof DataAccessResourceFailureException || e instanceof CannotCreateTransactionException) {
            return "db_unavailable";            // no connection could be had, or a transaction could not even start
        }
        if (e instanceof TransactionSystemException) {
            return "commit_uncertain";          // the commit itself failed: the outcome is not known to the server
        }
        return e instanceof TransientDataAccessException ? "db_transient" : "error";
    }

    private void finish(Observation observation, String operation, Outcome outcome) {
        observation.lowCardinalityKeyValue("mode", outcome.mode()).lowCardinalityKeyValue("result", outcome.result());
        registry.counter("allocation.requests", "operation", operation, "mode", outcome.mode()).increment();
        if (!SUCCESS.contains(outcome.result())) {
            registry.counter("allocation.failed", "result", outcome.result()).increment();
        }
    }

    // ------------------------------------------------------------------ counters

    /** A committed assignment; {@code source} is api or queue. */
    public void success(String strategy, String mode, String source) {
        registry.counter("allocation.success", "strategy", strategy, "mode", mode, "source", source).increment();
    }

    /** A conversation was queued; {@code reason} is no_eligible or no_capacity. */
    public void queued(String reason) {
        registry.counter("allocation.queued", "reason", reason).increment();
    }

    /** A retried transaction (the SQLSTATE) or a lost reservation race (lost_race). */
    public void retry(String reason) {
        registry.counter("allocation.retry", "reason", reason).increment();
    }

    public void strategyFallback() {
        registry.counter("allocation.strategy.fallback").increment();
    }

    /** FR-15: a queue row ran out of attempts and was dead-lettered. */
    public void queueFailed() {
        registry.counter("allocation.queue.failed").increment();
    }

    /** INV-9: counters that disagreed with their ACTIVE rows and were corrected. Any value above zero is a bug. */
    public void drift(int corrected) {
        registry.counter("allocation.counter.drift").increment(corrected);
    }

    public void idempotentReplay() {
        registry.counter("allocation.idempotent.replay").increment();
    }

    /** Utilisation (active / capacity) of the agent a decision picked, sampled at each assignment. */
    public void utilization(double utilization) {
        DistributionSummary.builder("allocation.agent.capacity.utilization")
                .publishPercentileHistogram(false)
                .register(registry)
                .record(utilization);
    }

    // ------------------------------------------------------------------ transaction timer

    /** How long taking the conversation row lock took (spec OBS-2 {@code allocation_db_lock_wait}). */
    public void lockWait(long nanos, String operation) {
        Timer.builder("allocation.db.lock.wait").tag("operation", operation).register(registry)
                .record(nanos, java.util.concurrent.TimeUnit.NANOSECONDS);
    }

    public Timer.Sample startTransaction() {
        return Timer.start(registry);
    }

    public void stopTransaction(Timer.Sample sample, String operation) {
        sample.stop(Timer.builder("allocation.db.transaction.duration").tag("operation", operation).register(registry));
    }
}
