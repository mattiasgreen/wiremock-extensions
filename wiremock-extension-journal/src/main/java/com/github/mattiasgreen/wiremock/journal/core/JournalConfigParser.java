package com.github.mattiasgreen.wiremock.journal.core;

import java.util.Locale;
import java.util.Objects;
import java.util.Optional;

/**
 * Pure parsing and invariant calculations for journal configuration values and runtime metrics.
 */
public final class JournalConfigParser {

    public static final long BYTES_PER_MIB = 1024L * 1024L;
    public static final long DEFAULT_MIN_HEADROOM_BYTES = 32L * BYTES_PER_MIB;
    public static final long MAX_DEFAULT_HEADROOM_BYTES = 128L * BYTES_PER_MIB;
    public static final double DEFAULT_MIN_HEADROOM_RATIO = 0.15;

    private JournalConfigParser() {}

    public static boolean parseBoolean(
            Optional<String> envValue, Optional<String> propertyValue, boolean defaultValue) {
        Optional<String> candidate = firstNonBlank(envValue, propertyValue);
        return candidate
                .map(value -> Boolean.parseBoolean(value.trim().toLowerCase(Locale.ROOT)))
                .orElse(defaultValue);
    }

    public static int parsePositiveInt(Optional<String> envValue, Optional<String> propertyValue, int defaultValue) {
        return parseIntCandidate(envValue)
                .filter(v -> v >= 1)
                .or(() -> parseIntCandidate(propertyValue).filter(v -> v >= 1))
                .orElse(defaultValue);
    }

    public static long parseNonNegativeMbToBytes(
            Optional<String> envValue, Optional<String> propertyValue, long defaultMb) {
        return parseLongCandidate(envValue)
                .filter(v -> v >= 0L)
                .or(() -> parseLongCandidate(propertyValue).filter(v -> v >= 0L))
                .map(mb -> mb * BYTES_PER_MIB)
                .orElse(defaultMb * BYTES_PER_MIB);
    }

    public static long resolveMinHeadroomBytes(long maxHeapBytes) {
        long safeMaxHeap = Math.max(0L, maxHeapBytes);
        long ratioBased = (long) (safeMaxHeap * DEFAULT_MIN_HEADROOM_RATIO);
        return Math.max(DEFAULT_MIN_HEADROOM_BYTES, Math.min(ratioBased, MAX_DEFAULT_HEADROOM_BYTES));
    }

    public static double compressionRatio(long rawBytes, long compressedBytes) {
        long safeRaw = Math.max(0L, rawBytes);
        long safeComp = Math.max(1L, compressedBytes);
        return (double) safeRaw / (double) safeComp;
    }

    public static long averageEventSizeBytes(long currentMemoryBytes, int eventCount) {
        if (eventCount <= 0) {
            return HeadroomEvaluator.MIN_AVERAGE_EVENT_BYTES;
        }
        return Math.max(HeadroomEvaluator.MIN_AVERAGE_EVENT_BYTES, Math.max(0L, currentMemoryBytes) / eventCount);
    }

    public static String sanitizeLogMessage(String message) {
        Objects.requireNonNull(message, "message must not be null");
        return message.replace('\r', ' ').replace('\n', ' ');
    }

    private static Optional<String> firstNonBlank(Optional<String> first, Optional<String> second) {
        if (first.isPresent() && !first.get().isBlank()) {
            return first;
        }
        if (second.isPresent() && !second.get().isBlank()) {
            return second;
        }
        return Optional.empty();
    }

    private static Optional<Integer> parseIntCandidate(Optional<String> raw) {
        if (raw.isEmpty() || raw.get().isBlank()) {
            return Optional.empty();
        }
        try {
            return Optional.of(Integer.parseInt(raw.get().trim()));
        } catch (NumberFormatException ignored) {
            return Optional.empty();
        }
    }

    private static Optional<Long> parseLongCandidate(Optional<String> raw) {
        if (raw.isEmpty() || raw.get().isBlank()) {
            return Optional.empty();
        }
        try {
            return Optional.of(Long.parseLong(raw.get().trim()));
        } catch (NumberFormatException ignored) {
            return Optional.empty();
        }
    }
}
