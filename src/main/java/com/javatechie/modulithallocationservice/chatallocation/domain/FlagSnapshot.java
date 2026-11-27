package com.javatechie.modulithallocationservice.chatallocation.domain;

import java.util.Set;

/**
 * Every flag input that applies to one (tenant, inbox), already merged from configuration and the database. Null
 * means "not set at that level".
 *
 * @param tenantAllowlist           tenants allowed to resolve to SHADOW or NEW; empty means no restriction
 * @param tenantRolloutPercent      share of conversations (0 to 100) routed to NEW; null or 0 means not in use
 * @param inboxAllowlisted          this inbox is on its tenant's rollout allowlist
 * @param tenantHasInboxAllowlist   the tenant has at least one allowlisted inbox, so rollout is limited to those
 */
public record FlagSnapshot(boolean engineEnabled,
                           EngineMode systemMode,
                           Set<Long> tenantAllowlist,
                           EngineMode tenantMode,
                           Integer tenantRolloutPercent,
                           EngineMode inboxMode,
                           boolean inboxAllowlisted,
                           boolean tenantHasInboxAllowlist) {
}
