package com.github.mattiasgreen.wiremock.journal.core;

import java.util.Objects;

/**
 * Pure functions evaluating JVM memory headroom and computing bounded batch eviction plans.
 */
public final class HeadroomEvaluator {

    public static final long MIN_AVERAGE_EVENT_BYTES = 256L;
    public static final int MIN_PRESSURE_BATCH = 10;
    public static final int MAX_PRESSURE_BATCH = 50;
    public static final int PRESSURE_BATCH_DIVISOR = 5;

    private HeadroomEvaluator() {}

    /**
     * Immutable point-in-time memory metrics snapshot fed into the pure headroom evaluator.
     */
    public record MemorySnapshot(
            long currentJournalMemoryBytes,
            long averageEventSizeBytes,
            int currentEventCount,
            long availableHeadroomBytes,
            boolean gcThresholdExceeded) {
        public MemorySnapshot {
            currentJournalMemoryBytes = Math.max(0L, currentJournalMemoryBytes);
            averageEventSizeBytes = Math.max(0L, averageEventSizeBytes);
            currentEventCount = Math.max(0, currentEventCount);
            availableHeadroomBytes = Math.max(0L, availableHeadroomBytes);
        }
    }

    public static HeadroomStatus evaluateStatus(GovernancePolicy policy, MemorySnapshot snapshot) {
        Objects.requireNonNull(policy, "policy must not be null");
        Objects.requireNonNull(snapshot, "snapshot must not be null");

        return switch (policy) {
            case GovernancePolicy.Disabled ignored -> new HeadroomStatus.GovernanceDisabled();
            case GovernancePolicy.Active active -> evaluateActive(active, snapshot);
        };
    }

    public static EvictionPlan planEviction(GovernancePolicy policy, MemorySnapshot snapshot) {
        Objects.requireNonNull(policy, "policy must not be null");
        Objects.requireNonNull(snapshot, "snapshot must not be null");

        if (snapshot.currentEventCount() == 0) {
            return new EvictionPlan.Retain();
        }

        HeadroomStatus status = evaluateStatus(policy, snapshot);
        return switch (status) {
            case HeadroomStatus.GovernanceDisabled ignored -> new EvictionPlan.Retain();
            case HeadroomStatus.Healthy ignored -> new EvictionPlan.Retain();
            case HeadroomStatus.QuotaExceeded exceeded -> planQuotaEviction(exceeded, snapshot);
            case HeadroomStatus.LowHeadroom low -> planPressureEviction(low, snapshot.currentEventCount());
            case HeadroomStatus.GcCriticalPressure gc -> planPressureEviction(gc, snapshot.currentEventCount());
        };
    }

    private static HeadroomStatus evaluateActive(GovernancePolicy.Active active, MemorySnapshot snapshot) {
        if (active.quota() instanceof GovernancePolicy.MemoryQuota.Bounded bounded
                && snapshot.currentJournalMemoryBytes() > bounded.maxBytes()) {
            long deficit = snapshot.currentJournalMemoryBytes() - bounded.maxBytes();
            return new HeadroomStatus.QuotaExceeded(deficit, bounded.maxBytes());
        }
        if (snapshot.gcThresholdExceeded()) {
            return new HeadroomStatus.GcCriticalPressure(snapshot.availableHeadroomBytes());
        }
        if (snapshot.availableHeadroomBytes() < active.minHeadroomBytes()) {
            return new HeadroomStatus.LowHeadroom(snapshot.availableHeadroomBytes(), active.minHeadroomBytes());
        }
        return new HeadroomStatus.Healthy(snapshot.availableHeadroomBytes());
    }

    private static EvictionPlan planQuotaEviction(HeadroomStatus.QuotaExceeded exceeded, MemorySnapshot snapshot) {
        long avgSize = Math.max(MIN_AVERAGE_EVENT_BYTES, snapshot.averageEventSizeBytes());
        int evictionsNeeded = (int) Math.ceil((double) exceeded.deficitBytes() / (double) avgSize);
        int boundedCount = Math.min(snapshot.currentEventCount(), Math.max(1, evictionsNeeded));
        return new EvictionPlan.EvictBatch(boundedCount, exceeded);
    }

    private static EvictionPlan planPressureEviction(HeadroomStatus reason, int currentEventCount) {
        int proportional = Math.max(MIN_PRESSURE_BATCH, currentEventCount / PRESSURE_BATCH_DIVISOR);
        int boundedCount = Math.min(Math.min(currentEventCount, proportional), MAX_PRESSURE_BATCH);
        return new EvictionPlan.EvictBatch(boundedCount, reason);
    }
}
