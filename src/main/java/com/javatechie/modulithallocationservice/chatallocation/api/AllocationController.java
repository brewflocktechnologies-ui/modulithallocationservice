package com.javatechie.modulithallocationservice.chatallocation.api;

import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestAttribute;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.util.Optional;
import java.util.function.Supplier;

/**
 * REST surface of the chat allocation engine (spec section 9: API-1 to API-9, plus snooze and reopen).
 *
 * <p>Every request is authenticated by {@link PrincipalInterceptor} before it gets here; the tenant is taken from the
 * principal only (SEC-1). {@link AccessGuard} then applies the role matrix (SEC-2) and the rate limits (SEC-4), and the
 * engine does the work. With {@code allocation.security.mode=HEADER} (the default) the principal is built from request
 * headers and is NOT authenticated; set the mode to JWT before exposing the endpoints.
 */
@RestController
@RequestMapping("/api/v1")
public class AllocationController {

    private static final String IDEMPOTENCY_HEADER = "Idempotency-Key";
    private static final String PRINCIPAL = PrincipalInterceptor.ATTRIBUTE;

    private final AllocationApiService api;
    private final AccessGuard guard;

    public AllocationController(AllocationApiService api, AccessGuard guard) {
        this.api = api;
        this.guard = guard;
    }

    /** Runs {@code work} unless the guard already produced a refusal. */
    private static ResponseEntity<String> guarded(Optional<ApiResponse> refusal, String location,
                                                  Supplier<ApiResponse> work) {
        return ApiResponses.toEntity(refusal.orElseGet(work), location);
    }

    private static Optional<ApiResponse> first(Optional<ApiResponse> a, Supplier<Optional<ApiResponse>> b) {
        return a.isPresent() ? a : b.get();
    }

    /** API-1: allocate an agent. 201 assigned, 202 queued; 409/422 problem otherwise. */
    @PostMapping("/conversations/{conversationId}/assignment")
    public ResponseEntity<String> allocate(
            @PathVariable long conversationId,
            @RequestAttribute(PRINCIPAL) AllocationPrincipal who,
            @RequestHeader(value = IDEMPOTENCY_HEADER, required = false) String idempotencyKey,
            @RequestBody(required = false) AllocateRequest body,
            @RequestAttribute(CorrelationIdFilter.ATTRIBUTE) String correlationId) {
        boolean override = body != null && body.strategyOverride() != null;
        Optional<ApiResponse> refusal = first(guard.limitAllocate(who),
                () -> guard.allocate(who, conversationId, override));
        return guarded(refusal, "/api/v1/conversations/" + conversationId + "/assignment",
                () -> api.allocate(who.tenantId(), conversationId, body, idempotencyKey, correlationId));
    }

    /** API-2: release the active assignment; idempotent. */
    @DeleteMapping("/conversations/{conversationId}/assignment")
    public ResponseEntity<String> release(
            @PathVariable long conversationId,
            @RequestAttribute(PRINCIPAL) AllocationPrincipal who,
            @RequestHeader(value = IDEMPOTENCY_HEADER, required = false) String idempotencyKey,
            @RequestBody(required = false) ReleaseRequest body) {
        return guarded(guard.release(who, conversationId), null,
                () -> api.release(who.tenantId(), conversationId, body, idempotencyKey));
    }

    /** API-3: move the active assignment to another agent, all or nothing. */
    @PutMapping("/conversations/{conversationId}/assignment")
    public ResponseEntity<String> reassign(
            @PathVariable long conversationId,
            @RequestAttribute(PRINCIPAL) AllocationPrincipal who,
            @RequestHeader(value = IDEMPOTENCY_HEADER, required = false) String idempotencyKey,
            @RequestBody ReassignRequest body) {
        return guarded(guard.reassign(who, conversationId, Boolean.TRUE.equals(body.force())), null,
                () -> api.reassign(who.tenantId(), conversationId, body, idempotencyKey));
    }

    /** ASSIGNED to PARKED: the conversation is snoozed, the agent keeps no slot but is remembered. */
    @PostMapping("/conversations/{conversationId}/assignment/snooze")
    public ResponseEntity<String> snooze(
            @PathVariable long conversationId,
            @RequestAttribute(PRINCIPAL) AllocationPrincipal who,
            @RequestHeader(value = IDEMPOTENCY_HEADER, required = false) String idempotencyKey) {
        return guarded(guard.release(who, conversationId), null,
                () -> api.snooze(who.tenantId(), conversationId, idempotencyKey));
    }

    /** PARKED to ASSIGNED, or to the head of the queue when the previous agent is full. */
    @PostMapping("/conversations/{conversationId}/assignment/reopen")
    public ResponseEntity<String> reopen(
            @PathVariable long conversationId,
            @RequestAttribute(PRINCIPAL) AllocationPrincipal who,
            @RequestHeader(value = IDEMPOTENCY_HEADER, required = false) String idempotencyKey,
            @RequestAttribute(CorrelationIdFilter.ATTRIBUTE) String correlationId) {
        return guarded(first(guard.limitAllocate(who), () -> guard.status(who, conversationId)),
                "/api/v1/conversations/" + conversationId + "/assignment",
                () -> api.reopen(who.tenantId(), conversationId, idempotencyKey, correlationId));
    }

    /** API-7: return dead-lettered queue rows to the queue; 202 with how many. Tenant admins and the system. */
    @PostMapping("/admin/allocation/queue/retry")
    public ResponseEntity<String> retryQueue(
            @RequestAttribute(PRINCIPAL) AllocationPrincipal who,
            @RequestHeader(value = IDEMPOTENCY_HEADER, required = false) String idempotencyKey,
            @RequestParam(value = "inboxId", required = false) Long inboxId) {
        return guarded(guard.retryQueue(who), null,
                () -> api.retryQueue(who.tenantId(), inboxId, idempotencyKey));
    }

    /** API-8: read the strategy, capacity, queue and rollout settings of a TENANT, TEAM or INBOX. */
    @GetMapping("/admin/allocation/policies/{scopeType}/{scopeId}")
    public ResponseEntity<String> getPolicy(@PathVariable String scopeType, @PathVariable long scopeId,
                                            @RequestAttribute(PRINCIPAL) AllocationPrincipal who) {
        return guarded(guard.admin(who), null, () -> api.getPolicy(who.tenantId(), scopeType, scopeId));
    }

    /** API-8: replace the settings at a scope; omitted fields are cleared. Changes are audited with the caller. */
    @PutMapping("/admin/allocation/policies/{scopeType}/{scopeId}")
    public ResponseEntity<String> putPolicy(@PathVariable String scopeType, @PathVariable long scopeId,
                                            @RequestAttribute(PRINCIPAL) AllocationPrincipal who,
                                            @RequestBody PolicyRequest body) {
        return guarded(guard.admin(who), null,
                () -> api.putPolicy(who.tenantId(), scopeType, scopeId, body, who.actorId()));
    }

    /** API-9: read an agent capacity override, global or for one inbox ({@code ?inboxId=}). */
    @GetMapping("/admin/allocation/agents/{agentId}/capacity")
    public ResponseEntity<String> getOverride(@PathVariable long agentId,
                                              @RequestAttribute(PRINCIPAL) AllocationPrincipal who,
                                              @RequestParam(value = "inboxId", required = false) Long inboxId) {
        return guarded(guard.admin(who), null, () -> api.getOverride(who.tenantId(), agentId, inboxId));
    }

    @PutMapping("/admin/allocation/agents/{agentId}/capacity")
    public ResponseEntity<String> putOverride(@PathVariable long agentId,
                                              @RequestAttribute(PRINCIPAL) AllocationPrincipal who,
                                              @RequestParam(value = "inboxId", required = false) Long inboxId,
                                              @RequestBody OverrideRequest body) {
        return guarded(guard.admin(who), null,
                () -> api.putOverride(who.tenantId(), agentId, inboxId, body, who.actorId()));
    }

    @DeleteMapping("/admin/allocation/agents/{agentId}/capacity")
    public ResponseEntity<String> deleteOverride(@PathVariable long agentId,
                                                 @RequestAttribute(PRINCIPAL) AllocationPrincipal who,
                                                 @RequestParam(value = "inboxId", required = false) Long inboxId) {
        return guarded(guard.admin(who), null,
                () -> api.deleteOverride(who.tenantId(), agentId, inboxId, who.actorId()));
    }

    /** API-4: current state plus the last 20 assignment episodes. */
    @GetMapping("/conversations/{conversationId}/assignment")
    public ResponseEntity<String> status(@PathVariable long conversationId,
                                         @RequestAttribute(PRINCIPAL) AllocationPrincipal who) {
        return guarded(guard.status(who, conversationId), null, () -> api.status(who.tenantId(), conversationId));
    }

    /** API-5: who would be chosen and why others are not; changes nothing. Supervisors and above, tightly rate limited. */
    @GetMapping("/conversations/{conversationId}/assignment/candidates")
    public ResponseEntity<String> candidates(@PathVariable long conversationId,
                                             @RequestAttribute(PRINCIPAL) AllocationPrincipal who) {
        return guarded(first(guard.preview(who), () -> guard.limitPreview(who)), null,
                () -> api.candidates(who.tenantId(), conversationId));
    }

    /** API-6: effective capacity and utilisation of one agent per inbox. */
    @GetMapping("/agents/{agentId}/allocation-capacity")
    public ResponseEntity<String> agentCapacity(@PathVariable long agentId,
                                                @RequestAttribute(PRINCIPAL) AllocationPrincipal who) {
        return guarded(guard.capacity(who, agentId), null, () -> api.agentCapacity(who.tenantId(), agentId));
    }
}
