package com.javatechie.modulithallocationservice.chatallocation.persistence;

import org.springframework.dao.DataAccessException;
import org.springframework.jdbc.UncategorizedSQLException;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.jdbc.datasource.DataSourceUtils;
import org.springframework.jdbc.support.SQLErrorCodeSQLExceptionTranslator;
import org.springframework.jdbc.support.SQLExceptionTranslator;
import org.springframework.stereotype.Repository;

import javax.sql.DataSource;
import java.sql.Connection;
import java.sql.SQLException;
import java.sql.Savepoint;

/** The hot row: one active-chat counter per agent (INV-1, INV-5). */
@Repository
public class AgentStateRepository {

    private final JdbcClient jdbc;
    private final DataSource dataSource;
    private final SQLExceptionTranslator translator;

    public AgentStateRepository(JdbcClient jdbc, DataSource dataSource) {
        this.jdbc = jdbc;
        this.dataSource = dataSource;
        this.translator = new SQLErrorCodeSQLExceptionTranslator(dataSource);
    }

    /**
     * INV-1: a single conditional UPDATE decides whether a slot exists. Zero rows means the agent is full (or lost a
     * race) and nothing was written.
     *
     * <p>Caveat that the allocation loop has to respect: when the UPDATE had to wait for a concurrent update of the row and
     * its condition then no longer held, PostgreSQL has already locked the newest version of the row and keeps that lock
     * until the end of the transaction. A failed attempt can therefore still hold a row, so a caller that goes on to try
     * another agent must undo the attempt first ({@link #markAttempt()} and {@link #abandonAttempt(Savepoint)}), or it would
     * hold one counter row while asking for another in the ranking order and not in ascending agent id (INV-7).
     */
    public boolean reserve(long tenantId, long agentId, int effectiveCapacity) {
        // The state row is created lazily; ON CONFLICT DO NOTHING takes no lock on an existing row.
        jdbc.sql("INSERT INTO allocation_agent_state (tenant_id, agent_id) VALUES (:tenantId, :agentId) "
                        + "ON CONFLICT DO NOTHING")
                .param("tenantId", tenantId)
                .param("agentId", agentId)
                .update();
        return jdbc.sql("UPDATE allocation_agent_state "
                        + "SET active_chat_count = active_chat_count + 1, last_assigned_at = now(), "
                        + "version = version + 1 "
                        + "WHERE tenant_id = :tenantId AND agent_id = :agentId "
                        + "AND active_chat_count < :capacity")
                .param("tenantId", tenantId)
                .param("agentId", agentId)
                .param("capacity", effectiveCapacity)
                .update() == 1;
    }

    /**
     * Marks the point in the current transaction before a reservation attempt, so that a failed attempt can be undone
     * with {@link #abandonAttempt(Savepoint)} and release any row it kept locked (see {@link #reserve}).
     */
    public Savepoint markAttempt() {
        Connection connection = DataSourceUtils.getConnection(dataSource);
        try {
            return connection.setSavepoint();
        } catch (SQLException e) {
            throw translated("mark a reservation attempt", e);
        } finally {
            DataSourceUtils.releaseConnection(connection, dataSource);
        }
    }

    /** Undoes everything since {@code mark}: a failed attempt keeps no lock on the counter row it touched. */
    public void abandonAttempt(Savepoint mark) {
        Connection connection = DataSourceUtils.getConnection(dataSource);
        try {
            connection.rollback(mark);
        } catch (SQLException e) {
            throw translated("abandon a reservation attempt", e);
        } finally {
            DataSourceUtils.releaseConnection(connection, dataSource);
        }
    }

    private DataAccessException translated(String task, SQLException e) {
        DataAccessException translated = translator.translate(task, null, e);
        return translated != null ? translated : new UncategorizedSQLException(task, null, e);
    }

    /** Called only after releaseActive matched a row (INV-5). GREATEST keeps the CHECK satisfied. */
    public void decrement(long tenantId, long agentId) {
        jdbc.sql("UPDATE allocation_agent_state "
                        + "SET active_chat_count = GREATEST(active_chat_count - 1, 0), version = version + 1 "
                        + "WHERE tenant_id = :tenantId AND agent_id = :agentId")
                .param("tenantId", tenantId)
                .param("agentId", agentId)
                .update();
    }
}
