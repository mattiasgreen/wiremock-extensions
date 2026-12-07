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

    public static boolean parseBoolean(String envValue, String propertyValue, boolean defaultValue) {
        String candidate = firstNonBlank(envValue, propertyValue);
        if (candidate.isEmpty()) {
            return defaultValue;
        }
        return Boolean.parseBoolean(candidate.trim().toLowerCase(Locale.ROOT));
    }

    public static int parsePositiveInt(String envValue, String propertyValue, int defaultValue) {
        return parseIntCandidate(envValue)
                .filter(v -> v >= 1)
                .or(() -> parseIntCandidate(propertyValue).filter(v -> v >= 1))
                .orElse(defaultValue);
    }

    public static long parseNonNegativeMbToBytes(String envValue, String propertyValue, long defaultMb) {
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

    private static String firstNonBlank(String first, String second) {
        if (!first.isBlank()) {
            return first;
        }
        if (!second.isBlank()) {
            return second;
        }
        return "";
    }

    private static Optional<Integer> parseIntCandidate(String raw) {
        if (raw.isBlank()) {
            return Optional.empty();
        }
        try {
            return Optional.of(Integer.parseInt(raw.trim()));
        } catch (NumberFormatException ignored) {
            return Optional.empty();
        }
    }

    private static Optional<Long> parseLongCandidate(String raw) {
        if (raw.isBlank()) {
            return Optional.empty();
        }
        try {
            return Optional.of(Long.parseLong(raw.trim()));
        } catch (NumberFormatException ignored) {
            return Optional.empty();
        }
    }
}
