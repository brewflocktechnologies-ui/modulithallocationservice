package com.javatechie.modulithallocationservice.chatallocation.application;

import com.javatechie.modulithallocationservice.chatallocation.persistence.ReconciliationRepository;
import com.javatechie.modulithallocationservice.chatallocation.persistence.ReconciliationRepository.AgentKey;
import com.javatechie.modulithallocationservice.chatallocation.persistence.ReconciliationRepository.Correction;
import lombok.extern.slf4j.Slf4j;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.event.EventListener;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import java.util.Optional;

/**
 * INV-9: proves every counter equals the number of ACTIVE assignments. Drift is a bug signal, so each
 * correction is logged at ERROR with both values.
 */
@Slf4j
@Component
public class CounterReconciler {

    private final ReconciliationRepository repository;
    private final TransactionRunner runner;
    private final AllocationProperties properties;
    private final AllocationMetrics metrics;

    public CounterReconciler(ReconciliationRepository repository, TransactionRunner runner,
                             AllocationProperties properties, AllocationMetrics metrics) {
        this.metrics = metrics;
        this.repository = repository;
        this.runner = runner;
        this.properties = properties;
    }

    /** @return how many counters were corrected */
    public int reconcile() {
        int corrected = 0;
        for (AgentKey key : repository.findSuspects()) {
            Optional<Correction> correction = runner.run(status -> repository.correctUnderLock(key));
            if (correction.isPresent()) {
                Correction c = correction.get();
                log.error("Counter drift healed: tenant={} agent={} counter={} activeAssignments={}",
                        key.tenantId(), key.agentId(), c.counterWas(), c.activeRows());
                corrected++;
            }
        }
        metrics.drift(corrected);
        return corrected;
    }

    /**
     * DUR-4: one reconciliation pass when the application has started, after Flyway has migrated and the event registry
     * has been told to resubmit what was in flight, so a crash that left a counter wrong is healed before traffic grows.
     * A failure here (database not reachable yet) is logged and left to the scheduled pass.
     */
    @EventListener(ApplicationReadyEvent.class)
    void reconcileOnStartup() {
        if (!properties.getScheduling().isEnabled()) {
            return;
        }
        try {
            reconcile();
        } catch (RuntimeException e) {
            log.warn("Start-up counter reconciliation failed; the scheduled pass will retry: {}", e.toString());
        }
    }

    @Scheduled(fixedDelayString = "${allocation.reconcile.interval:PT5M}",
            initialDelayString = "${allocation.reconcile.interval:PT5M}")
    public void scheduledReconcile() {
        if (properties.getScheduling().isEnabled()) {
            reconcile();
        }
    }
}
