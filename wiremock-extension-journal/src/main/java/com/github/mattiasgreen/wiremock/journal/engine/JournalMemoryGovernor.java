package com.github.mattiasgreen.wiremock.journal.engine;

import com.github.mattiasgreen.wiremock.journal.core.EvictionPlan;
import com.github.mattiasgreen.wiremock.journal.core.GovernancePolicy;
import com.github.mattiasgreen.wiremock.journal.core.HeadroomEvaluator;
import com.github.mattiasgreen.wiremock.journal.core.HeadroomStatus;
import java.lang.management.ManagementFactory;
import java.lang.management.MemoryNotificationInfo;
import java.lang.management.MemoryPoolMXBean;
import java.lang.management.MemoryType;
import java.util.Objects;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Consumer;
import java.util.function.LongSupplier;
import javax.management.NotificationEmitter;
import javax.management.NotificationListener;

/**
 * Humble Shell around {@link HeadroomEvaluator} that samples JVM heap headroom and JMX post-GC
 * memory pool notifications, delegating all eviction decisions to the pure core.
 */
public class JournalMemoryGovernor {

    private final GovernancePolicy policy;
    private final long minHeadroomBytes;
    private final long maxJournalMemoryBytes;
    private final LongSupplier headroomSupplier;
    private final AtomicBoolean criticalLowMemory = new AtomicBoolean(false);

    public JournalMemoryGovernor() {
        this(JournalConfig.loadDefault());
    }

    public JournalMemoryGovernor(JournalConfig config) {
        this(
                Objects.requireNonNull(config, "config must not be null").adaptivePruningEnabled(),
                config.minHeadroomBytes(),
                config.maxJournalMemoryBytes(),
                null);
    }

    public JournalMemoryGovernor(long minHeadroomBytes, long maxJournalMemoryBytes) {
        this(true, minHeadroomBytes, maxJournalMemoryBytes, null);
    }

    public JournalMemoryGovernor(
            boolean enabled, long minHeadroomBytes, long maxJournalMemoryBytes, LongSupplier headroomSupplier) {
        this.policy = GovernancePolicy.of(enabled, minHeadroomBytes, maxJournalMemoryBytes);
        this.minHeadroomBytes = minHeadroomBytes;
        this.maxJournalMemoryBytes = maxJournalMemoryBytes;
        this.headroomSupplier = headroomSupplier != null ? headroomSupplier : JournalMemoryGovernor::defaultHeadroom;
    }

    private static long defaultHeadroom() {
        Runtime runtime = Runtime.getRuntime();
        long usedMem = runtime.totalMemory() - runtime.freeMemory();
        return Math.max(0L, runtime.maxMemory() - usedMem);
    }

    public GovernancePolicy getPolicy() {
        return policy;
    }

    public boolean isEnabled() {
        return policy.isEnabled();
    }

    public long getAvailableHeadroomBytes() {
        return headroomSupplier.getAsLong();
    }

    public long getMinHeadroomBytes() {
        return minHeadroomBytes;
    }

    public long getMaxJournalMemoryBytes() {
        return maxJournalMemoryBytes;
    }

    public HeadroomStatus evaluateStatus(long currentJournalMemoryBytes) {
        HeadroomEvaluator.MemorySnapshot snapshot = new HeadroomEvaluator.MemorySnapshot(
                currentJournalMemoryBytes, 0L, 1, getAvailableHeadroomBytes(), criticalLowMemory.get());
        return HeadroomEvaluator.evaluateStatus(policy, snapshot);
    }

    public boolean isEvictionRequired(long currentJournalMemoryBytes) {
        return evaluateStatus(currentJournalMemoryBytes).requiresEviction();
    }

    public EvictionPlan planEviction(
            long currentJournalMemoryBytes, long averageEventSizeBytes, int currentEventCount) {
        HeadroomEvaluator.MemorySnapshot snapshot = new HeadroomEvaluator.MemorySnapshot(
                currentJournalMemoryBytes,
                averageEventSizeBytes,
                currentEventCount,
                getAvailableHeadroomBytes(),
                criticalLowMemory.get());
        return HeadroomEvaluator.planEviction(policy, snapshot);
    }

    public int calculateRequiredEvictions(
            long currentJournalMemoryBytes, long averageEventSizeBytes, int currentEventCount) {
        return planEviction(currentJournalMemoryBytes, averageEventSizeBytes, currentEventCount)
                .countOrZero();
    }

    public void ensureHeadroom(
            long currentJournalMemoryBytes,
            long averageEventSizeBytes,
            int currentEventCount,
            Consumer<Integer> batchEvictor) {
        EvictionPlan plan = planEviction(currentJournalMemoryBytes, averageEventSizeBytes, currentEventCount);
        if (plan instanceof EvictionPlan.EvictBatch batch && batchEvictor != null) {
            batchEvictor.accept(batch.count());
        }
    }

    public void registerLowMemoryListener(Consumer<String> emergencyPruner) {
        if (!policy.isEnabled()) {
            return;
        }
        try {
            configureHeapCollectionThresholds();
            NotificationEmitter emitter = (NotificationEmitter) ManagementFactory.getMemoryMXBean();
            NotificationListener listener = (notification, handback) -> {
                if (MemoryNotificationInfo.MEMORY_COLLECTION_THRESHOLD_EXCEEDED.equals(notification.getType())) {
                    handleThresholdExceeded(emergencyPruner);
                }
            };
            emitter.addNotificationListener(listener, null, null);
        } catch (SecurityException | UnsupportedOperationException | IllegalArgumentException ignored) {
            // Memory pool threshold notification not supported in all runtimes
        }
    }

    private void configureHeapCollectionThresholds() {
        for (MemoryPoolMXBean pool : ManagementFactory.getMemoryPoolMXBeans()) {
            if (pool.getType() == MemoryType.HEAP && pool.isCollectionUsageThresholdSupported()) {
                long max = pool.getUsage().getMax();
                if (max > 0) {
                    pool.setCollectionUsageThreshold((long) (max * 0.85));
                }
            }
        }
    }

    private void handleThresholdExceeded(Consumer<String> emergencyPruner) {
        criticalLowMemory.set(true);
        try {
            if (emergencyPruner != null) {
                emergencyPruner.accept("GC collection threshold exceeded");
            }
        } finally {
            criticalLowMemory.set(false);
        }
    }
}
