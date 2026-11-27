package com.javatechie.modulithallocationservice.chatallocation.persistence;

import com.javatechie.modulithallocationservice.chatallocation.QueueEntryView;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;

import java.time.Duration;
import java.util.Comparator;
import java.util.List;
import java.util.Optional;

/** SQL for allocation_queue (spec section 8). Queue rows are the last lock in the global order (INV-7). */
@Repository
public class QueueRepository {

    public record InboxKey(long tenantId, long inboxId) {
    }

    /** A queue row the sweep just cancelled. */
    public record Cancelled(long tenantId, long conversationId) {
    }

    private static final String COLUMNS =
            "id, tenant_id, inbox_id, conversation_id, priority, status, attempts, enqueued_at, order_key, "
                    + "preferred_agent_id, preferred_until";

    private static final RowMapper<QueueEntryView> MAPPER = (rs, n) -> new QueueEntryView(
            rs.getLong("id"),
            rs.getLong("tenant_id"),
            rs.getLong("inbox_id"),
            rs.getLong("conversation_id"),
            rs.getInt("priority"),
            rs.getString("status"),
            rs.getInt("attempts"),
            rs.getTimestamp("enqueued_at").toInstant(),
            rs.getTimestamp("order_key").toInstant(),
            (Long) rs.getObject("preferred_agent_id"),
            rs.getTimestamp("preferred_until") == null ? null : rs.getTimestamp("preferred_until").toInstant());

    private final JdbcClient jdbc;

    public QueueRepository(JdbcClient jdbc) {
        this.jdbc = jdbc;
    }

    /** The value of a one-row aggregate query (count). Summing the list avoids unboxing a nullable scalar. */
    private static long total(List<Long> rows) {
        return rows.stream().mapToLong(Long::longValue).sum();
    }

    // ------------------------------------------------------------------ enqueue side (inside the allocate transaction)

    public Optional<QueueEntryView> findLive(long tenantId, long conversationId) {
        return jdbc.sql("SELECT " + COLUMNS + " FROM allocation_queue WHERE tenant_id = :tenantId "
                        + "AND conversation_id = :conversationId AND status IN ('PENDING', 'CLAIMED')")
                .param("tenantId", tenantId)
                .param("conversationId", conversationId)
                .query(MAPPER)
                .optional();
    }

    /** The most recent row, live or not; used to report a dead-lettered (FAILED) conversation. */
    public Optional<QueueEntryView> findLatest(long tenantId, long conversationId) {
        return jdbc.sql("SELECT " + COLUMNS + " FROM allocation_queue WHERE tenant_id = :tenantId "
                        + "AND conversation_id = :conversationId ORDER BY id DESC LIMIT 1")
                .param("tenantId", tenantId)
                .param("conversationId", conversationId)
                .query(MAPPER)
                .optional();
    }

    public QueueEntryView insert(long tenantId, long inboxId, long conversationId, int priority,
                                 java.time.Instant orderKey) {
        return insert(tenantId, inboxId, conversationId, priority, orderKey, null, null);
    }

    /** A reopened conversation waits for its previous agent until {@code preferredUntil} (Q3). */
    public QueueEntryView insert(long tenantId, long inboxId, long conversationId, int priority,
                                 java.time.Instant orderKey, Long preferredAgentId, java.time.Instant preferredUntil) {
        return jdbc.sql("INSERT INTO allocation_queue (tenant_id, inbox_id, conversation_id, priority, order_key, status, "
                        + "preferred_agent_id, preferred_until) "
                        + "VALUES (:tenantId, :inboxId, :conversationId, :priority, :orderKey, 'PENDING', "
                        + ":preferredAgentId, :preferredUntil) "
                        + "RETURNING " + COLUMNS)
                .param("preferredAgentId", preferredAgentId)
                .param("preferredUntil", preferredUntil == null ? null : java.sql.Timestamp.from(preferredUntil))
                .param("tenantId", tenantId)
                .param("inboxId", inboxId)
                .param("conversationId", conversationId)
                .param("priority", priority)
                .param("orderKey", java.sql.Timestamp.from(orderKey))
                .query(MAPPER)
                .single();
    }

    /**
     * 1-based place in line: rows of the same inbox that the dispatcher will serve before this one, plus one. It is written as
     * separate range counts (higher priority; same priority and older; same priority, same age, lower id; rows being claimed)
     * so that each one is an index-only scan of the partial indexes. A single {@code status IN ('PENDING','CLAIMED')} condition
     * cannot use them, and the sequential scan it forced on every enqueue made filling a queue quadratic (found by the load test).
     */
    public int position(QueueEntryView entry) {
        return position(entry, Integer.MAX_VALUE);
    }

    /**
     * The same place in line, counted only up to {@code cap}: a queue of ten thousand waiting conversations must not make
     * every new arrival read ten thousand index entries (the load test measured 13 ms per count at 18,000 waiting). The
     * result is exact below the cap and equals the cap when the real place is the cap or further back.
     */
    public int position(QueueEntryView entry, int cap) {
        java.sql.Timestamp orderKey = java.sql.Timestamp.from(entry.orderKey());
        long place = total(jdbc.sql("""
                        SELECT (SELECT count(*) FROM (SELECT 1 FROM allocation_queue
                                 WHERE tenant_id = :tenantId AND inbox_id = :inboxId AND status = 'PENDING' AND priority > :priority
                                 LIMIT :cap) a)
                             + (SELECT count(*) FROM (SELECT 1 FROM allocation_queue
                                 WHERE tenant_id = :tenantId AND inbox_id = :inboxId AND status = 'PENDING'
                                   AND priority = :priority AND order_key < :orderKey LIMIT :cap) b)
                             + (SELECT count(*) FROM (SELECT 1 FROM allocation_queue
                                 WHERE tenant_id = :tenantId AND inbox_id = :inboxId AND status = 'PENDING'
                                   AND priority = :priority AND order_key = :orderKey AND id < :id LIMIT :cap) c)
                             + (SELECT count(*) FROM (SELECT 1 FROM allocation_queue
                                 WHERE tenant_id = :tenantId AND inbox_id = :inboxId AND status = 'CLAIMED' LIMIT :cap) d)
                             + 1
                        """)
                .param("cap", cap)
                .param("tenantId", entry.tenantId())
                .param("inboxId", entry.inboxId())
                .param("priority", entry.priority())
                .param("orderKey", orderKey)
                .param("id", entry.id())
                .query(Long.class)
                .list());
        return (int) Math.min(place, cap);
    }

    /** FR-16: live rows of one tenant (the cap applies per tenant, across its inboxes). Split by status to use the partial indexes. */
    public long liveDepth(long tenantId) {
        return total(jdbc.sql("""
                        SELECT (SELECT count(*) FROM allocation_queue WHERE tenant_id = :tenantId AND status = 'PENDING')
                             + (SELECT count(*) FROM allocation_queue WHERE tenant_id = :tenantId AND status = 'CLAIMED')
                        """)
                .param("tenantId", tenantId)
                .query(Long.class)
                .list());
    }

    // ------------------------------------------------------------------ dispatcher side

    /** Every inbox an agent belongs to: freeing the agent's capacity can unblock any of their queues (CAP-3). */
    public List<Long> inboxesOfAgent(long tenantId, long agentId) {
        return jdbc.sql("SELECT inbox_id FROM chat_agent_inbox WHERE tenant_id = :tenantId AND agent_id = :agentId")
                .param("tenantId", tenantId)
                .param("agentId", agentId)
                .query(Long.class)
                .list();
    }

    /**
     * Inboxes whose head row (the next one the dispatcher would serve) is due. Walks the distinct (tenant, inbox) pairs with a
     * loose index scan, so the cost follows the number of inboxes, not the number of waiting rows, and then looks at one row
     * per inbox. A head in backoff makes the whole inbox wait, which is exactly the rule of {@link #claimBatch}.
     */
    public List<InboxKey> inboxesWithDueWork(int limit) {
        return jdbc.sql("""
                        WITH RECURSIVE inboxes AS (
                            (SELECT tenant_id, inbox_id FROM allocation_queue WHERE status = 'PENDING'
                              ORDER BY tenant_id, inbox_id LIMIT 1)
                            UNION ALL
                            SELECT next.tenant_id, next.inbox_id
                              FROM inboxes i
                              CROSS JOIN LATERAL (SELECT tenant_id, inbox_id FROM allocation_queue
                                                   WHERE status = 'PENDING'
                                                     AND (tenant_id, inbox_id) > (i.tenant_id, i.inbox_id)
                                                   ORDER BY tenant_id, inbox_id LIMIT 1) next)
                        SELECT i.tenant_id, i.inbox_id FROM inboxes i
                         WHERE (SELECT h.next_attempt_at FROM allocation_queue h
                                 WHERE h.tenant_id = i.tenant_id AND h.inbox_id = i.inbox_id AND h.status = 'PENDING'
                                 ORDER BY h.priority DESC, h.order_key, h.id LIMIT 1) <= now()
                         LIMIT :limit
                        """)
                .param("limit", limit)
                .query((rs, n) -> new InboxKey(rs.getLong("tenant_id"), rs.getLong("inbox_id")))
                .list();
    }

    /**
     * Per-inbox mutex. Only one dispatcher at a time may claim from an inbox, which is what keeps strict FIFO
     * across several application instances. The inbox row is locked with FOR NO KEY UPDATE, which does not
     * conflict with the key-share locks that foreign-key checks take.
     */
    public boolean tryLockInbox(long tenantId, long inboxId) {
        return jdbc.sql("SELECT id FROM chat_inbox WHERE tenant_id = :tenantId AND id = :inboxId "
                        + "FOR NO KEY UPDATE SKIP LOCKED")
                .param("tenantId", tenantId)
                .param("inboxId", inboxId)
                .query(Long.class)
                .optional()
                .isPresent();
    }

    public boolean hasClaimed(long tenantId, long inboxId) {
        return total(jdbc.sql("SELECT count(*) FROM allocation_queue WHERE tenant_id = :tenantId "
                        + "AND inbox_id = :inboxId AND status = 'CLAIMED'")
                .param("tenantId", tenantId)
                .param("inboxId", inboxId)
                .query(Long.class)
                .list()) > 0;
    }

    /**
     * FR-14: claims up to {@code limit} rows in priority / FIFO order with FOR UPDATE SKIP LOCKED. The whole
     * inbox waits while its head row is in retry backoff, so a newer conversation can never jump ahead of an
     * older one that is merely waiting for its next attempt.
     */
    public List<QueueEntryView> claimBatch(long tenantId, long inboxId, int limit, String claimedBy) {
        return jdbc.sql("""
                        WITH head AS (
                            SELECT next_attempt_at FROM allocation_queue
                             WHERE tenant_id = :tenantId AND inbox_id = :inboxId AND status = 'PENDING'
                             ORDER BY priority DESC, order_key, id LIMIT 1),
                        picked AS (
                            SELECT id FROM allocation_queue
                             WHERE tenant_id = :tenantId AND inbox_id = :inboxId AND status = 'PENDING'
                               AND (SELECT next_attempt_at FROM head) <= now()
                             ORDER BY priority DESC, order_key, id
                             LIMIT :limit
                               FOR UPDATE SKIP LOCKED)
                        UPDATE allocation_queue q
                           SET status = 'CLAIMED', claimed_by = :claimedBy, claimed_at = now()
                          FROM picked
                         WHERE q.id = picked.id
                        RETURNING q.id, q.tenant_id, q.inbox_id, q.conversation_id, q.priority, q.status,
                                  q.attempts, q.enqueued_at, q.order_key, q.preferred_agent_id, q.preferred_until
                        """)
                .param("tenantId", tenantId)
                .param("inboxId", inboxId)
                .param("limit", limit)
                .param("claimedBy", claimedBy)
                .query(MAPPER)
                .list()
                .stream()
                // RETURNING does not preserve the CTE's order, so restore the service order explicitly
                .sorted(Comparator.comparingInt(QueueEntryView::priority).reversed()
                        .thenComparing(QueueEntryView::orderKey)
                        .thenComparingLong(QueueEntryView::id))
                .toList();
    }

    /** A capacity-freed signal makes waiting rows due immediately instead of waiting out their backoff. */
    public int makeDue(long tenantId, long inboxId) {
        return jdbc.sql("UPDATE allocation_queue SET next_attempt_at = now() WHERE tenant_id = :tenantId "
                        + "AND inbox_id = :inboxId AND status = 'PENDING' AND next_attempt_at > now()")
                .param("tenantId", tenantId)
                .param("inboxId", inboxId)
                .update();
    }

    public void markAssigned(long id) {
        finish(id, "ASSIGNED");
    }

    public void markCancelled(long id) {
        finish(id, "CANCELLED");
    }

    private void finish(long id, String status) {
        jdbc.sql("UPDATE allocation_queue SET status = :status, claimed_by = NULL, claimed_at = NULL WHERE id = :id")
                .param("status", status)
                .param("id", id)
                .update();
    }

    /**
     * FR-15: a claim that ends without an assignment counts as an attempt. The row goes back to PENDING with
     * exponential backoff, or to FAILED once {@code maxAttempts} is reached.
     *
     * @return the new status, PENDING or FAILED
     */
    public String recordFailedAttempt(long id, int maxAttempts, long backoffSeconds) {
        return jdbc.sql("""
                        UPDATE allocation_queue
                           SET attempts = attempts + 1,
                               status = CASE WHEN attempts + 1 >= :maxAttempts THEN 'FAILED' ELSE 'PENDING' END,
                               next_attempt_at = now() + make_interval(secs => :backoff),
                               claimed_by = NULL, claimed_at = NULL
                         WHERE id = :id
                        RETURNING status
                        """)
                .param("maxAttempts", maxAttempts)
                .param("backoff", backoffSeconds)
                .param("id", id)
                .query(String.class)
                .single();
    }

    /** Rows claimed but not tried (an earlier row in the batch failed) go back untouched. */
    public int releaseClaims(List<Long> ids) {
        if (ids.isEmpty()) {
            return 0;
        }
        return jdbc.sql("UPDATE allocation_queue SET status = 'PENDING', claimed_by = NULL, claimed_at = NULL "
                        + "WHERE id IN (:ids) AND status = 'CLAIMED'")
                .param("ids", ids)
                .update();
    }

    /** DUR-3: claims older than the timeout belong to a dispatcher that died. */
    public int reclaimStale(Duration claimTimeout) {
        return jdbc.sql("UPDATE allocation_queue SET status = 'PENDING', claimed_by = NULL, claimed_at = NULL "
                        + "WHERE status = 'CLAIMED' AND claimed_at < now() - make_interval(secs => :timeout)")
                .param("timeout", claimTimeout.toSeconds())
                .update();
    }

    /** FR-15: a waiting conversation that no longer consumes capacity (closed, resolved, ...) is cancelled. */
    public List<Cancelled> cancelObsolete() {
        return jdbc.sql("""
                        UPDATE allocation_queue q SET status = 'CANCELLED'
                          FROM chat_conversation c
                         WHERE q.status = 'PENDING' AND c.tenant_id = q.tenant_id AND c.id = q.conversation_id
                           AND c.status NOT IN ('OPEN', 'PENDING', 'IN_PROGRESS')
                        RETURNING q.tenant_id, q.conversation_id
                        """)
                .query((rs, n) -> new Cancelled(rs.getLong("tenant_id"), rs.getLong("conversation_id")))
                .list();
    }

    /** API-7: dead-lettered rows become PENDING again with their attempts reset; returns their conversation ids. */
    public List<Long> retryFailed(long tenantId, Long inboxId) {
        return jdbc.sql("""
                        UPDATE allocation_queue
                           SET status = 'PENDING', attempts = 0, next_attempt_at = now(),
                               claimed_by = NULL, claimed_at = NULL
                         WHERE tenant_id = :tenantId AND status = 'FAILED'
                           AND (CAST(:inboxId AS BIGINT) IS NULL OR inbox_id = CAST(:inboxId AS BIGINT))
                        RETURNING conversation_id
                        """)
                .param("tenantId", tenantId)
                .param("inboxId", inboxId)
                .query(Long.class)
                .list();
    }
}
