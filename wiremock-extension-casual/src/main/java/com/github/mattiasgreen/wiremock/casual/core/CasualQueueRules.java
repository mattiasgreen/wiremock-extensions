package com.github.mattiasgreen.wiremock.casual.core;

import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;

/**
 * Pure domain rules for Casual queue retry disposition, FIFO rollback reinsertion,
 * capacity bounds, and stale transaction expiration.
 */
public final class CasualQueueRules {

    public static final int DEFAULT_MAX_QUEUE_DEPTH = 10_000;
    public static final int DEFAULT_MAX_IN_FLIGHT_TRANSACTIONS = 1_000;
    public static final Duration DEFAULT_TRANSACTION_TTL = Duration.ofMinutes(5);
    public static final String DLQ_SUFFIX = ".error";

    private CasualQueueRules() {}

    /**
     * Pure disposition decision for a rolled-back dequeued message.
     */
    public sealed interface RollbackDisposition
            permits RollbackDisposition.RequeueWithDelay, RollbackDisposition.RouteToDlq {

        record RequeueWithDelay(Instant availableSince) implements RollbackDisposition {
            public RequeueWithDelay {
                Objects.requireNonNull(availableSince, "availableSince must not be null");
            }
        }

        record RouteToDlq(String dlqName) implements RollbackDisposition {
            public RouteToDlq {
                Objects.requireNonNull(dlqName, "dlqName must not be null");
            }
        }
    }

    public static String dlqNameFor(String queueName) {
        Objects.requireNonNull(queueName, "queueName must not be null");
        return queueName + DLQ_SUFFIX;
    }

    public static RollbackDisposition decideRollbackDisposition(
            String queueName, long nextRedeliveredCount, long maxRetries, long retryDelayMs, Instant now) {
        Objects.requireNonNull(queueName, "queueName must not be null");
        Objects.requireNonNull(now, "now must not be null");
        if (nextRedeliveredCount >= maxRetries) {
            return new RollbackDisposition.RouteToDlq(dlqNameFor(queueName));
        }
        long safeDelayMs = Math.max(0L, retryDelayMs);
        return new RollbackDisposition.RequeueWithDelay(now.plusMillis(safeDelayMs));
    }

    /**
     * Reverses a list of messages dequeued in FIFO order ({@code [M1, M2, M3]}) into
     * head-reinsertion order ({@code [M3, M2, M1]}) so sequentially calling {@code addFirst}
     * restores exact original FIFO order at the head of the queue.
     */
    public static <T> List<T> reverseForHeadReinsertion(List<T> dequeuedInOrder) {
        Objects.requireNonNull(dequeuedInOrder, "dequeuedInOrder must not be null");
        List<T> reversed = new ArrayList<>(dequeuedInOrder.size());
        for (int i = dequeuedInOrder.size() - 1; i >= 0; i--) {
            reversed.add(dequeuedInOrder.get(i));
        }
        return reversed;
    }

    public static boolean isQueueCapacityExceeded(int currentDepth, int maxQueueDepth) {
        return maxQueueDepth > 0 && currentDepth >= maxQueueDepth;
    }

    public static boolean isInFlightTransactionLimitExceeded(
            int activeTransactionCount, boolean alreadyTracked, int maxInFlightTransactions) {
        return !alreadyTracked && maxInFlightTransactions > 0 && activeTransactionCount >= maxInFlightTransactions;
    }

    public static boolean isTransactionExpired(Instant startedAt, Instant now, Duration ttl) {
        Objects.requireNonNull(startedAt, "startedAt must not be null");
        Objects.requireNonNull(now, "now must not be null");
        Objects.requireNonNull(ttl, "ttl must not be null");
        if (ttl.isNegative()) {
            throw new IllegalArgumentException("Transaction TTL must not be negative: " + ttl);
        }
        return !now.isBefore(startedAt.plus(ttl));
    }
}
