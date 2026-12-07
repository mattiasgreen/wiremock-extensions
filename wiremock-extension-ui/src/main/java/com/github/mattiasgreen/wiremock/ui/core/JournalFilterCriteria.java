package com.github.mattiasgreen.wiremock.ui.core;

import java.time.Instant;
import java.time.format.DateTimeParseException;
import java.util.Objects;
import java.util.Optional;
import org.jspecify.annotations.Nullable;

/**
 * Validated, immutable filter criteria for request journal queries.
 *
 * <p>Eliminates contradictory {@code (verdict, unmatchedOnly)} combinations by expressing verdict
 * filtering as a single {@link Optional}{@code <JournalVerdict>}.
 */
public record JournalFilterCriteria(
        String query,
        Optional<JournalVerdict> verdict,
        Optional<Integer> status,
        Optional<Instant> since,
        Optional<Instant> until,
        int limit) {

    public static final int DEFAULT_LIMIT = 100;
    public static final int MIN_LIMIT = 1;
    public static final int MAX_LIMIT = 1000;

    public JournalFilterCriteria {
        Objects.requireNonNull(query, "query must not be null");
        Objects.requireNonNull(verdict, "verdict must not be null");
        Objects.requireNonNull(status, "status must not be null");
        Objects.requireNonNull(since, "since must not be null");
        Objects.requireNonNull(until, "until must not be null");
        query = query.trim();
        limit = clampLimit(limit);
    }

    /**
     * Constructs criteria from raw nullable edge inputs.
     */
    public static JournalFilterCriteria of(
            @Nullable String query,
            @Nullable JournalVerdict verdict,
            @Nullable Integer status,
            @Nullable Instant since,
            @Nullable Instant until,
            int limit) {
        return new JournalFilterCriteria(
                query != null ? query : "",
                Optional.ofNullable(verdict),
                Optional.ofNullable(status),
                Optional.ofNullable(since),
                Optional.ofNullable(until),
                limit);
    }

    /**
     * Constructs criteria from legacy {@code (verdict, unmatchedOnly)} edge inputs.
     */
    public static JournalFilterCriteria fromLegacy(
            @Nullable String query,
            @Nullable String rawVerdict,
            boolean unmatchedOnly,
            @Nullable Integer status,
            @Nullable Instant since,
            @Nullable Instant until,
            int limit) {
        JournalVerdict resolved =
                JournalVerdict.resolveFilter(rawVerdict, unmatchedOnly).orElse(null);
        return of(query, resolved, status, since, until, limit);
    }

    public boolean hasQuery() {
        return !query.isEmpty();
    }

    public boolean hasTimeBounds() {
        return since.isPresent() || until.isPresent();
    }

    public boolean matchesVerdict(JournalVerdict eventVerdict) {
        return verdict.isEmpty() || verdict.get() == eventVerdict;
    }

    public boolean matchesStatus(int eventStatus) {
        return status.isEmpty() || status.get() == eventStatus;
    }

    public boolean matchesTimeRange(@Nullable Instant eventInstant) {
        if (eventInstant == null) {
            return true;
        }
        if (since.isPresent() && eventInstant.isBefore(since.get())) {
            return false;
        }
        return until.isEmpty() || !eventInstant.isAfter(until.get());
    }

    public static int clampLimit(int limit) {
        int effective = limit > 0 ? limit : DEFAULT_LIMIT;
        return Math.max(MIN_LIMIT, Math.min(MAX_LIMIT, effective));
    }

    public static int parseLimit(@Nullable String raw) {
        if (raw == null || raw.isBlank()) {
            return DEFAULT_LIMIT;
        }
        try {
            return Math.max(MIN_LIMIT, Math.min(MAX_LIMIT, Integer.parseInt(raw.trim())));
        } catch (NumberFormatException ignored) {
            return DEFAULT_LIMIT;
        }
    }

    public static Optional<Integer> parseOptionalInt(@Nullable String raw) {
        if (raw == null || raw.isBlank()) {
            return Optional.empty();
        }
        try {
            return Optional.of(Integer.parseInt(raw.trim()));
        } catch (NumberFormatException ignored) {
            return Optional.empty();
        }
    }

    public static Optional<Instant> parseInstant(@Nullable String raw) {
        if (raw == null || raw.isBlank()) {
            return Optional.empty();
        }
        String trimmed = raw.trim();
        try {
            return Optional.of(Instant.parse(trimmed));
        } catch (DateTimeParseException ignored) {
            return parseEpochMillis(trimmed);
        }
    }

    private static Optional<Instant> parseEpochMillis(String trimmed) {
        try {
            return Optional.of(Instant.ofEpochMilli(Long.parseLong(trimmed)));
        } catch (NumberFormatException ignored) {
            return Optional.empty();
        }
    }
}
