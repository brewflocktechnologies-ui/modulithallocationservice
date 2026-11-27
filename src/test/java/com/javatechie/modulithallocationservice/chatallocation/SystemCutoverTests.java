package com.javatechie.modulithallocationservice.chatallocation;

import com.javatechie.modulithallocationservice.chatallocation.application.FlagResolver;
import com.javatechie.modulithallocationservice.chatallocation.application.TransactionRunner;
import com.javatechie.modulithallocationservice.chatallocation.persistence.CutoverRepository;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.context.annotation.Import;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * FLAG-3 for the moves that are not an API-8 call: a change of the system-wide flags (system mode, kill switch) can put a
 * tenant into NEW without any policy being written, and the conversations that were assigned by hand meanwhile have to be
 * adopted before the first NEW request, or capacity would be exceeded.
 */
@Import(ChatFixture.class)
class SystemCutoverTests extends PostgresIntegrationTest {

    @Autowired
    ChatAllocationService service;
    @Autowired
    FlagResolver flags;
    @Autowired
    ChatFixture fx;
    @Autowired
    CutoverRepository cutover;
    @Autowired
    TransactionRunner runner;
    @Autowired
    AllocationAdminService admin;

    @BeforeEach
    void baseline() {
        fx.clearSystemFlags();
        flags.refreshIfConfigChanged();   // the first reading is only a baseline
    }

    @AfterEach
    void cleanUp() {
        fx.clearSystemFlags();
        flags.refreshIfConfigChanged();
    }

    /** What the poll does on a running instance after someone changed a system flag. */
    private void changeSystemFlag(String key, String value) {
        fx.setSystemFlag(key, value);
        flags.refreshIfConfigChanged();
    }

    private record Setup(long tenant, long inbox, long agent) {
    }

    private Setup setup() {
        long tenant = fx.tenant();
        long inbox = fx.inbox(tenant, null);
        return new Setup(tenant, inbox, fx.onlineAgent(tenant, inbox));
    }

    private void handAssigned(Setup s, int count) {
        for (int i = 0; i < count; i++) {
            fx.assignByHand(s.tenant(), fx.openConversation(s.tenant(), s.inbox()), s.agent());
        }
    }

    private AllocationResult allocate(Setup s) {
        return service.allocate(s.tenant(), fx.openConversation(s.tenant(), s.inbox()));
    }

    @Test
    void movingTheSystemModeToNewAdoptsTheChatsAssignedByHandAndRespectsCapacity() {
        Setup s = setup();
        changeSystemFlag("engine.mode", "LEGACY");
        handAssigned(s, 2);

        assertThat(allocate(s)).as("still LEGACY").isInstanceOf(AllocationResult.EngineDisabled.class);
        assertThat(fx.counter(s.tenant(), s.agent())).as("nothing is adopted while the tenant is not in NEW").isZero();

        changeSystemFlag("engine.mode", "NEW");

        assertThat(allocate(s)).isInstanceOf(AllocationResult.Assigned.class);
        assertThat(fx.counter(s.tenant(), s.agent())).as("2 adopted + 1 new").isEqualTo(3);
        assertThat(fx.activeAssignments(s.tenant(), s.agent())).isEqualTo(3);
        assertThat(allocate(s)).as("capacity 3 is already used").isInstanceOf(AllocationResult.NoCapacity.class);
    }

    @Test
    void liftingTheKillSwitchAdoptsTheChatsAssignedWhileItWasOn() {
        Setup s = setup();
        changeSystemFlag("engine.enabled", "false");
        handAssigned(s, 2);
        assertThat(allocate(s)).isInstanceOf(AllocationResult.EngineDisabled.class);

        fx.clearSystemFlags();
        flags.refreshIfConfigChanged();

        assertThat(allocate(s)).isInstanceOf(AllocationResult.Assigned.class);
        assertThat(fx.counter(s.tenant(), s.agent())).isEqualTo(3);
        assertThat(allocate(s)).isInstanceOf(AllocationResult.NoCapacity.class);
    }

    @Test
    void theSeedingRunsOncePerChangeNotOnEveryRequest() {
        Setup s = setup();
        fx.policy(s.tenant(), "TENANT", s.tenant(), 9, null);
        changeSystemFlag("engine.mode", "LEGACY");
        handAssigned(s, 2);
        changeSystemFlag("engine.mode", "NEW");

        assertThat(allocate(s)).isInstanceOf(AllocationResult.Assigned.class);
        assertThat(fx.counter(s.tenant(), s.agent())).isEqualTo(3);

        handAssigned(s, 1);
        assertThat(allocate(s)).isInstanceOf(AllocationResult.Assigned.class);
        assertThat(fx.counter(s.tenant(), s.agent())).as("no change of the flags: the new hand-assigned chat is not adopted").isEqualTo(4);

        changeSystemFlag("engine.mode", "LEGACY");
        changeSystemFlag("engine.mode", "NEW");
        assertThat(allocate(s)).isInstanceOf(AllocationResult.Assigned.class);
        assertThat(fx.counter(s.tenant(), s.agent())).as("adopted after the next change: 4 + 1 + 1").isEqualTo(6);
    }

    @Test
    void aTenantThatStaysOutOfNewIsNotTouched() {
        Setup s = setup();
        fx.flagPolicy(s.tenant(), "TENANT", s.tenant(), "SHADOW", null, null);
        handAssigned(s, 2);

        changeSystemFlag("engine.mode", "NEW");
        assertThat(allocate(s)).isInstanceOf(AllocationResult.EngineDisabled.class);

        assertThat(fx.counter(s.tenant(), s.agent())).as("its own mode is SHADOW: nothing to adopt").isZero();
    }

    @Test
    void startingAPercentageRolloutThroughTheApiAdoptsTheChatsAssignedByHandToo() {
        Setup s = setup();
        handAssigned(s, 2);

        PolicyOutcome outcome = admin.putPolicy(s.tenant(), "TENANT", s.tenant(),
                new PolicyView("TENANT", s.tenant(), null, null, null, null, null, 100, null, 0), "tester");

        assertThat(outcome).isInstanceOf(PolicyOutcome.Saved.class);
        assertThat(((PolicyOutcome.Saved) outcome).importedConversations()).isEqualTo(2);
        assertThat(fx.counter(s.tenant(), s.agent())).isEqualTo(2);
    }

    @Test
    void twoSeedersAtTheSameTimeAdoptEachChatOnceWithoutAFailure() throws Exception {
        Setup s = setup();
        handAssigned(s, 6);
        int threads = 8;
        ExecutorService pool = Executors.newFixedThreadPool(threads);
        CountDownLatch go = new CountDownLatch(1);
        List<Future<Integer>> results = new ArrayList<>();
        for (int i = 0; i < threads; i++) {
            results.add(pool.submit(() -> {
                go.await();
                return runner.run("cutover", status -> cutover.seedTenant(s.tenant()));
            }));
        }
        go.countDown();

        int adopted = 0;
        for (Future<Integer> result : results) {
            adopted += result.get();
        }
        pool.shutdown();

        assertThat(adopted).as("every chat is adopted by exactly one of them").isEqualTo(6);
        assertThat(fx.activeAssignments(s.tenant(), s.agent())).isEqualTo(6);
        assertThat(fx.counter(s.tenant(), s.agent())).isEqualTo(6);
    }
}
