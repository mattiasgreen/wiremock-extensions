package com.github.mattiasgreen.wiremock.journal.core;

import java.util.Objects;

/**
 * Pure domain policy governing JVM memory headroom protection and journal quota enforcement.
 * Eliminates sentinel zero/negative quota values and disabled-with-thresholds product states.
 */
public sealed interface GovernancePolicy permits GovernancePolicy.Disabled, GovernancePolicy.Active {

    /**
     * Memory quota for journal storage, distinguishing unbounded storage from a positive byte cap.
     */
    sealed interface MemoryQuota permits MemoryQuota.Unlimited, MemoryQuota.Bounded {
        record Unlimited() implements MemoryQuota {}

        record Bounded(long maxBytes) implements MemoryQuota {
            public Bounded {
                if (maxBytes <= 0) {
                    throw new IllegalArgumentException("maxBytes must be positive, got: " + maxBytes);
                }
            }
        }

        static MemoryQuota fromConfiguredBytes(long configuredMaxBytes) {
            if (configuredMaxBytes < 0) {
                throw new IllegalArgumentException("maxJournalMemoryBytes must be >= 0, got: " + configuredMaxBytes);
            }
            return configuredMaxBytes == 0 ? new Unlimited() : new Bounded(configuredMaxBytes);
        }

        default long maxBytesOrZero() {
            return switch (this) {
                case Unlimited ignored -> 0L;
                case Bounded b -> b.maxBytes();
            };
        }
    }

    record Disabled() implements GovernancePolicy {}

    record Active(long minHeadroomBytes, MemoryQuota quota) implements GovernancePolicy {
        public Active {
            if (minHeadroomBytes < 0) {
                throw new IllegalArgumentException("minHeadroomBytes must be >= 0, got: " + minHeadroomBytes);
            }
            Objects.requireNonNull(quota, "quota must not be null");
        }
    }

    static GovernancePolicy of(boolean enabled, long minHeadroomBytes, long maxJournalMemoryBytes) {
        if (!enabled) {
            return new Disabled();
        }
        return new Active(minHeadroomBytes, MemoryQuota.fromConfiguredBytes(maxJournalMemoryBytes));
    }

    default boolean isEnabled() {
        return this instanceof Active;
    }
}
