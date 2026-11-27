package com.javatechie.modulithallocationservice.chatallocation.domain;

import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.time.Instant;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

/** FR-1: ordered filters, one recorded reason per rejected agent. */
class EligibilityChainTest {

    private static final Instant NOW = Instant.parse("2026-11-07T12:00:00Z");
    private static final Duration MAX_AGE = Duration.ofSeconds(60);

    private static AgentSnapshot good(long id) {
        return new AgentSnapshot(id, true, true, PresenceStatus.ONLINE, NOW.minusSeconds(5), 0, 3, null);
    }

    private static EligibilityChain.Result evaluate(boolean ignorePresence, AgentSnapshot... snapshots) {
        return EligibilityChain.evaluate(List.of(snapshots), NOW, MAX_AGE, ignorePresence);
    }

    private static RejectionReason reasonFor(EligibilityChain.Result result, long agentId) {
        return result.rejections().stream().filter(r -> r.agentId() == agentId).findFirst().orElseThrow().reason();
    }

    @Test
    void healthyAgentPassesAndKeepsItsRankingInputs() {
        AgentSnapshot s = new AgentSnapshot(1, true, true, PresenceStatus.ONLINE, NOW, 2, 5, NOW.minusSeconds(9));

        EligibilityChain.Result result = evaluate(false, s);

        assertThat(result.rejections()).isEmpty();
        assertThat(result.eligible()).containsExactly(new EligibleAgent(1, 2, 5, NOW.minusSeconds(9)));
    }

    @Test
    void everyRejectionIsExplainedWithOneReason() {
        EligibilityChain.Result result = evaluate(false,
                new AgentSnapshot(1, false, true, PresenceStatus.ONLINE, NOW, 0, 3, null),
                new AgentSnapshot(2, true, false, PresenceStatus.ONLINE, NOW, 0, 3, null),
                new AgentSnapshot(3, true, true, PresenceStatus.OFFLINE, NOW, 0, 3, null),
                new AgentSnapshot(4, true, true, PresenceStatus.AWAY, NOW, 0, 3, null),
                new AgentSnapshot(5, true, true, PresenceStatus.ONLINE, NOW.minusSeconds(90), 0, 3, null),
                new AgentSnapshot(6, true, true, null, null, 0, 3, null),
                new AgentSnapshot(7, true, true, PresenceStatus.ONLINE, NOW, 3, 3, null),
                good(8));

        assertThat(reasonFor(result, 1)).isEqualTo(RejectionReason.AGENT_INACTIVE);
        assertThat(reasonFor(result, 2)).isEqualTo(RejectionReason.NOT_AUTHORIZED);
        assertThat(reasonFor(result, 3)).isEqualTo(RejectionReason.OFFLINE);
        assertThat(reasonFor(result, 4)).isEqualTo(RejectionReason.AWAY);
        assertThat(reasonFor(result, 5)).isEqualTo(RejectionReason.PRESENCE_STALE);
        assertThat(reasonFor(result, 6)).isEqualTo(RejectionReason.OFFLINE);
        assertThat(reasonFor(result, 7)).isEqualTo(RejectionReason.AT_CAPACITY);
        assertThat(result.rejections()).hasSize(7);
        assertThat(result.eligible()).extracting(EligibleAgent::agentId).containsExactly(8L);
    }

    @Test
    void firstFailingFilterWins() {
        // inactive AND offline AND full: the earliest filter (inactive) is the recorded reason
        EligibilityChain.Result result = evaluate(false,
                new AgentSnapshot(1, false, false, PresenceStatus.OFFLINE, null, 3, 3, null));

        assertThat(reasonFor(result, 1)).isEqualTo(RejectionReason.AGENT_INACTIVE);
    }

    @Test
    void presenceExactlyAtTheMaxAgeIsStillFresh() {
        EligibilityChain.Result result = evaluate(false,
                new AgentSnapshot(1, true, true, PresenceStatus.ONLINE, NOW.minus(MAX_AGE), 0, 3, null));

        assertThat(result.eligible()).hasSize(1);
    }

    @Test
    void onlineWithoutAHeartbeatTimestampIsStale() {
        EligibilityChain.Result result = evaluate(false,
                new AgentSnapshot(1, true, true, PresenceStatus.ONLINE, null, 0, 3, null));

        assertThat(reasonFor(result, 1)).isEqualTo(RejectionReason.PRESENCE_STALE);
    }

    @Test
    void ignoringPresenceSkipsOnlyThePresenceFilters() {
        EligibilityChain.Result result = evaluate(true,
                new AgentSnapshot(1, true, true, PresenceStatus.OFFLINE, null, 0, 3, null),
                new AgentSnapshot(2, true, true, PresenceStatus.OFFLINE, null, 3, 3, null),
                new AgentSnapshot(3, false, true, PresenceStatus.OFFLINE, null, 0, 3, null));

        assertThat(result.eligible()).extracting(EligibleAgent::agentId).containsExactly(1L);
        assertThat(reasonFor(result, 2)).isEqualTo(RejectionReason.AT_CAPACITY); // capacity is never bypassed
        assertThat(reasonFor(result, 3)).isEqualTo(RejectionReason.AGENT_INACTIVE);
    }

    @Test
    void emptyInboxHasNoEligibleAndNoRejections() {
        EligibilityChain.Result result = EligibilityChain.evaluate(List.of(), NOW, MAX_AGE, false);

        assertThat(result.eligible()).isEmpty();
        assertThat(result.rejections()).isEmpty();
    }
}
