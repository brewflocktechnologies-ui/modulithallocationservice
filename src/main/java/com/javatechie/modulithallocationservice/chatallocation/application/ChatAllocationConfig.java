package com.javatechie.modulithallocationservice.chatallocation.application;

import com.javatechie.modulithallocationservice.chatallocation.domain.BalancedStrategy;
import com.javatechie.modulithallocationservice.chatallocation.domain.LeastLoadedStrategy;
import com.javatechie.modulithallocationservice.chatallocation.domain.RoundRobinStrategy;
import com.javatechie.modulithallocationservice.chatallocation.domain.SkillBasedStrategy;
import com.javatechie.modulithallocationservice.chatallocation.domain.WeightedRoundRobinStrategy;
import org.springframework.boot.autoconfigure.condition.ConditionalOnMissingBean;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.scheduling.annotation.EnableAsync;
import org.springframework.scheduling.annotation.EnableScheduling;

import java.time.Clock;

@Configuration(proxyBeanMethods = false)
@EnableAsync   // @ApplicationModuleListener delivers events on another thread, after the publisher commits
@EnableConfigurationProperties(AllocationProperties.class)
public class ChatAllocationConfig {

    @Bean
    @ConditionalOnMissingBean
    Clock clock() {
        return Clock.systemUTC();
    }

    /** Strategies are plain objects in the domain package; each one is registered here (FR-4). */
    @Bean
    BalancedStrategy balancedStrategy() {
        return new BalancedStrategy();
    }

    @Bean
    RoundRobinStrategy roundRobinStrategy() {
        return new RoundRobinStrategy();
    }

    @Bean
    LeastLoadedStrategy leastLoadedStrategy() {
        return new LeastLoadedStrategy();
    }

    @Bean
    SkillBasedStrategy skillBasedStrategy() {
        return new SkillBasedStrategy();
    }

    @Bean
    WeightedRoundRobinStrategy weightedRoundRobinStrategy() {
        return new WeightedRoundRobinStrategy();
    }

    /**
     * Scheduling (counter reconciliation, idempotency purge, queue polling) is only switched on by this module and
     * can be turned off entirely with {@code allocation.scheduling.enabled=false}.
     */
    @Configuration(proxyBeanMethods = false)
    @EnableScheduling
    @ConditionalOnProperty(name = "allocation.scheduling.enabled", havingValue = "true", matchIfMissing = true)
    static class ReconcileScheduling {
    }
}
