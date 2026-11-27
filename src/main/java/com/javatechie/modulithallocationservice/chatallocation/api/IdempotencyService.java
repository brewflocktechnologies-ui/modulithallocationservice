package com.javatechie.modulithallocationservice.chatallocation.api;

import com.javatechie.modulithallocationservice.chatallocation.application.AllocationMetrics;
import com.javatechie.modulithallocationservice.chatallocation.application.AllocationProperties;
import com.javatechie.modulithallocationservice.chatallocation.application.TransactionRunner;
import com.javatechie.modulithallocationservice.chatallocation.persistence.IdempotencyRepository;
import com.javatechie.modulithallocationservice.chatallocation.persistence.IdempotencyRepository.StoredResponse;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;

import java.util.Optional;
import java.util.function.Supplier;

/**
 * FR-18: the idempotency record is written in its own short transaction before any allocation logic, and
 * completed after the allocation transaction has committed. A retry therefore gets the committed answer
 * and never allocates a second time.
 */
@Service
public class IdempotencyService {

    private sealed interface Start {
        /** This call owns the key and must do the work. */
        record Fresh() implements Start {
        }

        /** An earlier attempt died mid-flight (older than the timeout); this call took the record over. */
        record Abandoned() implements Start {
        }

        record Replay(ApiResponse stored) implements Start {
        }

        record InProgress() implements Start {
        }

        record KeyReused() implements Start {
        }
    }

    private final IdempotencyRepository repository;
    private final TransactionRunner runner;
    private final AllocationProperties properties;
    private final ProblemFactory problems;
    private final AllocationMetrics metrics;

    public IdempotencyService(IdempotencyRepository repository, TransactionRunner runner,
                              AllocationProperties properties, ProblemFactory problems, AllocationMetrics metrics) {
        this.metrics = metrics;
        this.repository = repository;
        this.runner = runner;
        this.properties = properties;
        this.problems = problems;
    }

    /**
     * @param key     the Idempotency-Key, or null to run without protection
     * @param work    performs the operation and renders its response
     * @param recover for an abandoned record: rebuilds the response from what the database already holds
     *                (an assignment that committed before the crash) without allocating again; empty means
     *                nothing committed, so the work runs normally
     */
    public ApiResponse execute(long tenantId, String key, String operation, String requestHash,
                               Supplier<ApiResponse> work, Supplier<Optional<ApiResponse>> recover) {
        if (key == null) {
            return work.get();
        }
        Start start = runner.run(status -> begin(tenantId, key, operation, requestHash));
        if (start instanceof Start.Replay replay) {
            metrics.idempotentReplay();
            return replay.stored();
        }
        if (start instanceof Start.InProgress) {
            return new ApiResponse(409, problems.problem(409, "request-in-progress", "Request in progress",
                    "An earlier request with this Idempotency-Key is still being processed.").body(), false, 1);
        }
        if (start instanceof Start.KeyReused) {
            return problems.problem(422, "idempotency-key-reused", "Idempotency key reused",
                    "This Idempotency-Key was already used with a different request.");
        }
        // A failure inside work() propagates and leaves the record IN_PROGRESS for the timeout handling above.
        ApiResponse response = start instanceof Start.Abandoned
                ? recover.get().orElseGet(work)
                : work.get();
        return runner.run(status -> {
            repository.complete(tenantId, key, operation, response.status(), response.body());
            return response;
        });
    }

    private Start begin(long tenantId, String key, String operation, String requestHash) {
        if (repository.tryBegin(tenantId, key, operation, requestHash, properties.getIdempotency().getTtl())) {
            return new Start.Fresh();
        }
        StoredResponse existing = repository
                .find(tenantId, key, operation, properties.getIdempotency().getInProgressTimeout()).orElseThrow();
        if (!existing.requestHash().equals(requestHash)) {
            return new Start.KeyReused();
        }
        if (existing.isCompleted()) {
            return new Start.Replay(new ApiResponse(existing.responseStatus(), existing.responseBody(), true, null));
        }
        if (existing.abandoned() && repository.takeOver(tenantId, key, operation, requestHash,
                properties.getIdempotency().getInProgressTimeout())) {
            return new Start.Abandoned();
        }
        return new Start.InProgress();
    }

    /** Removes records past {@code allocation.idempotency.ttl}. */
    public int purgeExpired() {
        return runner.run(status -> repository.purgeExpired());
    }

    @Scheduled(fixedDelayString = "PT1H", initialDelayString = "PT1H")
    void scheduledPurge() {
        if (properties.getScheduling().isEnabled()) {
            purgeExpired();
        }
    }
}
