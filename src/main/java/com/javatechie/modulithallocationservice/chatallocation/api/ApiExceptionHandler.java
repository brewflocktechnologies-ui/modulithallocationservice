package com.javatechie.modulithallocationservice.chatallocation.api;

import org.springframework.dao.DataAccessResourceFailureException;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.dao.TransientDataAccessException;
import org.springframework.http.ResponseEntity;
import org.springframework.transaction.TransactionException;
import org.springframework.http.converter.HttpMessageNotReadableException;
import org.springframework.web.bind.MissingRequestHeaderException;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.RestControllerAdvice;
import org.springframework.web.method.annotation.MethodArgumentTypeMismatchException;

import java.util.Objects;
import java.util.stream.Stream;

/**
 * RFC 9457 problems for failures that happen outside the engine (spec section 11). Scoped to the allocation
 * controller so the parking endpoints keep their own behaviour.
 */
@RestControllerAdvice(assignableTypes = {AllocationController.class, SetupController.class})
public class ApiExceptionHandler {

    private final ProblemFactory problems;

    public ApiExceptionHandler(ProblemFactory problems) {
        this.problems = problems;
    }

    @ExceptionHandler(MissingRequestHeaderException.class)
    ResponseEntity<String> missingHeader(MissingRequestHeaderException e) {
        return ApiResponses.toEntity(problems.validation("The " + e.getHeaderName() + " header is required."), null);
    }

    @ExceptionHandler(MethodArgumentTypeMismatchException.class)
    ResponseEntity<String> badArgument(MethodArgumentTypeMismatchException e) {
        return ApiResponses.toEntity(problems.validation("'" + e.getName() + "' has an invalid value."), null);
    }

    @ExceptionHandler(HttpMessageNotReadableException.class)
    ResponseEntity<String> unreadableBody(HttpMessageNotReadableException e) {
        return ApiResponses.toEntity(problems.validation("The request body is missing or malformed."), null);
    }

    /**
     * A caller whose tenant does not exist: the first write of the request (the idempotency record or the policy row)
     * breaks the foreign key to {@code chat_tenant}. That is a 404, the same answer the setup API gives, not a 500.
     * Any other integrity violation is a real fault and keeps its 500.
     */
    @ExceptionHandler(DataIntegrityViolationException.class)
    ResponseEntity<String> integrityViolation(DataIntegrityViolationException e) {
        if (!isUnknownTenant(e)) {
            throw e;
        }
        return ApiResponses.toEntity(problems.problem(404, "tenant-not-found", "Tenant not found",
                "The tenant of the caller does not exist."), null);
    }

    private static boolean isUnknownTenant(Throwable e) {
        return Stream.iterate(e, Objects::nonNull, Throwable::getCause)
                .map(Throwable::getMessage)
                .filter(Objects::nonNull)
                .anyMatch(message -> message.contains("violates foreign key constraint")
                        && message.contains("_tenant_id_fkey"));
    }

    /**
     * The database could not complete the request: a transient fault that survived its retries, an unreachable database, a
     * pool that timed out (NFR-13), or a transaction that could not start or commit (section 11: commit_uncertain). Nothing
     * is known to have been committed except in the last case, and the idempotency record makes a retry with the same
     * Idempotency-Key safe in all of them.
     */
    @ExceptionHandler({TransientDataAccessException.class, DataAccessResourceFailureException.class,
            TransactionException.class})
    ResponseEntity<String> databaseUnavailable(RuntimeException e) {
        ApiResponse unavailable = problems.problem(503, "allocation-unavailable", "Allocation unavailable",
                "The database could not complete the request. Retry with the same Idempotency-Key.");
        return ApiResponses.toEntity(new ApiResponse(unavailable.status(), unavailable.body(), false, 1), null);
    }
}
