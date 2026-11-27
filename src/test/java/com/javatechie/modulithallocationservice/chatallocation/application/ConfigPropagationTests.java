package com.javatechie.modulithallocationservice.chatallocation.application;

import com.javatechie.modulithallocationservice.chatallocation.ChatFixture;
import com.javatechie.modulithallocationservice.chatallocation.PostgresIntegrationTest;
import com.javatechie.modulithallocationservice.chatallocation.domain.EngineMode;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;

import java.time.Duration;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;

/**
 * FLAG-5 and FLAG-6: a configuration change made by SQL (the kill switch is only ever changed that way) or by another
 * instance reaches this instance within the polling interval, not after the cache TTL. The TTL is an hour here so that
 * only the version poll can explain a change becoming visible.
 */
@SpringBootTest(properties = {
        "allocation.scheduling.enabled=true",
        "allocation.queue.enabled=false",
        "allocation.queue.dispatcher-enabled=false",
        "allocation.rate-limit.enabled=false",
        "allocation.engine.cache-ttl=1h",
        "allocation.engine.version-poll-interval=100ms"})
@Import(ChatFixture.class)
class ConfigPropagationTests extends PostgresIntegrationTest {

    @Autowired
    FlagResolver flags;
    @Autowired
    ChatFixture fx;

    @AfterEach
    void clear() {
        fx.clearSystemFlags();
    }

    private EngineMode modeOf(long tenant, long inbox) {
        return flags.resolve(tenant, inbox, 1).mode();
    }

    @Test
    void theKillSwitchSetBySqlReachesTheInstanceWithoutWaitingForTheCacheTtl() {
        long tenant = fx.tenant();
        long inbox = fx.inbox(tenant, null);
        assertThat(modeOf(tenant, inbox)).isEqualTo(EngineMode.NEW);

        fx.setSystemFlag("engine.enabled", "false");

        await().atMost(Duration.ofSeconds(5)).untilAsserted(
                () -> assertThat(modeOf(tenant, inbox)).isEqualTo(EngineMode.LEGACY));

        fx.clearSystemFlags();

        await().atMost(Duration.ofSeconds(5)).untilAsserted(
                () -> assertThat(modeOf(tenant, inbox)).isEqualTo(EngineMode.NEW));
    }

    @Test
    void aTenantPolicyChangeIsPickedUpToo() {
        long tenant = fx.tenant();
        long inbox = fx.inbox(tenant, null);
        assertThat(modeOf(tenant, inbox)).isEqualTo(EngineMode.NEW);

        fx.flagPolicy(tenant, "TENANT", tenant, "LEGACY", null, null);

        await().atMost(Duration.ofSeconds(5)).untilAsserted(
                () -> assertThat(modeOf(tenant, inbox)).isEqualTo(EngineMode.LEGACY));
    }
}
