package com.github.mattiasgreen.wiremock.journal.core;

/**
 * Pure classification of current JVM heap headroom and journal memory quota status.
 */
public sealed interface HeadroomStatus
        permits HeadroomStatus.GovernanceDisabled,
                HeadroomStatus.Healthy,
                HeadroomStatus.QuotaExceeded,
                HeadroomStatus.LowHeadroom,
                HeadroomStatus.GcCriticalPressure {

    record GovernanceDisabled() implements HeadroomStatus {}

    record Healthy(long availableHeadroomBytes) implements HeadroomStatus {}

    record QuotaExceeded(long deficitBytes, long maxJournalMemoryBytes) implements HeadroomStatus {
        public QuotaExceeded {
            if (deficitBytes <= 0) {
                throw new IllegalArgumentException("deficitBytes must be positive, got: " + deficitBytes);
            }
            if (maxJournalMemoryBytes <= 0) {
                throw new IllegalArgumentException(
                        "maxJournalMemoryBytes must be positive, got: " + maxJournalMemoryBytes);
            }
        }
    }

    record LowHeadroom(long availableHeadroomBytes, long minHeadroomBytes) implements HeadroomStatus {}

    record GcCriticalPressure(long availableHeadroomBytes) implements HeadroomStatus {}

    default boolean requiresEviction() {
        return switch (this) {
            case GovernanceDisabled ignored -> false;
            case Healthy ignored -> false;
            case QuotaExceeded ignored -> true;
            case LowHeadroom ignored -> true;
            case GcCriticalPressure ignored -> true;
        };
    }
}
