package com.javatechie.modulithallocationservice.chatallocation.api;

import com.javatechie.modulithallocationservice.chatallocation.api.SetupRequests.AgentRequest;
import com.javatechie.modulithallocationservice.chatallocation.api.SetupRequests.AgentSkillsRequest;
import com.javatechie.modulithallocationservice.chatallocation.api.SetupRequests.ConversationRequest;
import com.javatechie.modulithallocationservice.chatallocation.api.SetupRequests.ExclusionRequest;
import com.javatechie.modulithallocationservice.chatallocation.api.SetupRequests.InboxIdsRequest;
import com.javatechie.modulithallocationservice.chatallocation.api.SetupRequests.NameRequest;
import com.javatechie.modulithallocationservice.chatallocation.api.SetupRequests.PresenceRequest;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestAttribute;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.util.function.Supplier;

/**
 * Development setup API: creates the stand-in reference data the allocation engine consumes (tenants, inboxes, agents,
 * presence, skills, exclusions, conversations). The spec leaves the ownership of this data to an agent and conversation
 * module that does not exist yet; this controller replaces SQL scripts for testing. Switch it off with
 * {@code allocation.setup.enabled=false} once a real module owns the data.
 *
 * <p>Authenticated like the rest of {@code /api/v1}. Only a SYSTEM caller creates tenants (the X-Tenant-Id of that call
 * is ignored but must still be a number); tenant admins and the system change the tenant's data; supervisors may list it.
 */
@RestController
@RequestMapping("/api/v1/setup")
@ConditionalOnProperty(name = "allocation.setup.enabled", havingValue = "true", matchIfMissing = true)
public class SetupController {

    private static final String PRINCIPAL = PrincipalInterceptor.ATTRIBUTE;

    private final SetupApiService setup;
    private final AccessGuard guard;

    public SetupController(SetupApiService setup, AccessGuard guard) {
        this.setup = setup;
        this.guard = guard;
    }

    private static ResponseEntity<String> guarded(java.util.Optional<ApiResponse> refusal, Supplier<ApiResponse> work) {
        return ApiResponses.toEntity(refusal.orElseGet(work), null);
    }

    @PostMapping("/tenants")
    public ResponseEntity<String> createTenant(@RequestAttribute(PRINCIPAL) AllocationPrincipal who,
                                               @RequestBody(required = false) NameRequest body) {
        return guarded(guard.setupTenant(who), () -> setup.createTenant(body));
    }

    @PostMapping("/inboxes")
    public ResponseEntity<String> createInbox(@RequestAttribute(PRINCIPAL) AllocationPrincipal who,
                                              @RequestBody(required = false) NameRequest body) {
        return guarded(guard.setupWrite(who), () -> setup.createInbox(who.tenantId(), body));
    }

    @GetMapping("/inboxes")
    public ResponseEntity<String> listInboxes(@RequestAttribute(PRINCIPAL) AllocationPrincipal who) {
        return guarded(guard.setupRead(who), () -> setup.listInboxes(who.tenantId()));
    }

    @PostMapping("/skills")
    public ResponseEntity<String> createSkill(@RequestAttribute(PRINCIPAL) AllocationPrincipal who,
                                              @RequestBody(required = false) NameRequest body) {
        return guarded(guard.setupWrite(who), () -> setup.createSkill(who.tenantId(), body));
    }

    @GetMapping("/skills")
    public ResponseEntity<String> listSkills(@RequestAttribute(PRINCIPAL) AllocationPrincipal who) {
        return guarded(guard.setupRead(who), () -> setup.listSkills(who.tenantId()));
    }

    @PostMapping("/agents")
    public ResponseEntity<String> createAgent(@RequestAttribute(PRINCIPAL) AllocationPrincipal who,
                                              @RequestBody(required = false) AgentRequest body) {
        return guarded(guard.setupWrite(who), () -> setup.createAgent(who.tenantId(), body));
    }

    @GetMapping("/agents")
    public ResponseEntity<String> listAgents(@RequestAttribute(PRINCIPAL) AllocationPrincipal who) {
        return guarded(guard.setupRead(who), () -> setup.listAgents(who.tenantId()));
    }

    @PutMapping("/agents/{agentId}/inboxes")
    public ResponseEntity<String> setInboxes(@PathVariable long agentId,
                                             @RequestAttribute(PRINCIPAL) AllocationPrincipal who,
                                             @RequestBody(required = false) InboxIdsRequest body) {
        return guarded(guard.setupWrite(who), () -> setup.setMemberships(who.tenantId(), agentId, body));
    }

    /** The heartbeat: sets the presence and stamps the time, so the agent is not read as stale for a minute. */
    @PutMapping("/agents/{agentId}/presence")
    public ResponseEntity<String> setPresence(@PathVariable long agentId,
                                              @RequestAttribute(PRINCIPAL) AllocationPrincipal who,
                                              @RequestBody(required = false) PresenceRequest body) {
        return guarded(guard.setupWrite(who), () -> setup.setPresence(who.tenantId(), agentId, body));
    }

    @PutMapping("/agents/{agentId}/skills")
    public ResponseEntity<String> setSkills(@PathVariable long agentId,
                                            @RequestAttribute(PRINCIPAL) AllocationPrincipal who,
                                            @RequestBody(required = false) AgentSkillsRequest body) {
        return guarded(guard.setupWrite(who), () -> setup.setSkills(who.tenantId(), agentId, body));
    }

    @PutMapping("/inboxes/{inboxId}/exclusions/{agentId}")
    public ResponseEntity<String> addExclusion(@PathVariable long inboxId, @PathVariable long agentId,
                                               @RequestAttribute(PRINCIPAL) AllocationPrincipal who,
                                               @RequestBody(required = false) ExclusionRequest body) {
        return guarded(guard.setupWrite(who), () -> setup.addExclusion(who.tenantId(), inboxId, agentId, body));
    }

    @DeleteMapping("/inboxes/{inboxId}/exclusions/{agentId}")
    public ResponseEntity<String> removeExclusion(@PathVariable long inboxId, @PathVariable long agentId,
                                                  @RequestAttribute(PRINCIPAL) AllocationPrincipal who) {
        return guarded(guard.setupWrite(who), () -> setup.removeExclusion(who.tenantId(), inboxId, agentId));
    }

    @PostMapping("/conversations")
    public ResponseEntity<String> createConversation(@RequestAttribute(PRINCIPAL) AllocationPrincipal who,
                                                     @RequestBody(required = false) ConversationRequest body) {
        return guarded(guard.setupWrite(who), () -> setup.createConversation(who.tenantId(), body));
    }

    @GetMapping("/conversations")
    public ResponseEntity<String> listConversations(@RequestAttribute(PRINCIPAL) AllocationPrincipal who,
                                                    @RequestParam(value = "inboxId", required = false) Long inboxId,
                                                    @RequestParam(value = "status", required = false) String status,
                                                    @RequestParam(value = "limit", required = false) Integer limit) {
        return guarded(guard.setupRead(who), () -> setup.listConversations(who.tenantId(), inboxId, status, limit));
    }
}
