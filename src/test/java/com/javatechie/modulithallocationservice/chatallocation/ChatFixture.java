package com.javatechie.modulithallocationservice.chatallocation;

import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Component;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;

/** Test data builder: each test works in its own tenant so tests never see each other's rows. */
@Component
public class ChatFixture {

    private final JdbcClient jdbc;

    public ChatFixture(JdbcClient jdbc) {
        this.jdbc = jdbc;
    }

    public long tenant() {
        return jdbc.sql("INSERT INTO chat_tenant (name) VALUES ('t') RETURNING id").query(Long.class).single();
    }

    public long inbox(long tenantId, Long teamId) {
        return jdbc.sql("INSERT INTO chat_inbox (tenant_id, team_id, name) VALUES (:t, :team, 'inbox') RETURNING id")
                .param("t", tenantId).param("team", teamId).query(Long.class).single();
    }

    /** An active, authorized agent that is a member of the inbox and ONLINE just now. */
    public long onlineAgent(long tenantId, long inboxId) {
        long agent = agent(tenantId, true, true);
        join(tenantId, agent, inboxId);
        presence(tenantId, agent, "ONLINE", Duration.ZERO);
        return agent;
    }

    public List<Long> onlineAgents(long tenantId, long inboxId, int count) {
        List<Long> ids = new ArrayList<>();
        for (int i = 0; i < count; i++) {
            ids.add(onlineAgent(tenantId, inboxId));
        }
        return ids;
    }

    public long agent(long tenantId, boolean active, boolean canReceiveChats) {
        return jdbc.sql("INSERT INTO chat_agent (tenant_id, name, active, can_receive_chats) "
                        + "VALUES (:t, 'a', :active, :can) RETURNING id")
                .param("t", tenantId).param("active", active).param("can", canReceiveChats)
                .query(Long.class).single();
    }

    public void join(long tenantId, long agentId, long inboxId) {
        jdbc.sql("INSERT INTO chat_agent_inbox (tenant_id, agent_id, inbox_id) VALUES (:t, :a, :i)")
                .param("t", tenantId).param("a", agentId).param("i", inboxId).update();
    }

    public void presence(long tenantId, long agentId, String status, Duration seenAgo) {
        jdbc.sql("INSERT INTO chat_agent_presence (tenant_id, agent_id, status, last_seen_at) "
                        + "VALUES (:t, :a, :s, now() - make_interval(secs => :secs)) "
                        + "ON CONFLICT (tenant_id, agent_id) DO UPDATE "
                        + "SET status = EXCLUDED.status, last_seen_at = EXCLUDED.last_seen_at")
                .param("t", tenantId).param("a", agentId).param("s", status)
                .param("secs", seenAgo.toSeconds()).update();
    }

    public long conversation(long tenantId, long inboxId, String status) {
        return jdbc.sql("INSERT INTO chat_conversation (tenant_id, inbox_id, status) VALUES (:t, :i, :s) RETURNING id")
                .param("t", tenantId).param("i", inboxId).param("s", status).query(Long.class).single();
    }

    public long openConversation(long tenantId, long inboxId) {
        return conversation(tenantId, inboxId, "OPEN");
    }

    public void policy(long tenantId, String scopeType, long scopeId, Integer maxActiveChats, String strategy) {
        jdbc.sql("INSERT INTO allocation_policy (tenant_id, scope_type, scope_id, max_active_chats, strategy) "
                        + "VALUES (:t, :type, :scope, :max, :strategy)")
                .param("t", tenantId).param("type", scopeType).param("scope", scopeId)
                .param("max", maxActiveChats).param("strategy", strategy).update();
    }

    public void agentCapacity(long tenantId, long agentId, Long inboxId, int max) {
        jdbc.sql("INSERT INTO allocation_agent_capacity (tenant_id, agent_id, inbox_id, max_active_chats) "
                        + "VALUES (:t, :a, :i, :max)")
                .param("t", tenantId).param("a", agentId).param("i", inboxId).param("max", max).update();
    }

    /** A policy row that only sets the queue switch (leaves capacity and strategy to lower levels). */
    public void queuePolicy(long tenantId, String scopeType, long scopeId, boolean enabled) {
        jdbc.sql("INSERT INTO allocation_policy (tenant_id, scope_type, scope_id, queue_enabled) "
                        + "VALUES (:t, :type, :scope, :enabled)")
                .param("t", tenantId).param("type", scopeType).param("scope", scopeId)
                .param("enabled", enabled).update();
    }

    public void setConversationStatus(long tenantId, long conversationId, String status) {
        jdbc.sql("UPDATE chat_conversation SET status = :s WHERE tenant_id = :t AND id = :c")
                .param("s", status).param("t", tenantId).param("c", conversationId).update();
    }

    /** Status of the most recent queue row of a conversation, or null when it never queued. */
    public String queueStatus(long tenantId, long conversationId) {
        return jdbc.sql("SELECT status FROM allocation_queue WHERE tenant_id = :t AND conversation_id = :c "
                        + "ORDER BY id DESC LIMIT 1")
                .param("t", tenantId).param("c", conversationId).query(String.class).optional().orElse(null);
    }

    public int queueAttempts(long tenantId, long conversationId) {
        return jdbc.sql("SELECT attempts FROM allocation_queue WHERE tenant_id = :t AND conversation_id = :c "
                        + "ORDER BY id DESC LIMIT 1")
                .param("t", tenantId).param("c", conversationId).query(Integer.class).single();
    }

    public int queueRows(long tenantId, String status) {
        return jdbc.sql("SELECT count(*) FROM allocation_queue WHERE tenant_id = :t AND status = :s")
                .param("t", tenantId).param("s", status).query(Integer.class).single();
    }

    /** A global (system) flag row, as an operator would write it; remember to clear it after the test. */
    public void setSystemFlag(String key, String value) {
        jdbc.sql("INSERT INTO allocation_system_flag (flag_key, flag_value) VALUES (:k, :v) "
                        + "ON CONFLICT (flag_key) DO UPDATE SET flag_value = EXCLUDED.flag_value, updated_at = now()")
                .param("k", key).param("v", value).update();
    }

    public void clearSystemFlags() {
        jdbc.sql("DELETE FROM allocation_system_flag").update();
    }

    /** Sets the rollout columns on a tenant or inbox policy row, creating the row when needed. */
    public void flagPolicy(long tenantId, String scopeType, long scopeId, String engineMode, Integer rolloutPercent,
                           Boolean allowlisted) {
        jdbc.sql("INSERT INTO allocation_policy (tenant_id, scope_type, scope_id, engine_mode, rollout_percent, "
                        + "rollout_allowlisted) VALUES (:t, :type, :scope, :mode, :percent, :allow) "
                        + "ON CONFLICT (tenant_id, scope_type, scope_id) DO UPDATE SET engine_mode = EXCLUDED.engine_mode, "
                        + "rollout_percent = EXCLUDED.rollout_percent, rollout_allowlisted = EXCLUDED.rollout_allowlisted")
                .param("t", tenantId).param("type", scopeType).param("scope", scopeId).param("mode", engineMode)
                .param("percent", rolloutPercent).param("allow", allowlisted).update();
    }

    /** Hand-assign a conversation the way a pre-engine allocator would: assignee set, no assignment row. */
    public void assignByHand(long tenantId, long conversationId, long agentId) {
        jdbc.sql("UPDATE chat_conversation SET assignee_agent_id = :a WHERE tenant_id = :t AND id = :c")
                .param("a", agentId).param("t", tenantId).param("c", conversationId).update();
    }

    public List<String> decisionOutcomes(long tenantId, long conversationId) {
        return jdbc.sql("SELECT outcome FROM allocation_decision WHERE tenant_id = :t AND conversation_id = :c "
                        + "ORDER BY id")
                .param("t", tenantId).param("c", conversationId).query(String.class).list();
    }

    public int auditRows(long tenantId, String flagKey) {
        return jdbc.sql("SELECT count(*) FROM allocation_flag_audit WHERE tenant_id = :t AND flag_key = :k")
                .param("t", tenantId).param("k", flagKey).query(Integer.class).single();
    }

    public int counter(long tenantId, long agentId) {
        return jdbc.sql("SELECT coalesce(max(active_chat_count), 0) FROM allocation_agent_state "
                        + "WHERE tenant_id = :t AND agent_id = :a")
                .param("t", tenantId).param("a", agentId).query(Integer.class).single();
    }

    public void setCounter(long tenantId, long agentId, int value) {
        jdbc.sql("INSERT INTO allocation_agent_state (tenant_id, agent_id, active_chat_count) "
                        + "VALUES (:t, :a, :v) ON CONFLICT (tenant_id, agent_id) DO UPDATE "
                        + "SET active_chat_count = EXCLUDED.active_chat_count")
                .param("t", tenantId).param("a", agentId).param("v", value).update();
    }

    public int activeAssignments(long tenantId, long agentId) {
        return jdbc.sql("SELECT count(*) FROM allocation_assignment "
                        + "WHERE tenant_id = :t AND agent_id = :a AND status = 'ACTIVE'")
                .param("t", tenantId).param("a", agentId).query(Integer.class).single();
    }

    public int totalActiveAssignments(long tenantId) {
        return jdbc.sql("SELECT count(*) FROM allocation_assignment WHERE tenant_id = :t AND status = 'ACTIVE'")
                .param("t", tenantId).query(Integer.class).single();
    }

    public Long assignee(long tenantId, long conversationId) {
        return jdbc.sql("SELECT assignee_agent_id FROM chat_conversation WHERE tenant_id = :t AND id = :c")
                .param("t", tenantId).param("c", conversationId).query(Long.class).optional().orElse(null);
    }

    // ------------------------------------------------------------------ skills, exclusions, ordering, reopen

    public long skill(long tenantId, String name) {
        return jdbc.sql("INSERT INTO chat_skill (tenant_id, name) VALUES (:t, :n) RETURNING id")
                .param("t", tenantId).param("n", name).query(Long.class).single();
    }

    public void agentSkill(long tenantId, long agentId, long skillId, int level) {
        jdbc.sql("INSERT INTO chat_agent_skill (tenant_id, agent_id, skill_id, level) VALUES (:t, :a, :s, :l)")
                .param("t", tenantId).param("a", agentId).param("s", skillId).param("l", level).update();
    }

    public void conversationNeeds(long tenantId, long conversationId, long skillId) {
        jdbc.sql("INSERT INTO chat_conversation_skill (tenant_id, conversation_id, skill_id) VALUES (:t, :c, :s)")
                .param("t", tenantId).param("c", conversationId).param("s", skillId).update();
    }

    /** Turns skill routing on or off at a scope (a policy row that sets nothing else). */
    public void skillRouting(long tenantId, String scopeType, long scopeId, boolean enabled) {
        jdbc.sql("INSERT INTO allocation_policy (tenant_id, scope_type, scope_id, skill_routing_enabled) "
                        + "VALUES (:t, :type, :scope, :on)")
                .param("t", tenantId).param("type", scopeType).param("scope", scopeId).param("on", enabled).update();
    }

    public void exclude(long tenantId, long inboxId, long agentId) {
        jdbc.sql("INSERT INTO allocation_routing_exclusion (tenant_id, inbox_id, agent_id, reason) "
                        + "VALUES (:t, :i, :a, 'test')")
                .param("t", tenantId).param("i", inboxId).param("a", agentId).update();
    }

    public void conversationTimes(long tenantId, long conversationId, Duration createdAgo, Duration lastMessageAgo) {
        jdbc.sql("UPDATE chat_conversation SET created_at = now() - make_interval(secs => :c), "
                        + "last_customer_message_at = now() - make_interval(secs => :m) WHERE tenant_id = :t AND id = :id")
                .param("c", createdAgo.toSeconds()).param("m", lastMessageAgo.toSeconds())
                .param("t", tenantId).param("id", conversationId).update();
    }

    public String conversationStatus(long tenantId, long conversationId) {
        return jdbc.sql("SELECT status FROM chat_conversation WHERE tenant_id = :t AND id = :c")
                .param("t", tenantId).param("c", conversationId).query(String.class).single();
    }

    /** Fills the agent up to the given counter value so the next reservation is refused. */
    public void fill(long tenantId, long agentId, int count) {
        setCounter(tenantId, agentId, count);
    }
}
