package com.javatechie.modulithallocationservice.chatallocation.persistence;

import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;

import java.util.HashMap;
import java.util.Map;
import java.util.Optional;

/** Reads the flag inputs stored in the database (spec section 12). */
@Repository
public class FlagRepository {

    /** Flags set on one tenant or inbox policy row; each field is null when not set there. */
    public record ScopedFlags(String engineMode, Integer rolloutPercent, Boolean rolloutAllowlisted) {
    }

    private final JdbcClient jdbc;

    public FlagRepository(JdbcClient jdbc) {
        this.jdbc = jdbc;
    }

    /** System-wide overrides keyed by flag key ("engine.enabled", "engine.mode", "engine.tenant-allowlist"). */
    public Map<String, String> systemFlags() {
        Map<String, String> flags = new HashMap<>();
        jdbc.sql("SELECT flag_key, flag_value FROM allocation_system_flag")
                .query((rs, n) -> Map.entry(rs.getString("flag_key"), rs.getString("flag_value")))
                .list()
                .forEach(entry -> flags.put(entry.getKey(), entry.getValue()));
        return flags;
    }

    /** The configuration version (V12): it moves whenever a policy, system flag or capacity override changes. */
    public long configVersion() {
        return jdbc.sql("SELECT version FROM allocation_config_version WHERE id = 1")
                .query(Long.class)
                .list().stream().mapToLong(Long::longValue).max().orElse(0);
    }

    public Optional<ScopedFlags> scoped(long tenantId, String scopeType, long scopeId) {
        return jdbc.sql("""
                        SELECT engine_mode, rollout_percent, rollout_allowlisted FROM allocation_policy
                         WHERE tenant_id = :tenantId AND scope_type = :scopeType AND scope_id = :scopeId
                        """)
                .param("tenantId", tenantId)
                .param("scopeType", scopeType)
                .param("scopeId", scopeId)
                .query((rs, n) -> new ScopedFlags(
                        rs.getString("engine_mode"),
                        (Integer) rs.getObject("rollout_percent"),
                        (Boolean) rs.getObject("rollout_allowlisted")))
                .optional();
    }

    /** True when the tenant has put at least one inbox on its rollout allowlist. */
    public boolean anyInboxAllowlisted(long tenantId) {
        return jdbc.sql("SELECT inbox.scope_id FROM allocation_policy inbox WHERE inbox.tenant_id = :tenantId "
                        + "AND inbox.scope_type = 'INBOX' AND inbox.rollout_allowlisted LIMIT 1")
                .param("tenantId", tenantId)
                .query(Long.class)
                .list()
                .size() > 0;
    }
}
