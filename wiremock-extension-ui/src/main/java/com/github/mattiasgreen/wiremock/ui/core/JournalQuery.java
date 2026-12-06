package com.github.mattiasgreen.wiremock.ui.core;

import java.time.Instant;
import java.time.format.DateTimeParseException;
import java.util.Locale;
import java.util.function.Predicate;
import java.util.regex.Pattern;
import org.jspecify.annotations.Nullable;

/**
 * Pure boolean query evaluation, verdict classification, and filter criteria parsing
 * for the request journal.
 */
public final class JournalQuery {

    public static final int DEFAULT_LIMIT = 100;
    public static final int MIN_LIMIT = 1;
    public static final int MAX_LIMIT = 1000;
    public static final String CASUAL_URL_PREFIX = "/__casual/services/";

    private static final Pattern OR_SPLIT = Pattern.compile("\\bOR\\b", Pattern.CASE_INSENSITIVE);
    private static final Pattern AND_SPLIT = Pattern.compile("\\bAND\\b", Pattern.CASE_INSENSITIVE);
    private static final Pattern WHITESPACE_SPLIT = Pattern.compile("\\s+");

    private JournalQuery() {}

    /**
     * Validated, normalized journal filter parameters parsed from query strings or API calls.
     */
    public record FilterCriteria(
            String query,
            String verdict,
            boolean unmatchedOnly,
            @Nullable Integer status,
            @Nullable Instant since,
            @Nullable Instant until,
            int limit) {

        public FilterCriteria {
            query = query != null ? query : "";
            verdict = normalizeVerdict(verdict);
            limit = clampLimit(limit);
        }

        public static FilterCriteria parse(
                @Nullable String rawQuery,
                @Nullable String rawVerdict,
                @Nullable String rawUnmatched,
                @Nullable String rawStatus,
                @Nullable String rawSince,
                @Nullable String rawUntil,
                @Nullable String rawLimit) {
            return new FilterCriteria(
                    rawQuery != null ? rawQuery : "",
                    normalizeVerdict(rawVerdict),
                    Boolean.parseBoolean(rawUnmatched),
                    parseOptionalInteger(rawStatus),
                    parseInstant(rawSince),
                    parseInstant(rawUntil),
                    parseLimit(rawLimit));
        }
    }

    /**
     * Immutable shallow projection of a serve event used for fast term matching before deep body inspection.
     */
    public record SearchSnapshot(
            String method,
            String url,
            int status,
            String verdict,
            String stubName,
            String correlationId,
            String casualService,
            String casualErrorState,
            String statefulEntity) {}

    public static String normalizeVerdict(@Nullable String verdict) {
        return (verdict != null && !verdict.isBlank()) ? verdict.trim().toLowerCase(Locale.ROOT) : "all";
    }

    public static int clampLimit(int limit) {
        int effective = limit > 0 ? limit : DEFAULT_LIMIT;
        return Math.max(MIN_LIMIT, Math.min(MAX_LIMIT, effective));
    }

    public static int parseLimit(@Nullable String rawLimit) {
        Integer parsed = parseOptionalInteger(rawLimit);
        return parsed != null ? Math.max(MIN_LIMIT, Math.min(MAX_LIMIT, parsed)) : DEFAULT_LIMIT;
    }

    public static @Nullable Integer parseOptionalInteger(@Nullable String raw) {
        if (raw == null || raw.isBlank()) {
            return null;
        }
        try {
            return Integer.valueOf(raw.trim());
        } catch (NumberFormatException ignored) {
            return null;
        }
    }

    public static @Nullable Instant parseInstant(@Nullable String raw) {
        if (raw == null || raw.isBlank()) {
            return null;
        }
        String trimmed = raw.trim();
        try {
            return Instant.parse(trimmed);
        } catch (DateTimeParseException ignored) {
            return parseEpochMillis(trimmed);
        }
    }

    public static String classifyVerdict(boolean hasStatefulHeader, boolean wasMatched, boolean isProxy) {
        if (hasStatefulHeader) {
            return "stateful";
        }
        if (!wasMatched) {
            return "unmatched";
        }
        return isProxy ? "proxied" : "stub";
    }

    public static boolean matchesCriteria(
            Instant loggedAt, String eventVerdict, int eventStatus, FilterCriteria criteria) {
        if (!matchesTimeRange(loggedAt, criteria.since(), criteria.until())) {
            return false;
        }
        if (criteria.unmatchedOnly() && !"unmatched".equals(eventVerdict)) {
            return false;
        }
        if (!"all".equals(criteria.verdict()) && !criteria.verdict().equals(eventVerdict)) {
            return false;
        }
        return criteria.status() == null || eventStatus == criteria.status();
    }

    public static boolean evaluateExpression(String query, Predicate<String> matcherFn) {
        if (query == null || query.isBlank()) {
            return true;
        }
        for (String orClause : OR_SPLIT.split(query)) {
            String trimmedOr = orClause.trim();
            if (!trimmedOr.isEmpty() && matchesOrClause(trimmedOr, matcherFn)) {
                return true;
            }
        }
        return false;
    }

    public static boolean matchesShallowTerm(SearchSnapshot snapshot, String term) {
        if (snapshot == null || term == null) {
            return false;
        }
        return containsLower(snapshot.method(), term)
                || containsLower(snapshot.url(), term)
                || String.valueOf(snapshot.status()).contains(term)
                || containsLower(snapshot.verdict(), term)
                || containsLower(snapshot.stubName(), term)
                || containsLower(snapshot.correlationId(), term)
                || containsLower(snapshot.casualService(), term)
                || matchesCasualAttributes(snapshot, term)
                || containsLower(snapshot.statefulEntity(), term);
    }

    private static boolean matchesTimeRange(
            @Nullable Instant loggedAt, @Nullable Instant since, @Nullable Instant until) {
        if (loggedAt == null) {
            return true;
        }
        if (since != null && loggedAt.isBefore(since)) {
            return false;
        }
        return until == null || !loggedAt.isAfter(until);
    }

    private static boolean matchesOrClause(String orClause, Predicate<String> matcherFn) {
        for (String andPart : AND_SPLIT.split(orClause)) {
            String trimmedAnd = andPart.trim();
            if (!trimmedAnd.isEmpty() && !matchesAndPart(trimmedAnd, matcherFn)) {
                return false;
            }
        }
        return true;
    }

    private static boolean matchesAndPart(String andPart, Predicate<String> matcherFn) {
        for (String term : WHITESPACE_SPLIT.split(andPart)) {
            if (!term.isBlank() && !matcherFn.test(term.toLowerCase(Locale.ROOT))) {
                return false;
            }
        }
        return true;
    }

    private static boolean matchesCasualAttributes(SearchSnapshot snapshot, String term) {
        String url = snapshot.url();
        if (url == null || !url.toLowerCase(Locale.ROOT).startsWith(CASUAL_URL_PREFIX)) {
            return false;
        }
        return "casual".contains(term) || containsLower(snapshot.casualErrorState(), term);
    }

    private static boolean containsLower(String value, String term) {
        return value != null && value.toLowerCase(Locale.ROOT).contains(term);
    }

    private static @Nullable Instant parseEpochMillis(String raw) {
        try {
            return Instant.ofEpochMilli(Long.parseLong(raw));
        } catch (NumberFormatException ignored) {
            return null;
        }
    }
}
