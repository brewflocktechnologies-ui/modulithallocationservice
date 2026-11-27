package com.javatechie.modulithallocationservice.chatallocation;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.context.annotation.Import;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.jdbc.core.simple.JdbcClient;

import javax.sql.DataSource;
import java.sql.Connection;
import java.sql.Statement;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * FLAG-5 and SEC-5: every flag change is audited, including the system-wide flags that are only ever changed by SQL, and
 * every row says what kind of actor made it.
 */
@Import(ChatFixture.class)
class FlagAuditTests extends PostgresIntegrationTest {

    @Autowired
    JdbcClient jdbc;
    @Autowired
    ChatFixture fx;
    @Autowired
    AllocationAdminService admin;
    @Autowired
    DataSource dataSource;

    @AfterEach
    void cleanUp() {
        fx.clearSystemFlags();
    }

    private long lastAuditId() {
        return jdbc.sql("SELECT coalesce(max(id), 0) FROM allocation_flag_audit").query(Long.class).single();
    }

    /** The system audit rows written after {@code after}, as "key old>new actorType". */
    private List<String> systemAudit(long after) {
        return jdbc.sql("""
                        SELECT flag_key || ' ' || coalesce(old_value, '-') || '>' || coalesce(new_value, '-') || ' ' || actor_type
                          FROM allocation_flag_audit
                         WHERE scope_type = 'SYSTEM' AND tenant_id IS NULL AND id > :after
                         ORDER BY id
                        """)
                .param("after", after).query(String.class).list();
    }

    @Test
    void aChangeOfASystemFlagBySqlLeavesAnAuditRowForEveryStep() {
        long before = lastAuditId();

        fx.setSystemFlag("engine.mode", "SHADOW");          // insert
        fx.setSystemFlag("engine.mode", "NEW");             // update
        fx.setSystemFlag("engine.mode", "NEW");             // the same value again: nothing changed, nothing recorded
        fx.setSystemFlag("engine.enabled", "false");
        fx.clearSystemFlags();                              // delete of both rows

        List<String> rows = systemAudit(before);
        assertThat(rows).hasSize(5);
        assertThat(rows.subList(0, 3)).containsExactly(
                "engine.mode ->SHADOW SQL",
                "engine.mode SHADOW>NEW SQL",
                "engine.enabled ->false SQL");
        assertThat(rows.subList(3, 5)).containsExactlyInAnyOrder("engine.mode NEW>- SQL", "engine.enabled false>- SQL");
    }

    @Test
    void theOperatorIsTheSessionUserOrTheNameSetBeforeTheChange() throws Exception {
        long before = lastAuditId();
        String sessionUser = jdbc.sql("SELECT session_user").query(String.class).single();
        fx.setSystemFlag("engine.tenant-allowlist", "1");

        try (Connection connection = dataSource.getConnection(); Statement statement = connection.createStatement()) {
            statement.execute("SET allocation.actor = 'alice'");
            statement.execute("UPDATE allocation_system_flag SET flag_value = '1,2' WHERE flag_key = 'engine.tenant-allowlist'");
            statement.execute("RESET allocation.actor");
        }

        List<String> actors = jdbc.sql("SELECT actor_id FROM allocation_flag_audit WHERE scope_type = 'SYSTEM' AND id > :after ORDER BY id")
                .param("after", before).query(String.class).list();
        assertThat(actors).containsExactly(sessionUser, "alice");
    }

    @Test
    void aChangeThroughTheApiIsAuditedAsAnApiActorWithTheCaller() {
        long tenant = fx.tenant();
        long before = lastAuditId();

        admin.putPolicy(tenant, "TENANT", tenant,
                new PolicyView("TENANT", tenant, "ROUND_ROBIN", null, null, null, null, null, null, 0), "carol");

        assertThat(jdbc.sql("SELECT actor_type || ':' || actor_id FROM allocation_flag_audit WHERE tenant_id = :t AND id > :after")
                .param("t", tenant).param("after", before).query(String.class).list())
                .containsExactly("API:carol");
    }

    @Test
    void systemRowsBelongToNoTenantAndAreAppendOnly() {
        long tenant = fx.tenant();
        fx.setSystemFlag("engine.mode", "SHADOW");

        assertThat(jdbc.sql("SELECT count(*) FROM allocation_flag_audit WHERE tenant_id = :t")
                .param("t", tenant).query(Long.class).single()).as("a tenant never sees system rows").isZero();
        assertThatThrownBy(() -> jdbc.sql("UPDATE allocation_flag_audit SET actor_id = 'x' WHERE scope_type = 'SYSTEM'").update())
                .hasMessageContaining("append only");
        assertThatThrownBy(() -> jdbc.sql("DELETE FROM allocation_flag_audit WHERE scope_type = 'SYSTEM'").update())
                .hasMessageContaining("append only");
    }

    @Test
    void aRowIsSystemWideExactlyWhenItHasNoTenant() {
        long tenant = fx.tenant();

        assertThatThrownBy(() -> jdbc.sql("INSERT INTO allocation_flag_audit (tenant_id, flag_key, scope_type, scope_id) "
                        + "VALUES (:t, 'engine.mode', 'SYSTEM', 0)").param("t", tenant).update())
                .isInstanceOf(DataIntegrityViolationException.class);
        assertThatThrownBy(() -> jdbc.sql("INSERT INTO allocation_flag_audit (tenant_id, flag_key, scope_type, scope_id) "
                        + "VALUES (NULL, 'engine.mode', 'TENANT', 1)").update())
                .isInstanceOf(DataIntegrityViolationException.class);
        assertThatThrownBy(() -> jdbc.sql("INSERT INTO allocation_flag_audit (tenant_id, flag_key, scope_type, scope_id, actor_type) "
                        + "VALUES (:t, 'engine.mode', 'TENANT', :t, 'ROBOT')").param("t", tenant).update())
                .isInstanceOf(DataIntegrityViolationException.class);
    }
}
