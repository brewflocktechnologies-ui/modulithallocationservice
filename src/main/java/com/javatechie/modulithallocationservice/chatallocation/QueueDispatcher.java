package com.javatechie.modulithallocationservice.chatallocation;

import com.javatechie.modulithallocationservice.chatallocation.application.AllocationProperties;
import com.javatechie.modulithallocationservice.chatallocation.application.TransactionRunner;
import com.javatechie.modulithallocationservice.chatallocation.persistence.QueueRepository;
import com.javatechie.modulithallocationservice.chatallocation.persistence.QueueRepository.InboxKey;
import jakarta.annotation.PreDestroy;
import lombok.extern.slf4j.Slf4j;
import org.springframework.modulith.events.ApplicationModuleListener;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import java.time.Clock;
import java.time.Instant;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * Drains the durable queue (spec section 8). Every instance runs one; they coordinate only through the database.
 *
 * <ul>
 *   <li>It wakes on every poll and, after the transaction commits, whenever capacity is freed (release, reassign).</li>
 *   <li>One inbox is worked by one dispatcher at a time (a lock on the inbox row), which keeps strict first-in
 *       first-out order even with several instances.</li>
 *   <li>Rows are claimed with {@code FOR UPDATE SKIP LOCKED} in one short transaction and served one by one, each in
 *       its own transaction that locks the conversation first. If the oldest row cannot be served, the inbox stops
 *       there and the rest go back untouched, so newer conversations never overtake older ones.</li>
 *   <li>A claim older than {@code allocation.queue.claim-timeout} belongs to a dead dispatcher and is returned to
 *       PENDING (DUR-3).</li>
 * </ul>
 */
@Slf4j
@Component
public class QueueDispatcher {

    private static final int INBOXES_PER_POLL = 50;

    private final ChatAllocationService service;
    private final QueueRepository queue;
    private final TransactionRunner runner;
    private final AllocationProperties properties;
    private final Clock clock;
    private volatile Instant lastSweep = Instant.MIN;
    private final String instanceId = "dispatcher-" + UUID.randomUUID();

    /** Wake-ups are coalesced: one pending task per inbox is enough, however many releases happened. */
    private final Set<InboxKey> pendingWakes = ConcurrentHashMap.newKeySet();
    private final ExecutorService wakeExecutor = Executors.newSingleThreadExecutor(
            Thread.ofPlatform().daemon().name("allocation-queue-wake").factory());

    public QueueDispatcher(ChatAllocationService service, QueueRepository queue, TransactionRunner runner,
                           AllocationProperties properties, Clock clock) {
        this.clock = clock;
        this.service = service;
        this.queue = queue;
        this.runner = runner;
        this.properties = properties;
    }

    @PreDestroy
    void shutdown() {
        wakeExecutor.shutdownNow();
    }

    // ------------------------------------------------------------------ triggers

    /**
     * Capacity came back: wake the inbox. Delivered by the Modulith event registry after the releasing transaction
     * commits (never for one that rolls back) and replayed after a crash (DUR-1). Waking is idempotent.
     */
    @ApplicationModuleListener
    void onReleased(AssignmentReleased event) {
        wake(event.tenantId(), event.agentId());
    }

    /** A reassignment frees a slot on the previous agent, who may belong to inboxes with waiting conversations. */
    @ApplicationModuleListener
    void onReassigned(ConversationReassigned event) {
        wake(event.tenantId(), event.fromAgentId());
    }

    /**
     * The counter is global per agent (CAP-3), so the freed agent's capacity can serve the queue of any inbox they
     * belong to, not only the inbox of the conversation that was released.
     */
    private void wake(long tenantId, long agentId) {
        if (properties.getQueue().isDispatcherEnabled()) {
            queue.inboxesOfAgent(tenantId, agentId).forEach(inboxId -> scheduleWake(new InboxKey(tenantId, inboxId)));
        }
    }

    private void scheduleWake(InboxKey key) {
        if (pendingWakes.add(key)) {
            wakeExecutor.execute(() -> {
                pendingWakes.remove(key);   // a release arriving during the run schedules the next one
                try {
                    dispatchInbox(key.tenantId(), key.inboxId(), true);
                } catch (RuntimeException e) {
                    log.error("Queue wake-up failed for tenant={} inbox={}", key.tenantId(), key.inboxId(), e);
                }
            });
        }
    }

    @Scheduled(fixedDelayString = "${allocation.queue.poll-interval:PT2S}",
            initialDelayString = "${allocation.queue.poll-interval:PT2S}")
    void poll() {
        if (properties.getScheduling().isEnabled() && properties.getQueue().isDispatcherEnabled()) {
            dispatchDue();
        }
    }

    // ------------------------------------------------------------------ work

    /**
     * One sweep: return dead claims, cancel waiting conversations that no longer need an agent, then work every
     * inbox that has a due row.
     *
     * @return how many conversations were assigned
     */
    public int dispatchDue() {
        runner.run(status -> queue.reclaimStale(properties.getQueue().getClaimTimeout()));
        Instant now = clock.instant();
        if (!now.isBefore(lastSweep.plus(properties.getQueue().getSweepInterval()))) {
            service.cancelObsoleteQueued();   // looks at every waiting row, so not on every poll
            lastSweep = now;
        }
        int assigned = 0;
        for (InboxKey key : runner.run(status -> queue.inboxesWithDueWork(INBOXES_PER_POLL))) {
            assigned += dispatchInbox(key.tenantId(), key.inboxId(), false);
        }
        return assigned;
    }

    /**
     * Serves one inbox's queue front to back.
     *
     * @param wake true after capacity was freed: waiting rows are made due immediately instead of waiting out
     *             their backoff
     * @return how many conversations were assigned
     */
    public int dispatchInbox(long tenantId, long inboxId, boolean wake) {
        if (wake) {
            runner.run(status -> queue.makeDue(tenantId, inboxId));
        }
        List<QueueEntryView> claimed = runner.run(status -> claim(tenantId, inboxId));
        int assigned = 0;
        for (int i = 0; i < claimed.size(); i++) {
            service.seedAfterSystemChange(claimed.get(i).tenantId(), claimed.get(i).conversationId());
            QueueOutcome outcome = service.processQueued(claimed.get(i));
            if (outcome == QueueOutcome.ASSIGNED) {
                assigned++;
            } else if (outcome != QueueOutcome.CANCELLED) {
                // The oldest row could not be served, so nobody behind it may be. Give the untouched claims back.
                List<Long> untouched = claimed.subList(i + 1, claimed.size()).stream().map(QueueEntryView::id).toList();
                runner.run(status -> queue.releaseClaims(untouched));
                break;
            }
        }
        return assigned;
    }

    private List<QueueEntryView> claim(long tenantId, long inboxId) {
        if (!queue.tryLockInbox(tenantId, inboxId) || queue.hasClaimed(tenantId, inboxId)) {
            return List.of();   // another dispatcher is working this inbox right now
        }
        return queue.claimBatch(tenantId, inboxId, properties.getQueue().getBatchSize(), instanceId);
    }
}
