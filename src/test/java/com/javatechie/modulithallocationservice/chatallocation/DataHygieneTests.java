package com.javatechie.modulithallocationservice.chatallocation;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.simple.JdbcClient;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Stream;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * SEC-1: every statement the module sends to the database names {@code tenant_id}, so one tenant can never read or change
 * another's rows by mistake. SEC-3: no allocation table has a column that could hold message content.
 */
class DataHygieneTests extends PostgresIntegrationTest {

    private static final Path SOURCES = Path.of("src/main/java/com/javatechie/modulithallocationservice/chatallocation");
    private static final Pattern TEXT_BLOCK = Pattern.compile("\"\"\"(.*?)\"\"\"", Pattern.DOTALL);
    private static final Pattern SQL_CALL = Pattern.compile("\\.sql\\((.*?)\\)\\s*\\.(?:param|query|update|list|single|optional)\\b",
            Pattern.DOTALL);
    private static final Pattern LITERAL = Pattern.compile("\"((?:[^\"\\\\]|\\\\.)*)\"");
    private static final Pattern IS_SQL = Pattern.compile("(?is)\\b(select|insert\\s+into|update|delete\\s+from)\\b.*\\b(allocation_|chat_)");

    /**
     * Statements that are system-wide by design, each identified by a fragment of its text. They either look across all
     * tenants on purpose (background jobs, gauges, the configuration version) or touch a table that has no tenant.
     */
    private static final Set<String> SYSTEM_WIDE = Set.of(
            // global tables
            "FROM allocation_system_flag",                          // system flags are not per tenant
            "FROM allocation_config_version",                       // one row for the whole database
            "INSERT INTO chat_tenant(name)",                        // setup API: a SYSTEM caller creates the tenant itself
            "FROM chat_tenant ORDER BY id",                         // the list of tenants itself (gauges)
            // background jobs that sweep every tenant
            "DELETE FROM allocation_idempotency WHERE expires_at",  // purge of expired records
            "WHERE status = 'CLAIMED' AND claimed_at <",            // DUR-3: stale claims of dead dispatchers
            // queue rows addressed by their own primary key, which a tenant-scoped claim handed out
            "claimed_by = NULL, claimed_at = NULL WHERE id = :id",  // finish a claimed row
            "make_interval(secs => :backoff)",                      // record a failed attempt of a claimed row
            "WHERE id IN (:ids) AND status = 'CLAIMED'",            // give claimed rows back
            // gauges across tenants (counts only, no row content)
            "sum(active_chat_count), 0) FROM allocation_agent_state",
            "count(*) FROM allocation_queue WHERE status = 'PENDING'",
            "FILTER (WHERE selected_agent_id IS NOT DISTINCT FROM legacy_agent_id)");   // shadow agreement rate                                         // catalog statements

    @Autowired
    JdbcClient jdbc;

    private static List<String> statements() throws IOException {
        List<String> found = new ArrayList<>();
        try (Stream<Path> files = Files.walk(SOURCES)) {
            for (Path file : files.filter(f -> f.toString().endsWith(".java")).toList()) {
                String text = Files.readString(file);
                Matcher blocks = TEXT_BLOCK.matcher(text);
                while (blocks.find()) {
                    found.add(file.getFileName() + ": " + blocks.group(1));
                }
                Matcher calls = SQL_CALL.matcher(text);
                while (calls.find()) {
                    Matcher literals = LITERAL.matcher(calls.group(1));
                    StringBuilder joined = new StringBuilder();
                    while (literals.find()) {
                        joined.append(literals.group(1));
                    }
                    if (!joined.isEmpty()) {
                        found.add(file.getFileName() + ": " + joined);
                    }
                }
            }
        }
        return found;
    }

    @Test
    void everyStatementOfTheModuleNamesTheTenantUnlessItIsSystemWideByDesign() throws IOException {
        List<String> offenders = statements().stream()
                .filter(s -> IS_SQL.matcher(s).find())
                .filter(s -> !s.contains("tenant_id"))
                .filter(s -> SYSTEM_WIDE.stream().noneMatch(s::contains))
                .map(s -> s.replaceAll("\\s+", " "))
                .toList();

        assertThat(offenders).as("statements without tenant_id").isEmpty();
    }

    @Test
    void theScanActuallyFindsTheStatementsItIsMeantToCheck() throws IOException {
        long sql = statements().stream().filter(s -> IS_SQL.matcher(s).find()).count();

        assertThat(sql).as("SQL statements found in the persistence layer").isGreaterThan(40);
    }

    @Test
    void noAllocationTableHasAColumnThatCouldHoldMessageContent() {
        List<String> suspicious = jdbc.sql("""
                        SELECT table_name || '.' || column_name FROM information_schema.columns
                         WHERE table_schema = 'public' AND table_name LIKE 'allocation\\_%'
                           AND column_name IN ('message', 'body', 'text', 'content', 'message_body', 'transcript')
                        """)
                .query(String.class).list();

        assertThat(suspicious).isEmpty();
    }
}
