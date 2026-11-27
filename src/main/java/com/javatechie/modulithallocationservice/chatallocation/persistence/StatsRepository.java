package com.javatechie.modulithallocationservice.chatallocation.persistence;

import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;

import java.util.List;

/** Read-only aggregates behind the gauges (spec section 15). They run at scrape time, never on the hot path. */
@Repository
public class StatsRepository {

    /** Shadow decisions of the last 24 hours where the engine and the manual assignee agreed. */
    public record ShadowCounts(long agreed, long total) {
    }

    private final JdbcClient jdbc;

    public StatsRepository(JdbcClient jdbc) {
        this.jdbc = jdbc;
    }

    /** Sum of every agent's counter; equals the number of ACTIVE assignments when nothing has drifted. */
    public long activeChats() {
        return jdbc.sql("SELECT coalesce(sum(active_chat_count), 0) FROM allocation_agent_state")
                .query(Long.class).list().stream().mapToLong(Long::longValue).sum();
    }

    /** Conversations waiting for capacity, across all tenants. */
    public long pendingQueueDepth() {
        return jdbc.sql("SELECT count(*) FROM allocation_queue WHERE status = 'PENDING'")
                .query(Long.class).list().stream().mapToLong(Long::longValue).sum();
    }

    public ShadowCounts shadowAgreement() {
        return jdbc.sql("""
                        SELECT count(*) FILTER (WHERE selected_agent_id IS NOT DISTINCT FROM legacy_agent_id) AS agreed,
                               count(*) AS total
                          FROM allocation_decision
                         WHERE mode = 'SHADOW' AND legacy_agent_id IS NOT NULL
                           AND created_at > now() - interval '24 hours'
                        """)
                .query((rs, n) -> new ShadowCounts(rs.getLong("agreed"), rs.getLong("total")))
                .list().get(0);
    }

    /** Tenant ids, oldest first, capped so a scrape stays cheap. */
    public List<Long> tenantIds(int limit) {
        return jdbc.sql("SELECT id FROM chat_tenant ORDER BY id LIMIT :limit")
                .param("limit", limit)
                .query(Long.class).list();
    }
}
