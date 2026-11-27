package com.javatechie.modulithallocationservice.chatallocation.application;

import com.javatechie.modulithallocationservice.chatallocation.domain.EngineMode;
import com.javatechie.modulithallocationservice.chatallocation.domain.FlagSnapshot;
import com.javatechie.modulithallocationservice.chatallocation.domain.ModeDecision;
import com.javatechie.modulithallocationservice.chatallocation.domain.ModeResolution;
import com.javatechie.modulithallocationservice.chatallocation.persistence.FlagRepository;
import com.javatechie.modulithallocationservice.chatallocation.persistence.FlagRepository.ScopedFlags;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import java.time.Clock;
import java.time.Instant;
import java.util.Arrays;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.stream.Collectors;

/**
 * Resolves the rollout mode of a request (FLAG-1) from flag inputs that are cached per (tenant, inbox) for
 * {@code allocation.engine.cache-ttl} (FLAG-5). A change made through the API clears the tenant's entries on this
 * instance at once; other instances pick it up within the TTL, which is also the bound for the kill switch (FLAG-6).
 */
@Component
public class FlagResolver {

    private record Key(long tenantId, long inboxId) {
    }

    private record Cached(FlagSnapshot snapshot, Instant expiresAt) {
    }

    private final FlagRepository repository;
    private final AllocationProperties properties;
    private final Clock clock;
    private final Map<Key, Cached> cache = new ConcurrentHashMap<>();
    private final java.util.concurrent.atomic.AtomicLong lastSeenVersion = new java.util.concurrent.atomic.AtomicLong(-1);
    /** The system-wide flags as this instance last read them; null until the first poll, which is only a baseline. */
    private volatile Map<String, String> lastSystemFlags;
    /** Counts the changes of the system-wide flags seen by this instance (FLAG-3: they can move a tenant to NEW). */
    private final java.util.concurrent.atomic.AtomicLong systemEpoch = new java.util.concurrent.atomic.AtomicLong();

    public FlagResolver(FlagRepository repository, AllocationProperties properties, Clock clock) {
        this.repository = repository;
        this.properties = properties;
        this.clock = clock;
    }

    public ModeDecision resolve(long tenantId, long inboxId, long conversationId) {
        return ModeResolution.resolve(snapshot(tenantId, inboxId), tenantId, conversationId);
    }

    /** Drops every cached flag on this instance. */
    public void invalidateAll() {
        cache.clear();
    }

    /**
     * FLAG-5 / FLAG-6: compares the configuration version in the database with the one this instance last saw and drops
     * its cache when it moved, so a change reaches every instance within {@code allocation.engine.version-poll-interval}
     * instead of within the cache TTL.
     *
     * @return true when the cache was dropped
     */
    public boolean refreshIfConfigChanged() {
        long current = repository.configVersion();
        long seen = lastSeenVersion.getAndSet(current);
        if (seen != current) {
            cache.clear();
            noteSystemFlags();
            return true;
        }
        return false;
    }

    /**
     * Compares the system-wide flags (kill switch, system mode, tenant allowlist) with the ones read last time. A change
     * counts as a new epoch: a tenant can move to NEW without any policy being written, so the cutover seeding of FLAG-3
     * has to run for it (see {@code ChatAllocationService.seedAfterSystemChange}). The first reading is only a baseline.
     */
    private void noteSystemFlags() {
        Map<String, String> now = Map.copyOf(repository.systemFlags());
        Map<String, String> before = lastSystemFlags;
        lastSystemFlags = now;
        if (before != null && !before.equals(now)) {
            systemEpoch.incrementAndGet();
        }
    }

    /** How many times the system-wide flags changed while this instance was running (0 until the first change). */
    public long systemEpoch() {
        return systemEpoch.get();
    }

    @Scheduled(fixedDelayString = "${allocation.engine.version-poll-interval:PT2S}",
            initialDelayString = "${allocation.engine.version-poll-interval:PT2S}")
    void pollConfigVersion() {
        if (properties.getScheduling().isEnabled()) {
            refreshIfConfigChanged();
        }
    }

    /** Drops this instance's cached flags for a tenant, after a flag was changed. */
    public void invalidateTenant(long tenantId) {
        cache.keySet().removeIf(key -> key.tenantId() == tenantId);
    }

    FlagSnapshot snapshot(long tenantId, long inboxId) {
        Key key = new Key(tenantId, inboxId);
        Instant now = clock.instant();
        Cached cached = cache.get(key);
        if (cached != null && now.isBefore(cached.expiresAt())) {
            return cached.snapshot();
        }
        FlagSnapshot loaded = load(tenantId, inboxId);
        cache.put(key, new Cached(loaded, now.plus(properties.getEngine().getCacheTtl())));
        return loaded;
    }

    private FlagSnapshot load(long tenantId, long inboxId) {
        Map<String, String> system = repository.systemFlags();
        AllocationProperties.Engine defaults = properties.getEngine();
        boolean enabled = system.containsKey("engine.enabled")
                ? Boolean.parseBoolean(system.get("engine.enabled"))
                : defaults.isEnabled();
        EngineMode systemMode = EngineMode.valueOf(system.getOrDefault("engine.mode", defaults.getMode()));
        Set<Long> allowlist = system.containsKey("engine.tenant-allowlist")
                ? parseIds(system.get("engine.tenant-allowlist"))
                : defaults.getTenantAllowlist();

        ScopedFlags tenant = repository.scoped(tenantId, "TENANT", tenantId).orElse(null);
        ScopedFlags inbox = repository.scoped(tenantId, "INBOX", inboxId).orElse(null);
        return new FlagSnapshot(
                enabled,
                systemMode,
                allowlist,
                tenant == null ? null : mode(tenant.engineMode()),
                tenant == null ? null : tenant.rolloutPercent(),
                inbox == null ? null : mode(inbox.engineMode()),
                inbox != null && Boolean.TRUE.equals(inbox.rolloutAllowlisted()),
                repository.anyInboxAllowlisted(tenantId));
    }

    private static EngineMode mode(String value) {
        return value == null ? null : EngineMode.valueOf(value);
    }

    private static Set<Long> parseIds(String csv) {
        return Arrays.stream(csv.split(","))
                .map(String::trim)
                .filter(id -> !id.isEmpty())
                .map(Long::parseLong)
                .collect(Collectors.toSet());
    }
}
