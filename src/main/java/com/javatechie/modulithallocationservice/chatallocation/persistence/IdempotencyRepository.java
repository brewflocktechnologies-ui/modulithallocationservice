package com.javatechie.modulithallocationservice.chatallocation.persistence;

import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;

import java.time.Duration;
import java.util.Optional;

/** Storage for FR-18. The composite primary key (tenant, key, operation) is the uniqueness guarantee. */
@Repository
public class IdempotencyRepository {

    /**
     * @param abandoned IN_PROGRESS for longer than the crash-marker timeout, decided by the database clock
     */
    public record StoredResponse(String requestHash, String status, Integer responseStatus, String responseBody,
                         boolean abandoned) {

        public boolean isCompleted() {
            return "COMPLETED".equals(status);
        }
    }

    private final JdbcClient jdbc;

    public IdempotencyRepository(JdbcClient jdbc) {
        this.jdbc = jdbc;
    }

    /**
     * Claims the key. True when this call inserted the record, or replaced one that had already expired;
     * false when a live record exists, in which case the caller decides from {@link #find}.
     */
    public boolean tryBegin(long tenantId, String key, String operation, String requestHash, Duration ttl) {
        return jdbc.sql("""
                        INSERT INTO allocation_idempotency
                            (tenant_id, idempotency_key, operation, request_hash, status, expires_at)
                        VALUES (:tenantId, :key, :operation, :hash, 'IN_PROGRESS', now() + make_interval(secs => :ttl))
                        ON CONFLICT (tenant_id, idempotency_key, operation) DO UPDATE
                           SET request_hash = EXCLUDED.request_hash, status = 'IN_PROGRESS',
                               response_status = NULL, response_body = NULL,
                               created_at = now(), expires_at = EXCLUDED.expires_at
                         WHERE allocation_idempotency.expires_at < now()
                        """)
                .param("tenantId", tenantId)
                .param("key", key)
                .param("operation", operation)
                .param("hash", requestHash)
                .param("ttl", ttl.toSeconds())
                .update() == 1;
    }

    public Optional<StoredResponse> find(long tenantId, String key, String operation, Duration inProgressTimeout) {
        return jdbc.sql("""
                        SELECT request_hash, status, response_status, response_body,
                               (status = 'IN_PROGRESS' AND created_at < now() - make_interval(secs => :timeout)) AS abandoned
                          FROM allocation_idempotency
                         WHERE tenant_id = :tenantId AND idempotency_key = :key AND operation = :operation
                        """)
                .param("timeout", inProgressTimeout.toSeconds())
                .param("tenantId", tenantId)
                .param("key", key)
                .param("operation", operation)
                .query((rs, n) -> new StoredResponse(
                        rs.getString("request_hash").trim(),
                        rs.getString("status"),
                        (Integer) rs.getObject("response_status"),
                        rs.getString("response_body"),
                        rs.getBoolean("abandoned")))
                .optional();
    }

    /**
     * Compare-and-set takeover of an abandoned record, so two retries cannot both resume it. The first
     * caller wins and the record's clock restarts.
     */
    public boolean takeOver(long tenantId, String key, String operation, String requestHash,
                            Duration inProgressTimeout) {
        return jdbc.sql("""
                        UPDATE allocation_idempotency SET created_at = now()
                         WHERE tenant_id = :tenantId AND idempotency_key = :key AND operation = :operation
                           AND request_hash = :hash AND status = 'IN_PROGRESS'
                           AND created_at < now() - make_interval(secs => :timeout)
                        """)
                .param("tenantId", tenantId)
                .param("key", key)
                .param("operation", operation)
                .param("hash", requestHash)
                .param("timeout", inProgressTimeout.toSeconds())
                .update() == 1;
    }

    public void complete(long tenantId, String key, String operation, int responseStatus, String responseBody) {
        jdbc.sql("""
                        UPDATE allocation_idempotency
                           SET status = 'COMPLETED', response_status = :responseStatus, response_body = :body
                         WHERE tenant_id = :tenantId AND idempotency_key = :key AND operation = :operation
                        """)
                .param("responseStatus", responseStatus)
                .param("body", responseBody)
                .param("tenantId", tenantId)
                .param("key", key)
                .param("operation", operation)
                .update();
    }

    public int purgeExpired() {
        return jdbc.sql("DELETE FROM allocation_idempotency WHERE expires_at < now()").update();
    }
}
