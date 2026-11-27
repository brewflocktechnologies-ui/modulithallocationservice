package com.javatechie.modulithallocationservice.chatallocation;

import com.javatechie.modulithallocationservice.chatallocation.domain.EngineMode;
import com.javatechie.modulithallocationservice.chatallocation.domain.RejectionReason;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.context.annotation.Import;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.jdbc.core.simple.JdbcClient;

import java.time.Duration;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** Spec section 12 end to end on PostgreSQL: the modes, the kill switch, shadow decisions and the decision trace. */
@Import(ChatFixture.class)
class FlagsTests extends PostgresIntegrationTest {

    @Autowired
    ChatAllocationService service;
    @Autowired
    ChatFixture fx;
    @Autowired
    JdbcClient jdbc;

    /** System flag rows are global, so every test leaves the table empty for the next one. */
    @AfterEach
    void cleanUp() {
        fx.clearSystemFlags();
    }

    private record Setup(long tenant, long inbox, long agent) {
    }

    private Setup setup() {
        long tenant = fx.tenant();
        long inbox = fx.inbox(tenant, null);
        return new Setup(tenant, inbox, fx.onlineAgent(tenant, inbox));
    }

    private AllocationResult allocate(Setup s) {
        return service.allocate(s.tenant(), fx.openConversation(s.tenant(), s.inbox()));
    }

    private static AllocationResult.EngineDisabled disabled(AllocationResult result) {
        assertThat(result).isInstanceOf(AllocationResult.EngineDisabled.class);
        return (AllocationResult.EngineDisabled) result;
    }

    // ------------------------------------------------------------------ decision rows

    @Test
    void everyAssignmentPointsAtItsDecisionRow() {
        Setup s = setup();
        long conversation = fx.openConversation(s.tenant(), s.inbox());

        AllocationResult.Assigned assigned = (AllocationResult.Assigned) service.allocate(s.tenant(), conversation);

        assertThat(assigned.decision().decisionId()).isNotNull();
        assertThat(jdbc.sql("SELECT decision_id FROM allocation_assignment WHERE id = :id")
                .param("id", assigned.assignment().id()).query(Long.class).single())
                .isEqualTo(assigned.decision().decisionId());
        assertThat(jdbc.sql("SELECT mode || '/' || mode_reason || '/' || outcome || '/' || selected_agent_id "
                        + "FROM allocation_decision WHERE id = :id")
                .param("id", assigned.decision().decisionId()).query(String.class).single())
                .isEqualTo("NEW/SYSTEM_MODE/ASSIGNED/" + s.agent());
    }

    @Test
    void refusalsAreRecordedWithTheirRejectionsAndExplainedByStatus() {
        long tenant = fx.tenant();
        long inbox = fx.inbox(tenant, null);
        long agent = fx.onlineAgent(tenant, inbox);
        fx.agentCapacity(tenant, agent, null, 1);
        service.allocate(tenant, fx.openConversation(tenant, inbox));
        long refused = fx.openConversation(tenant, inbox);

        AllocationResult result = service.allocate(tenant, refused);

        assertThat(result).isInstanceOf(AllocationResult.NoCapacity.class);
        Long decisionId = ((AllocationResult.NoCapacity) result).decision().decisionId();
        assertThat(fx.decisionOutcomes(tenant, refused)).containsExactly("NO_CAPACITY");
        // FR-20: the stored reasons can be read back afterwards through the status
        StatusResult.Status status = (StatusResult.Status) service.status(tenant, refused);
        assertThat(status.lastDecision().id()).isEqualTo(decisionId);
        assertThat(status.lastDecision().outcome()).isEqualTo("NO_CAPACITY");
        assertThat(status.lastDecision().rejections()).extracting(r -> r.reason())
                .containsExactly(RejectionReason.AT_CAPACITY);
    }

    @Test
    void previewStoresAPreviewRowAndNothingElse() {
        Setup s = setup();
        long conversation = fx.openConversation(s.tenant(), s.inbox());

        PreviewResult.Preview preview = (PreviewResult.Preview) service.preview(s.tenant(), conversation);

        assertThat(preview.decisionId()).isNotNull();
        assertThat(fx.decisionOutcomes(s.tenant(), conversation)).containsExactly("PREVIEW");
        assertThat(jdbc.sql("SELECT mode FROM allocation_decision WHERE id = :id").param("id", preview.decisionId())
                .query(String.class).single()).isEqualTo("PREVIEW");
        assertThat(fx.totalActiveAssignments(s.tenant())).isZero();
        assertThat(fx.counter(s.tenant(), s.agent())).isZero();
    }

    @Test
    void aStatusWithoutAnyDecisionHasNoLastDecision() {
        Setup s = setup();
        long conversation = fx.openConversation(s.tenant(), s.inbox());

        assertThat(((StatusResult.Status) service.status(s.tenant(), conversation)).lastDecision()).isNull();
    }

    // ------------------------------------------------------------------ kill switch and LEGACY (FLAG-1, FLAG-6)

    @Test
    void theKillSwitchStopsAllocationAndRecordsWhy() {
        Setup s = setup();
        fx.setSystemFlag("engine.enabled", "false");
        long conversation = fx.openConversation(s.tenant(), s.inbox());

        AllocationResult.EngineDisabled result = disabled(service.allocate(s.tenant(), conversation));

        assertThat(result.mode()).isEqualTo(EngineMode.LEGACY);
        assertThat(result.reason()).isEqualTo("KILL_SWITCH");
        assertThat(fx.decisionOutcomes(s.tenant(), conversation)).containsExactly("ENGINE_DISABLED");
        assertThat(jdbc.sql("SELECT mode || '/' || mode_reason FROM allocation_decision WHERE id = :id")
                .param("id", result.decisionId()).query(String.class).single()).isEqualTo("LEGACY/KILL_SWITCH");
        assertThat(fx.totalActiveAssignments(s.tenant())).isZero();
        assertThat(fx.counter(s.tenant(), s.agent())).isZero();
    }

    @Test
    void switchingTheKillSwitchBackOnRestoresAllocation() {
        Setup s = setup();
        fx.setSystemFlag("engine.enabled", "false");
        disabled(allocate(s));

        fx.setSystemFlag("engine.enabled", "true");

        assertThat(allocate(s)).isInstanceOf(AllocationResult.Assigned.class);
    }

    @Test
    void existingAssignmentsStayManageableWhileTheEngineIsOff() {
        long tenant = fx.tenant();
        long inbox = fx.inbox(tenant, null);
        long first = fx.onlineAgent(tenant, inbox);
        long second = fx.onlineAgent(tenant, inbox);
        long conversation = fx.openConversation(tenant, inbox);
        AssignmentView existing = ((AllocationResult.Assigned) service.allocate(tenant, conversation)).assignment();
        fx.setSystemFlag("engine.enabled", "false");

        // FLAG-4: an existing assignment is reported, never re-decided, and release / reassign / status / preview work
        assertThat(service.allocate(tenant, conversation)).isEqualTo(new AllocationResult.AlreadyAssigned(existing));
        assertThat(service.reassign(tenant, conversation, second, false)).isInstanceOf(ReassignResult.Reassigned.class);
        assertThat(service.status(tenant, conversation)).isInstanceOf(StatusResult.Status.class);
        assertThat(service.preview(tenant, conversation)).isInstanceOf(PreviewResult.Preview.class);
        assertThat(service.release(tenant, conversation, ReleaseReason.RESOLVED)).isInstanceOf(ReleaseResult.Released.class);
        assertThat(fx.counter(tenant, first) + fx.counter(tenant, second)).isZero();
    }

    @Test
    void aSystemModeOfLegacyDisablesEveryone() {
        Setup s = setup();
        fx.setSystemFlag("engine.mode", "LEGACY");

        AllocationResult.EngineDisabled result = disabled(allocate(s));

        assertThat(result.reason()).isEqualTo("SYSTEM_MODE");
    }

    // ------------------------------------------------------------------ allowlist, tenant and inbox modes

    @Test
    void theTenantAllowlistLetsOnlyListedTenantsIn() {
        Setup listed = setup();
        Setup other = setup();
        fx.setSystemFlag("engine.tenant-allowlist", String.valueOf(listed.tenant()));

        assertThat(allocate(listed)).isInstanceOf(AllocationResult.Assigned.class);
        assertThat(disabled(allocate(other)).reason()).isEqualTo("TENANT_NOT_ALLOWLISTED");
    }

    @Test
    void anInboxModeBeatsTheTenantModeForThatInboxOnly() {
        long tenant = fx.tenant();
        long shadowInbox = fx.inbox(tenant, null);
        long plainInbox = fx.inbox(tenant, null);
        fx.onlineAgent(tenant, shadowInbox);
        fx.onlineAgent(tenant, plainInbox);
        fx.flagPolicy(tenant, "TENANT", tenant, "LEGACY", null, null);
        fx.flagPolicy(tenant, "INBOX", shadowInbox, "NEW", null, null);

        assertThat(service.allocate(tenant, fx.openConversation(tenant, shadowInbox)))
                .isInstanceOf(AllocationResult.Assigned.class);
        AllocationResult.EngineDisabled other = disabled(service.allocate(tenant, fx.openConversation(tenant, plainInbox)));
        assertThat(other.reason()).isEqualTo("TENANT_MODE");
    }

    // ------------------------------------------------------------------ shadow (FLAG-2)

    @Test
    void shadowRecordsWhatTheEngineWouldChooseAndAssignsNobody() {
        long tenant = fx.tenant();
        long inbox = fx.inbox(tenant, null);
        long busy = fx.onlineAgent(tenant, inbox);
        long idle = fx.onlineAgent(tenant, inbox);
        fx.flagPolicy(tenant, "TENANT", tenant, "SHADOW", null, null);
        long conversation = fx.openConversation(tenant, inbox);
        fx.assignByHand(tenant, conversation, busy);       // what the "legacy" allocator did

        AllocationResult.EngineDisabled result = disabled(service.allocate(tenant, conversation));

        assertThat(result.mode()).isEqualTo(EngineMode.SHADOW);
        assertThat(jdbc.sql("SELECT outcome || '/' || selected_agent_id || '/' || legacy_agent_id "
                        + "FROM allocation_decision WHERE id = :id")
                .param("id", result.decisionId()).query(String.class).single())
                .isEqualTo("SHADOW/" + busy + "/" + busy);     // lowest id ranks first; legacy assignee recorded beside it
        assertThat(fx.totalActiveAssignments(tenant)).as("shadow never writes an assignment").isZero();
        assertThat(fx.counter(tenant, busy) + fx.counter(tenant, idle)).as("nor a reservation").isZero();
    }

    @Test
    void shadowOnAnInboxNobodyCanServeSelectsNoOne() {
        long tenant = fx.tenant();
        long inbox = fx.inbox(tenant, null);
        long agent = fx.onlineAgent(tenant, inbox);
        fx.presence(tenant, agent, "OFFLINE", Duration.ZERO);
        fx.flagPolicy(tenant, "TENANT", tenant, "SHADOW", null, null);

        AllocationResult.EngineDisabled result = disabled(service.allocate(tenant, fx.openConversation(tenant, inbox)));

        assertThat(jdbc.sql("SELECT selected_agent_id FROM allocation_decision WHERE id = :id")
                .param("id", result.decisionId()).query(Long.class).list()).containsExactly((Long) null);
    }

    @Test
    void manyShadowDecisionsLeaveNoReservations() {
        long tenant = fx.tenant();
        long inbox = fx.inbox(tenant, null);
        fx.onlineAgents(tenant, inbox, 3);
        fx.flagPolicy(tenant, "TENANT", tenant, "SHADOW", null, null);

        for (int i = 0; i < 100; i++) {
            disabled(service.allocate(tenant, fx.openConversation(tenant, inbox)));
        }

        assertThat(jdbc.sql("SELECT count(*) FROM allocation_decision WHERE tenant_id = :t AND mode = 'SHADOW'")
                .param("t", tenant).query(Long.class).single()).isEqualTo(100L);
        assertThat(jdbc.sql("SELECT coalesce(sum(active_chat_count), 0) FROM allocation_agent_state WHERE tenant_id = :t")
                .param("t", tenant).query(Long.class).single()).isZero();
        assertThat(fx.totalActiveAssignments(tenant)).isZero();
    }

    // ------------------------------------------------------------------ percentage rollout

    @Test
    void aRolloutPercentSendsAStableShareToTheEngine() {
        long tenant = fx.tenant();
        long inbox = fx.inbox(tenant, null);
        fx.onlineAgents(tenant, inbox, 80);                       // plenty of room for every NEW conversation
        fx.policy(tenant, "TENANT", tenant, 99, null);
        fx.flagPolicy(tenant, "TENANT", tenant, null, 50, null);
        int engine = 0;
        int legacy = 0;
        for (int i = 0; i < 120; i++) {
            long conversation = fx.openConversation(tenant, inbox);
            AllocationResult first = service.allocate(tenant, conversation);
            if (first instanceof AllocationResult.Assigned) {
                engine++;
            } else {
                legacy++;
                assertThat(disabled(first).reason()).isEqualTo("ROLLOUT_EXCLUDED");
                // deterministic: asking again lands on the same side
                assertThat(service.allocate(tenant, conversation)).isInstanceOf(AllocationResult.EngineDisabled.class);
            }
        }
        assertThat(engine).as("roughly half of 120 go to the engine").isBetween(35, 85);
        assertThat(engine + legacy).isEqualTo(120);
    }

    @Test
    void aRolloutCanBeLimitedToAllowlistedInboxes() {
        long tenant = fx.tenant();
        long listed = fx.inbox(tenant, null);
        long unlisted = fx.inbox(tenant, null);
        fx.onlineAgent(tenant, listed);
        fx.onlineAgent(tenant, unlisted);
        fx.flagPolicy(tenant, "TENANT", tenant, null, 100, null);
        fx.flagPolicy(tenant, "INBOX", listed, null, null, true);

        assertThat(service.allocate(tenant, fx.openConversation(tenant, listed)))
                .isInstanceOf(AllocationResult.Assigned.class);
        assertThat(disabled(service.allocate(tenant, fx.openConversation(tenant, unlisted))).reason())
                .isEqualTo("INBOX_NOT_ALLOWLISTED");
    }

    // ------------------------------------------------------------------ constraints

    @Test
    void systemFlagRowsAreValidatedByTheDatabase() {
        assertThatThrownBy(() -> fx.setSystemFlag("engine.enabled", "maybe")).isInstanceOf(DataIntegrityViolationException.class);
        assertThatThrownBy(() -> fx.setSystemFlag("engine.mode", "FAST")).isInstanceOf(DataIntegrityViolationException.class);
        assertThatThrownBy(() -> fx.setSystemFlag("engine.tenant-allowlist", "1;2")).isInstanceOf(DataIntegrityViolationException.class);
        assertThatThrownBy(() -> fx.setSystemFlag("something.else", "x")).isInstanceOf(DataIntegrityViolationException.class);
        fx.setSystemFlag("engine.tenant-allowlist", "");
        fx.setSystemFlag("engine.tenant-allowlist", "1,22,333");
    }

    @Test
    void theFlagAuditCannotBeChanged() {
        Setup s = setup();
        jdbc.sql("INSERT INTO allocation_flag_audit (tenant_id, flag_key, scope_type, scope_id, new_value) "
                + "VALUES (:t, 'k', 'TENANT', :t, 'v')").param("t", s.tenant()).update();

        assertThatThrownBy(() -> jdbc.sql("UPDATE allocation_flag_audit SET new_value = 'x' WHERE tenant_id = :t")
                .param("t", s.tenant()).update()).hasMessageContaining("append only");
        assertThatThrownBy(() -> jdbc.sql("DELETE FROM allocation_flag_audit WHERE tenant_id = :t")
                .param("t", s.tenant()).update()).hasMessageContaining("append only");
    }
}
