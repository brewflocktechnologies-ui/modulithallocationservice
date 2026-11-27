package com.javatechie.modulithallocationservice.chatallocation.application;

import org.springframework.boot.context.properties.ConfigurationProperties;

import java.time.Duration;
import java.util.Set;

/**
 * Spec keys, bound as {@code allocation.*}: {@code allocation.default.max-active-chats},
 * {@code allocation.presence.max-age}, {@code allocation.max-candidate-attempts},
 * {@code allocation.strategy}, {@code allocation.strategies.enabled}, {@code allocation.db.*},
 * {@code allocation.idempotency.*}. The reconciliation schedule
 * ({@code allocation.reconcile.*}) is read directly by its annotations.
 * Nothing is hardcoded in the engine (CAP-1).
 */
@ConfigurationProperties(prefix = "allocation")
public class AllocationProperties {

    private final Default defaultSettings = new Default();
    private final Presence presence = new Presence();
    private final Db db = new Db();
    private final Strategies strategies = new Strategies();
    private final Idempotency idempotency = new Idempotency();
    private final Queue queue = new Queue();
    private final Scheduling scheduling = new Scheduling();
    private final Engine engine = new Engine();
    private final AgentCapacity agentCapacity = new AgentCapacity();
    private final Security security = new Security();
    private final RateLimit rateLimit = new RateLimit();
    private int maxCandidateAttempts = 3;
    private String strategy = "BALANCED";

    /** Bound from {@code allocation.default.*}; the Java keyword prevents a field of that name. */
    public Default getDefault() {
        return defaultSettings;
    }

    public Presence getPresence() {
        return presence;
    }

    public Db getDb() {
        return db;
    }

    public Strategies getStrategies() {
        return strategies;
    }

    public Idempotency getIdempotency() {
        return idempotency;
    }

    public Queue getQueue() {
        return queue;
    }

    public Security getSecurity() {
        return security;
    }

    public RateLimit getRateLimit() {
        return rateLimit;
    }

    public Scheduling getScheduling() {
        return scheduling;
    }

    public Engine getEngine() {
        return engine;
    }

    public AgentCapacity getAgentCapacity() {
        return agentCapacity;
    }

    public int getMaxCandidateAttempts() {
        return maxCandidateAttempts;
    }

    public void setMaxCandidateAttempts(int maxCandidateAttempts) {
        this.maxCandidateAttempts = maxCandidateAttempts;
    }

    public String getStrategy() {
        return strategy;
    }

    public void setStrategy(String strategy) {
        this.strategy = strategy;
    }

    public static class Default {
        private int maxActiveChats = 3;

        public int getMaxActiveChats() {
            return maxActiveChats;
        }

        public void setMaxActiveChats(int maxActiveChats) {
            this.maxActiveChats = maxActiveChats;
        }
    }

    public static class Presence {
        private Duration maxAge = Duration.ofSeconds(60);

        public Duration getMaxAge() {
            return maxAge;
        }

        public void setMaxAge(Duration maxAge) {
            this.maxAge = maxAge;
        }
    }

    public static class Db {
        private int maxRetries = 3;
        private Duration lockTimeout = Duration.ofSeconds(2);

        public int getMaxRetries() {
            return maxRetries;
        }

        public void setMaxRetries(int maxRetries) {
            this.maxRetries = maxRetries;
        }

        public Duration getLockTimeout() {
            return lockTimeout;
        }

        public void setLockTimeout(Duration lockTimeout) {
            this.lockTimeout = lockTimeout;
        }
    }

    /** FR-9: only these strategy ids may be selected by a policy; anything else falls back to BALANCED. */
    public static class Strategies {
        private Set<String> enabled = Set.of("BALANCED", "ROUND_ROBIN", "LEAST_LOADED", "SKILL_BASED", "WEIGHTED_ROUND_ROBIN");

        public Set<String> getEnabled() {
            return enabled;
        }

        public void setEnabled(Set<String> enabled) {
            this.enabled = enabled;
        }
    }

    /**
     * Spec section 12 system flags. These are the defaults; a row in {@code allocation_system_flag} overrides each
     * of them without a restart (kill switch, system mode, tenant allowlist). {@code cacheTtl} bounds how long any
     * instance may keep using an old value (FLAG-5). {@code tenantAllowlist} empty means no restriction.
     */
    public static class Engine {
        private boolean enabled = true;
        private String mode = "NEW";
        private Set<Long> tenantAllowlist = Set.of();
        private Duration cacheTtl = Duration.ofSeconds(30);

        public boolean isEnabled() {
            return enabled;
        }

        public void setEnabled(boolean enabled) {
            this.enabled = enabled;
        }

        public String getMode() {
            return mode;
        }

        public void setMode(String mode) {
            this.mode = mode;
        }

        public Set<Long> getTenantAllowlist() {
            return tenantAllowlist;
        }

        public void setTenantAllowlist(Set<Long> tenantAllowlist) {
            this.tenantAllowlist = tenantAllowlist;
        }

        public Duration getCacheTtl() {
            return cacheTtl;
        }

        public void setCacheTtl(Duration cacheTtl) {
            this.cacheTtl = cacheTtl;
        }
    }

    /** {@code allocation.agent-capacity.enabled=false} ignores per-agent overrides (CAP-2 steps 1 and 2). */
    public static class AgentCapacity {
        private boolean enabled = true;

        public boolean isEnabled() {
            return enabled;
        }

        public void setEnabled(boolean enabled) {
            this.enabled = enabled;
        }
    }

    /**
     * Master switch for this module's background jobs (counter reconciliation, idempotency purge, queue polling).
     * Each job checks it itself, because other libraries may switch Spring's scheduling on independently.
     */
    public static class Scheduling {
        private boolean enabled = true;

        public boolean isEnabled() {
            return enabled;
        }

        public void setEnabled(boolean enabled) {
            this.enabled = enabled;
        }
    }

    /**
     * Spec section 8. {@code enabled} is the system default; an inbox or tenant policy row can override it.
     * {@code dispatcherEnabled=false} stops both the polling and the wake-up on released capacity (tests, or an
     * instance that should not drain the queue).
     */
    public static class Queue {
        private boolean enabled = true;
        private boolean dispatcherEnabled = true;
        private int batchSize = 20;
        private int maxAttempts = 20;
        private long maxDepth = 10_000;
        private Duration claimTimeout = Duration.ofSeconds(60);
        private Duration depthCacheTtl = Duration.ofSeconds(1);
        private Duration sweepInterval = Duration.ofSeconds(30);

        /** The place in line is counted exactly up to this many; beyond it the API says so instead of counting on. */
        private int positionCap = 1000;
        /** What the queue is ordered by within a priority: EARLIEST_CREATED (conversation start) or LONGEST_WAITING (customer's last message). */
        private QueueOrder order = QueueOrder.EARLIEST_CREATED;
        /** Priority given to a reopened conversation so that it re-enters at the head of its queue (Q3). */
        private int reopenPriority = 100;
        /** How long a reopened conversation waits for its previous agent before anyone may take it (Q3). */
        private Duration preferredWait = Duration.ofSeconds(30);

        public boolean isEnabled() {
            return enabled;
        }

        public void setEnabled(boolean enabled) {
            this.enabled = enabled;
        }

        public boolean isDispatcherEnabled() {
            return dispatcherEnabled;
        }

        public void setDispatcherEnabled(boolean dispatcherEnabled) {
            this.dispatcherEnabled = dispatcherEnabled;
        }

        public int getBatchSize() {
            return batchSize;
        }

        public void setBatchSize(int batchSize) {
            this.batchSize = batchSize;
        }

        public int getMaxAttempts() {
            return maxAttempts;
        }

        public void setMaxAttempts(int maxAttempts) {
            this.maxAttempts = maxAttempts;
        }

        public long getMaxDepth() {
            return maxDepth;
        }

        public void setMaxDepth(long maxDepth) {
            this.maxDepth = maxDepth;
        }

        public Duration getClaimTimeout() {
            return claimTimeout;
        }

        /**
         * How often waiting conversations that were closed in the meantime are cancelled. The sweep has to look at every
         * waiting row, so it runs on this interval rather than on every 2 second poll. A closed conversation is also
         * cancelled the moment the dispatcher reaches it, so a longer interval only delays the tidying.
         */
        public int getPositionCap() {
            return positionCap;
        }

        public void setPositionCap(int positionCap) {
            this.positionCap = positionCap;
        }

        public QueueOrder getOrder() {
            return order;
        }

        public void setOrder(QueueOrder order) {
            this.order = order;
        }

        public int getReopenPriority() {
            return reopenPriority;
        }

        public void setReopenPriority(int reopenPriority) {
            this.reopenPriority = reopenPriority;
        }

        public Duration getPreferredWait() {
            return preferredWait;
        }

        public void setPreferredWait(Duration preferredWait) {
            this.preferredWait = preferredWait;
        }

        public Duration getSweepInterval() {
            return sweepInterval;
        }

        public void setSweepInterval(Duration sweepInterval) {
            this.sweepInterval = sweepInterval;
        }

        /**
         * How long a tenant's queue depth is remembered before it is counted again. The cap (FR-16) is a safety valve, so
         * a one second old figure is fine; enqueues on this instance are added at once, so only other instances can overshoot.
         */
        public Duration getDepthCacheTtl() {
            return depthCacheTtl;
        }

        public void setDepthCacheTtl(Duration depthCacheTtl) {
            this.depthCacheTtl = depthCacheTtl;
        }

        public void setClaimTimeout(Duration claimTimeout) {
            this.claimTimeout = claimTimeout;
        }
    }

    /** FR-18: how long a stored response is replayable, and when an unfinished record counts as abandoned. */
    public static class Idempotency {
        private Duration ttl = Duration.ofHours(24);
        private Duration inProgressTimeout = Duration.ofSeconds(30);

        public Duration getTtl() {
            return ttl;
        }

        public void setTtl(Duration ttl) {
            this.ttl = ttl;
        }

        public Duration getInProgressTimeout() {
            return inProgressTimeout;
        }

        public void setInProgressTimeout(Duration inProgressTimeout) {
            this.inProgressTimeout = inProgressTimeout;
        }
    }

    /** Ordering of conversations of equal priority in the queue. */
    public enum QueueOrder {
        EARLIEST_CREATED,
        LONGEST_WAITING
    }

    /**
     * SEC-1 and SEC-2: where the caller's tenant and role come from. HEADER is the development stand-in (the headers
     * X-Tenant-Id, X-Role, X-Agent-Id and X-Actor-Id are trusted as given, so only use it on a trusted network); JWT
     * requires a bearer token signed with HMAC-SHA256 whose claims name the tenant, role and agent.
     */
    public static class Security {
        private Mode mode = Mode.HEADER;
        /** Shared secret for HS256 tokens, at least 32 bytes; required when the mode is JWT. */
        private String jwtSecret = "";
        /** Expected {@code iss} claim; empty accepts any issuer. */
        private String jwtIssuer = "";
        /** Role given to a header-mode request that sends no X-Role (the pre-security behaviour: everything allowed). */
        private String defaultRole = "TENANT_ADMIN";

        public Mode getMode() {
            return mode;
        }

        public void setMode(Mode mode) {
            this.mode = mode;
        }

        public String getJwtSecret() {
            return jwtSecret;
        }

        public void setJwtSecret(String jwtSecret) {
            this.jwtSecret = jwtSecret;
        }

        public String getJwtIssuer() {
            return jwtIssuer;
        }

        public void setJwtIssuer(String jwtIssuer) {
            this.jwtIssuer = jwtIssuer;
        }

        public String getDefaultRole() {
            return defaultRole;
        }

        public void setDefaultRole(String defaultRole) {
            this.defaultRole = defaultRole;
        }

        public enum Mode {
            HEADER,
            JWT
        }
    }

    /**
     * SEC-4: requests per second per tenant, per application instance (token bucket). A cluster of N instances behind a
     * load balancer therefore admits up to N times the figure; put a gateway limit in front for an exact cluster-wide cap.
     */
    public static class RateLimit {
        private boolean enabled = true;
        private double allocatePerSecond = 50;
        private double previewPerSecond = 5;

        public boolean isEnabled() {
            return enabled;
        }

        public void setEnabled(boolean enabled) {
            this.enabled = enabled;
        }

        public double getAllocatePerSecond() {
            return allocatePerSecond;
        }

        public void setAllocatePerSecond(double allocatePerSecond) {
            this.allocatePerSecond = allocatePerSecond;
        }

        public double getPreviewPerSecond() {
            return previewPerSecond;
        }

        public void setPreviewPerSecond(double previewPerSecond) {
            this.previewPerSecond = previewPerSecond;
        }
    }
}
