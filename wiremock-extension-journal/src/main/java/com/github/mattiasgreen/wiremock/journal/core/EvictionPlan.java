package com.github.mattiasgreen.wiremock.journal.core;

import java.util.Objects;

/**
 * Pure eviction decision calculated from JVM headroom metrics and governance policy.
 * Eliminates sentinel zero-count eviction returns.
 */
public sealed interface EvictionPlan permits EvictionPlan.Retain, EvictionPlan.EvictBatch {

    record Retain() implements EvictionPlan {}

    record EvictBatch(int count, HeadroomStatus reason) implements EvictionPlan {
        public EvictBatch {
            if (count <= 0) {
                throw new IllegalArgumentException("count must be positive, got: " + count);
            }
            Objects.requireNonNull(reason, "reason must not be null");
        }
    }

    default int countOrZero() {
        return switch (this) {
            case Retain ignored -> 0;
            case EvictBatch batch -> batch.count();
        };
    }
}
